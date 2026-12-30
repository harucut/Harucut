package com.harucut.support.mysql;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.ErrorCode;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.exception.MemberErrorCode;
import com.harucut.workspace.repository.WorkspaceInvitationRepository;
import com.harucut.workspace.enums.InvitationStatus;
import com.harucut.workspace.service.InvitationService;
import com.harucut.workspace.service.MembershipService;
import com.harucut.workspace.service.WorkspaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.mysql.MySQLContainer;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * 한 사람이 서로 다른 초대 링크 두 개를 동시에 수락한다 — 멤버십 유니크에 진 쪽이 500 이 아니라 MEMBER-003 이고, 진 링크는 쓰이지 않은 채 남는다.
 */
@MysqlTest
@DisplayName("초대 동시 수락 — 실제 MySQL")
class InvitationRaceMysqlTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = MysqlContainers.mysql();

    @Autowired private WorkspaceService workspaceService;
    @Autowired private MembershipService membershipService;
    @Autowired private InvitationService invitationService;
    @Autowired private WorkspaceInvitationRepository invitationRepository;
    @Autowired private UserRepository userRepository;

    @Test
    @DisplayName("서로 다른 두 초대를 동시에 수락하면 하나만 들어가고 다른 하나는 MEMBER-003")
    void twoInvitationsAtOnce() throws Exception {
        User owner = user();
        String workspaceId = workspaceService.createOrganization(owner.getPublicId(), "팀").workspaceId();
        for (int round = 0; round < 10; round++) {
            User guest = user();
            List<MemberDtos.InvitationIssued> links = List.of(invite(owner, workspaceId), invite(owner, workspaceId));
            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<ErrorCode>> results = links.stream().map(link -> accept(start, guest, link)).toList();
            start.countDown();

            ErrorCode a = results.get(0).get(20, TimeUnit.SECONDS);
            ErrorCode b = results.get(1).get(20, TimeUnit.SECONDS);
            assertThat(new ErrorCode[]{a, b}).containsExactlyInAnyOrder(null, MemberErrorCode.ALREADY_MEMBER);
            String loser = links.get(a == null ? 1 : 0).invitationId();
            assertThat(invitationRepository.findByPublicId(loser).orElseThrow().getStatus()).isEqualTo(InvitationStatus.OPEN);
        }
    }

    private MemberDtos.InvitationIssued invite(User owner, String workspaceId) {
        return membershipService.invite(owner.getPublicId(), workspaceId, new MemberDtos.MemberInvitationRequest(WorkspaceRole.DESIGNER, null));
    }

    // 성공이면 null, 거절이면 그 코드. 다른 예외는 그대로 시험을 실패시킨다
    private CompletableFuture<ErrorCode> accept(CountDownLatch start, User guest, MemberDtos.InvitationIssued link) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                start.await();
                invitationService.accept(guest.getPublicId(), link.inviteToken());
                return null;
            } catch (BusinessException e) {
                return e.getErrorCode();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private User user() {
        return userRepository.save(User.localUser(UUID.randomUUID() + "@race.test", "e", "사람"));
    }
}
