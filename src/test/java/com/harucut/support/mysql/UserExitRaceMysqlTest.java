package com.harucut.support.mysql;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.oauth2.unlink.KakaoOAuth2UnlinkService;
import com.harucut.auth.service.RefreshTokenRepository;
import com.harucut.auth.service.UserExitService;
import com.harucut.common.exception.BusinessException;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.enums.UserStatus;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.service.WorkspaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.mysql.MySQLContainer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

/*
 * 하드 삭제 배치와 본인의 복구가 겹칠 때 — 복구에 성공한 계정이 뒤이어 지워지면 안 된다.
 */
@MysqlTest
@DisplayName("탈퇴 배치 ↔ 복구 — 실제 MySQL")
class UserExitRaceMysqlTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = MysqlContainers.mysql();

    @Autowired private UserExitService userExitService;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @MockitoSpyBean private WorkspaceService workspaceService;
    @MockitoBean private KakaoOAuth2UnlinkService unlinkService;
    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RefreshTokenRepository refreshTokenRepository;

    @Test
    @DisplayName("배치가 회원 행을 잠그기 전에 복구가 커밋되면 삭제가 통째로 되돌아간다 — 개인 공간도 그대로다")
    void reactivationWins() {
        User user = exitRequested();
        long workspaces = workspaces(user);
        // 배치가 회원 상태를 확인한 뒤, 공간을 지우고 회원 행을 잠그기 전
        willAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            CompletableFuture.runAsync(() -> userExitService.reActivate(user.getPublicId())).get(10, TimeUnit.SECONDS);
            return result;
        }).given(workspaceService).deleteForUser(user.getId());

        assertThat(Races.attempt(() -> userExitService.exit(user.getId())))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.NOT_DELETION_TARGET));

        assertThat(userRepository.findById(user.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(workspaces(user)).isEqualTo(workspaces).isPositive();
    }

    @Test
    @DisplayName("배치가 회원 행을 잠근 뒤의 복구는 기다렸다가 거절된다 — 성공으로 답하고 지우지 않는다")
    void deletionWins() {
        User user = exitRequested();
        given(unlinkService.supports(Provider.KAKAO)).willReturn(true);
        AtomicReference<CompletableFuture<Throwable>> reactivation = new AtomicReference<>();
        willAnswer(invocation -> {
            reactivation.set(CompletableFuture.supplyAsync(() -> Races.attempt(() -> userExitService.reActivate(user.getPublicId()))));
            Thread.sleep(1000);
            assertThat(reactivation.get()).isNotDone();   // 회원 행 잠금에서 기다린다
            return null;
        }).given(unlinkService).unlink(any());

        userExitService.exit(user.getId());

        assertThat(reactivation.get().join())
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.NOT_DELETION_TARGET));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.DELETED);
    }

    private User exitRequested() {
        String id = UUID.randomUUID().toString();
        User user = userRepository.save(User.socialUser(Provider.KAKAO, id, id + "@exit.test", "사람"));
        workspaceService.personalWorkspaceOf(user.getId());
        userExitService.requestExit(user.getPublicId());
        return user;
    }

    private long workspaces(User user) {
        return jdbcTemplate.queryForObject("select count(*) from workspace_membership where user_id = ?", Long.class, user.getId());
    }
}
