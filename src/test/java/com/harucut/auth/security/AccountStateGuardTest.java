package com.harucut.auth.security;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/** 지금 역할·상태로 다시 보는 판정표. 경로에 거는 일은 AccountStateInterceptorTest·AccountBlockIntegrationTest 가 본다 */
class AccountStateGuardTest {

    private static final String PUBLIC_ID = "public-id-1";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final AccountStateGuard guard = new AccountStateGuard(userRepository);

    @ParameterizedTest(name = "{0} {1} adminRequired={2}")
    @CsvSource({
            "ROLE_USER, ACTIVE, false",
            "ROLE_ADMIN, ACTIVE, false",
            "ROLE_ADMIN, ACTIVE, true"
    })
    @DisplayName("ACTIVE 이고 (관리자 경로면 ADMIN 이면) 통과한다")
    void usable(UserRole role, UserStatus status, boolean adminRequired) {
        givenState(role, status);

        assertThatCode(() -> guard.requireUsable(PUBLIC_ID, adminRequired)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    @DisplayName("정지 계정은 역할·경로와 무관하게 AUTH-042")
    void blocked(UserRole role) {
        givenState(role, UserStatus.BLOCKED);

        assertCode(() -> guard.requireUsable(PUBLIC_ID, false), AuthErrorCode.ACCOUNT_BLOCKED);
        assertCode(() -> guard.requireUsable(PUBLIC_ID, true), AuthErrorCode.ACCOUNT_BLOCKED);
    }

    @ParameterizedTest
    @EnumSource(value = UserStatus.class, names = {"DELETED_REQUESTED", "DELETED"})
    @DisplayName("탈퇴 요청·탈퇴 계정은 관리자여도 GEN-021")
    void notActive(UserStatus status) {
        givenState(UserRole.ROLE_ADMIN, status);

        assertCode(() -> guard.requireUsable(PUBLIC_ID, false), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> guard.requireUsable(PUBLIC_ID, true), GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("관리자 경로인데 지금 ADMIN 이 아니면 GEN-021 — 토큰에 ADMIN 이 실려 있었어도")
    void adminRevoked() {
        givenState(UserRole.ROLE_USER, UserStatus.ACTIVE);

        assertCode(() -> guard.requireUsable(PUBLIC_ID, true), GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("없는 계정이면 GEN-021 이고, 지금 상태는 비어 있다")
    void missingAccount() {
        given(userRepository.findStateByPublicId(PUBLIC_ID)).willReturn(Optional.empty());

        assertCode(() -> guard.requireUsable(PUBLIC_ID, false), GlobalErrorCode.FORBIDDEN);
        assertThat(guard.current(PUBLIC_ID)).isEmpty();
    }

    @Test
    @DisplayName("current 는 토큰이 아니라 DB 의 지금 역할·상태를 싣는다")
    void current() {
        givenState(UserRole.ROLE_ADMIN, UserStatus.BLOCKED);

        assertThat(guard.current(PUBLIC_ID))
                .contains(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_ADMIN, UserStatus.BLOCKED));
    }

    private void givenState(UserRole role, UserStatus status) {
        UserRepository.AccountState state = mock(UserRepository.AccountState.class);
        given(state.getRole()).willReturn(role);
        given(state.getStatus()).willReturn(status);
        given(userRepository.findStateByPublicId(PUBLIC_ID)).willReturn(Optional.of(state));
    }
}
