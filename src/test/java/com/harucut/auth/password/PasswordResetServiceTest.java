package com.harucut.auth.password;

import com.harucut.auth.email.EmailCodeFlow;
import com.harucut.auth.email.EmailCodePurpose;
import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.service.RefreshTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.support.AuthTestObjects;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;

// 쿨다운·일일 상한·코드 저장·메일 발송·코드 대조는 EmailCodeFlowTest 가 본다. 여기는 재설정만의 사전 조건(계정·계정 주소)과 검증 뒤 할 일
@ExtendWith(MockitoExtension.class)
class PasswordResetServiceTest {

    private static final String EMAIL = "user@harucut.com";
    private static final String LOOKALIKE = "user@harucüt.com";
    private static final String CODE = "ABC234";
    private static final String RAW_PASSWORD = "newpassword123";

    @Mock
    private EmailCodeFlow emailCodeFlow;

    @Mock
    private RefreshTokenService refreshTokenService;

    @Mock
    private PasswordResetRepository repository;

    @Mock
    private UserRepository userRepository;

    private final PasswordEncoder passwordEncoder = AuthTestObjects.passwordEncoder();

    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        service = new PasswordResetService(emailCodeFlow, repository, userRepository, passwordEncoder, refreshTokenService);
    }

    @Nested
    @DisplayName("sendResetCode")
    class SendResetCode {

        @Test
        @DisplayName("가입된 주소면 그 주소의 쿨다운만 잡고 재설정 코드를 그 주소로 보낸다")
        void sendsResetCode() {
            givenUser(EMAIL);

            service.sendResetCode(EMAIL);

            then(emailCodeFlow).should().acquireCooldown(EMAIL);
            then(emailCodeFlow).should().send(EmailCodePurpose.PASSWORD_RESET, EMAIL, List.of(EMAIL));
            then(emailCodeFlow).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("가입되지 않은 이메일이면 AUTH-020을 던지고 코드를 저장하지도 보내지도 않는다")
        void rejectsUnknownEmail() {
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(Optional.empty());

            assertCode(() -> service.sendResetCode(EMAIL), AuthErrorCode.USER_NOT_FOUND);

            then(emailCodeFlow).should(never()).send(any(), any(), any());
        }

        @Test
        @DisplayName("쿨다운 중이면 AUTH-040을 던지고 가입 여부도 보지 않는다")
        void rejectedWhileCooldown() {
            willThrow(new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS)).given(emailCodeFlow).acquireCooldown(EMAIL);

            assertCode(() -> service.sendResetCode(EMAIL), AuthErrorCode.TOO_MANY_REQUESTS);

            then(userRepository).shouldHaveNoInteractions();
            then(emailCodeFlow).should(never()).send(any(), any(), any());
        }

        /*
         * users.email 은 악센트를 가리지 않는 콜레이션이라 모양만 비슷한 주소로도 계정이 찾아진다(2026-11-30 보안 점검).
         * 코드는 입력한 주소가 아니라 계정에 저장된 주소로만 간다 — 비슷한 모양의 다른 메일함이 코드를 받지 못한다.
         * 두 주소의 쿨다운을 함께 넘기므로 못 보내면 둘 다 풀린다.
         */
        @Test
        @DisplayName("모양만 비슷한 주소로 요청해도 코드는 계정에 저장된 주소로만 보내고 그 주소를 열쇠로 둔다")
        void sendsOnlyToRegisteredAddress() {
            givenUser(LOOKALIKE);

            service.sendResetCode(LOOKALIKE);

            InOrder order = inOrder(emailCodeFlow);
            then(emailCodeFlow).should(order).acquireCooldown(LOOKALIKE);
            then(emailCodeFlow).should(order).acquireCooldown(EMAIL, LOOKALIKE);
            then(emailCodeFlow).should(order).send(EmailCodePurpose.PASSWORD_RESET, EMAIL, List.of(LOOKALIKE, EMAIL));
            then(emailCodeFlow).shouldHaveNoMoreInteractions();
        }

        // Codex 리뷰 #78 — 입력 주소로만 쿨다운을 걸면 모양만 바꾼 주소로 갈아 가며 같은 사람에게 메일을 퍼부을 수 있었다.
        // 계정 주소의 쿨다운을 못 잡으면 입력 주소의 쿨다운을 푸는 것은 EmailCodeFlowTest.releasesHeldCooldownWhenRejected
        @Test
        @DisplayName("모양만 바꾼 주소로 다시 요청해도 계정 주소의 쿨다운에 걸린다")
        void cooldownFollowsRegisteredAddress() {
            givenUser(LOOKALIKE);
            // lenient — 앞선 acquireCooldown(LOOKALIKE) 호출이 인자가 다른 스텁으로 걸리지 않게
            lenient().doThrow(new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS))
                    .when(emailCodeFlow).acquireCooldown(EMAIL, LOOKALIKE);

            assertCode(() -> service.sendResetCode(LOOKALIKE), AuthErrorCode.TOO_MANY_REQUESTS);

            then(emailCodeFlow).should(never()).send(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("verifyResetCode")
    class VerifyResetCode {

        @Test
        @DisplayName("코드가 맞으면 리셋 토큰을 주소가 아니라 계정 id 에 매핑한다")
        void issuesTokenMappedToAccount() {
            User user = givenUser(EMAIL);

            String token = service.verifyResetCode(EMAIL, CODE);

            assertThat(token).isNotBlank();
            InOrder order = inOrder(emailCodeFlow, repository);
            then(emailCodeFlow).should(order).verify(EmailCodePurpose.PASSWORD_RESET, EMAIL, CODE);
            then(repository).should(order).saveToken(token, user.getPublicId());
        }

        @Test
        @DisplayName("모양만 비슷한 주소로 확인해도 계정 주소의 코드 하나만 본다")
        void verifiesAgainstRegisteredAddress() {
            givenUser(LOOKALIKE);

            service.verifyResetCode(LOOKALIKE, CODE);

            then(emailCodeFlow).should().verify(EmailCodePurpose.PASSWORD_RESET, EMAIL, CODE);
            then(emailCodeFlow).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("계정이 없는 주소면 코드가 틀린 것과 같이 AUTH-003")
        void unknownAddressLooksLikeWrongCode() {
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(Optional.empty());

            assertCode(() -> service.verifyResetCode(EMAIL, CODE), AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(emailCodeFlow).shouldHaveNoInteractions();
            then(repository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("코드가 틀리거나 없거나 시도 상한을 넘으면 그 오류를 그대로 던지고 리셋 토큰을 만들지 않는다")
        void rejectedCodeIssuesNoToken() {
            givenUser(EMAIL);
            willThrow(new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS))
                    .given(emailCodeFlow).verify(EmailCodePurpose.PASSWORD_RESET, EMAIL, "ZZZZZZ");

            assertCode(() -> service.verifyResetCode(EMAIL, "ZZZZZZ"), AuthErrorCode.TOO_MANY_REQUESTS);

            then(repository).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("resetPassword")
    class ResetPassword {

        private static final String TOKEN = "550e8400-e29b-41d4-a716-446655440000";

        @Test
        @DisplayName("토큰을 GETDEL로 소비하고 새 비밀번호를 인코딩해서 저장한다")
        void consumesTokenAndEncodes() {
            User user = givenTokenMapsToUser();

            service.resetPassword(TOKEN, RAW_PASSWORD);

            then(repository).should().consumeToken(TOKEN);
            assertThat(passwordEncoder.matches(RAW_PASSWORD, user.getPassword())).isTrue();
        }

        @Test
        @DisplayName("재설정하면 기존 refresh 토큰을 끊는다")
        void revokesRefreshToken() {
            User user = givenTokenMapsToUser();

            service.resetPassword(TOKEN, RAW_PASSWORD);

            then(refreshTokenService).should().revokeAll(user.getPublicId());
        }

        @Test
        @DisplayName("토큰이 없거나 만료됐거나 이미 쓴 것이면 AUTH-011을 던진다")
        void rejectsUnusableToken() {
            given(repository.consumeToken(TOKEN)).willReturn(Optional.empty());

            assertCode(() -> service.resetPassword(TOKEN, RAW_PASSWORD), AuthErrorCode.INVALID_TOKEN);

            then(userRepository).shouldHaveNoInteractions();
            then(refreshTokenService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("매핑된 계정이 없으면 AUTH-020을 던진다")
        void rejectsMissingUser() {
            given(repository.consumeToken(TOKEN)).willReturn(Optional.of("gone"));
            given(userRepository.findByPublicId("gone")).willReturn(Optional.empty());

            assertCode(() -> service.resetPassword(TOKEN, RAW_PASSWORD), AuthErrorCode.USER_NOT_FOUND);

            then(refreshTokenService).shouldHaveNoInteractions();
        }

        // 토큰은 이메일 가입 계정에만 발급되지만(verifyResetCode 가 HARUCUT 으로만 찾는다), 쓰는 쪽에서도 한 번 더 거른다
        @Test
        @DisplayName("토큰이 소셜 계정에 매핑돼 있으면 AUTH-020 — 비밀번호를 만들지 않고 세션도 끊지 않는다")
        void rejectsSocialAccount() {
            User social = UserFixtures.socialUser("user@kakao.com", Provider.KAKAO);
            given(repository.consumeToken(TOKEN)).willReturn(Optional.of(social.getPublicId()));
            given(userRepository.findByPublicId(social.getPublicId())).willReturn(Optional.of(social));

            assertCode(() -> service.resetPassword(TOKEN, RAW_PASSWORD), AuthErrorCode.USER_NOT_FOUND);

            assertThat(social.getPassword()).isNull();
            then(refreshTokenService).shouldHaveNoInteractions();
        }

        private User givenTokenMapsToUser() {
            User user = UserFixtures.localUser(EMAIL, "$2a$04$oldhasholdhasholdhash");
            given(repository.consumeToken(TOKEN)).willReturn(Optional.of(user.getPublicId()));
            given(userRepository.findByPublicId(user.getPublicId())).willReturn(Optional.of(user));
            return user;
        }
    }

    /** 이 주소로 찾으면 EMAIL 로 가입한 계정이 나온다 */
    private User givenUser(String lookup) {
        User user = UserFixtures.localUser(EMAIL, "$2a$04$hash");
        given(userRepository.findByProviderAndEmail(Provider.HARUCUT, lookup)).willReturn(Optional.of(user));
        return user;
    }
}
