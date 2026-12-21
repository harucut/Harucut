package com.harucut.auth.password;

import com.harucut.auth.email.EmailRateLimit;
import com.harucut.auth.email.VerificationCodeGenerator;
import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.service.RefreshTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.mail.MailService;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.*;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
class PasswordResetServiceTest {

    private static final String EMAIL = "user@harucut.com";
    private static final String CODE = "ABC234";
    private static final String RAW_PASSWORD = "newpassword123";

    @Mock
    private VerificationCodeGenerator generator;

    @Mock
    private RefreshTokenService refreshTokenService;

    @Mock
    private EmailRateLimit emailRateLimit;

    @Mock
    private PasswordResetRepository repository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private MailService mailService;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);

    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        service = new PasswordResetService(
                generator,
                repository,
                emailRateLimit,
                userRepository,
                passwordEncoder,
                refreshTokenService,
                mailService
        );
    }

    @Nested
    @DisplayName("sendResetCode")
    class SendResetCode {

        @Test
        @DisplayName("생성한 코드를 계정 주소로 저장한다")
        void storesCodeWithTtl() {
            givenCooldownAcquired();
            givenRegistered(true);
            given(generator.generate()).willReturn(CODE);

            service.sendResetCode(EMAIL);

            then(repository).should().saveCode(EMAIL, CODE);
            then(emailRateLimit).should(never()).releaseCooldown(any());
        }

        @Test
        @DisplayName("재설정 템플릿의 코드 자리에 생성한 코드를 넣어 발송한다")
        void sendsResetTemplate() {
            givenCooldownAcquired();
            givenRegistered(true);
            given(generator.generate()).willReturn(CODE);

            service.sendResetCode(EMAIL);

            then(mailService).should().sendHtml(eq(EMAIL), any(), contains(CODE));
        }

        @Test
        @DisplayName("가입되지 않은 이메일이면 AUTH-020을 던지고 코드를 저장하지 않는다")
        void rejectsUnknownEmail() {
            givenCooldownAcquired();
            givenRegistered(false);

            assertThatThrownBy(() -> service.sendResetCode(EMAIL))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.USER_NOT_FOUND);

            then(repository).shouldHaveNoInteractions();
            then(mailService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("쿨다운 중이면 AUTH-040을 던지고 가입 여부도 보지 않는다")
        void rejectedWhileCooldown() {
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(false);

            assertThatThrownBy(() -> service.sendResetCode(EMAIL))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.TOO_MANY_REQUESTS);

            then(userRepository).shouldHaveNoInteractions();
            then(repository).shouldHaveNoInteractions();
            then(mailService).shouldHaveNoInteractions();
        }

        /*
         * users.email 은 악센트를 가리지 않는 콜레이션이라 모양만 비슷한 주소로도 계정이 찾아진다(2026-11-30 보안 점검).
         * 코드는 입력한 주소가 아니라 계정에 저장된 주소로만 간다 — 비슷한 모양의 다른 메일함이 코드를 받지 못한다.
         */
        @Test
        @DisplayName("모양만 비슷한 주소로 요청해도 코드는 계정에 저장된 주소로만 보내고 그 주소를 열쇠로 둔다")
        void sendsOnlyToRegisteredAddress() {
            String lookalike = "user@harucüt.com";
            given(emailRateLimit.tryAcquireCooldown(lookalike)).willReturn(true);
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(true);
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, lookalike))
                    .willReturn(Optional.of(UserFixtures.localUser(EMAIL, "$2a$04$hash")));
            given(generator.generate()).willReturn(CODE);

            service.sendResetCode(lookalike);

            then(mailService).should().sendHtml(eq(EMAIL), any(), contains(CODE));
            then(mailService).should(never()).sendHtml(eq(lookalike), any(), any());
            then(repository).should().saveCode(EMAIL, CODE);
        }

        // Codex 리뷰 #78 — 입력 주소로만 쿨다운을 걸면 모양만 바꾼 주소로 갈아 가며 같은 사람에게 메일을 퍼부을 수 있었다
        @Test
        @DisplayName("모양만 바꾼 주소로 다시 요청해도 계정 주소의 쿨다운에 걸린다")
        void cooldownFollowsRegisteredAddress() {
            String lookalike = "user@harucüt.com";
            given(emailRateLimit.tryAcquireCooldown(lookalike)).willReturn(true);
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(false);
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, lookalike))
                    .willReturn(Optional.of(UserFixtures.localUser(EMAIL, "$2a$04$hash")));

            assertThatThrownBy(() -> service.sendResetCode(lookalike))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.TOO_MANY_REQUESTS);
            then(emailRateLimit).should().releaseCooldown(lookalike);
            then(repository).shouldHaveNoInteractions();
            then(mailService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("SMTP 전송이 실패하면 AUTH-090으로 감싸고 쿨다운을 푼다")
        void releasesCooldownOnMailFailure() {
            givenCooldownAcquired();
            givenRegistered(true);
            given(generator.generate()).willReturn(CODE);
            willThrow(new MailSendException("smtp down"))
                    .given(mailService).sendHtml(any(), any(), any());

            assertThatThrownBy(() -> service.sendResetCode(EMAIL))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.EMAIL_SEND_FAILED);

            then(emailRateLimit).should().releaseCooldown(EMAIL);
        }
    }

    @Nested
    @DisplayName("verifyResetCode")
    class VerifyResetCode {

        @Test
        @DisplayName("코드가 맞으면 code를 지우고 리셋 토큰을 주소가 아니라 계정 id 에 매핑한다")
        void issuesTokenMappedToAccount() {
            User user = givenUser();
            given(repository.findCode(EMAIL)).willReturn(Optional.of(CODE));

            String token = service.verifyResetCode(EMAIL, CODE);

            then(repository).should().removeCode(EMAIL);
            then(repository).should().saveToken(token, user.getPublicId());
        }

        @Test
        @DisplayName("모양만 비슷한 주소로 확인해도 계정 주소의 코드 하나만 본다")
        void verifiesAgainstRegisteredAddress() {
            String lookalike = "user@harucüt.com";
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, lookalike))
                    .willReturn(Optional.of(UserFixtures.localUser(EMAIL, "$2a$04$hash")));
            given(repository.findCode(EMAIL)).willReturn(Optional.of(CODE));

            service.verifyResetCode(lookalike, CODE);

            then(repository).should(never()).findCode(lookalike);
        }

        @Test
        @DisplayName("계정이 없는 주소면 코드가 틀린 것과 같이 AUTH-003")
        void unknownAddressLooksLikeWrongCode() {
            given(userRepository.findByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.verifyResetCode(EMAIL, CODE))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_VERIFICATION_CODE);
            then(repository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("소문자로 입력해도 검증에 성공한다")
        void verifiesIgnoringCase() {
            givenUser();
            given(repository.findCode(EMAIL)).willReturn(Optional.of(CODE.toLowerCase()));

            String token = service.verifyResetCode(EMAIL, CODE);

            assertThat(token).isNotBlank();
        }

        @Test
        @DisplayName("코드가 틀리면 AUTH-003을 던지되 재시도할 수 있게 code를 남긴다")
        void wrongCodeKeepsCodeForRetry() {
            givenUser();
            given(repository.findCode(EMAIL)).willReturn(Optional.of("ZZZZZZ"));

            assertThatThrownBy(() -> service.verifyResetCode(EMAIL, CODE))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(repository).should(never()).removeCode(any());
            then(repository).should(never()).saveToken(any(), any());
        }

        @Test
        @DisplayName("저장된 코드가 없으면(만료) AUTH-003을 던진다")
        void missingCodeRejected() {
            givenUser();
            given(repository.findCode(EMAIL)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.verifyResetCode(EMAIL, CODE))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(repository).should(never()).removeCode(any());
            then(repository).should(never()).saveToken(any(), any());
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

            assertThatThrownBy(() -> service.resetPassword(TOKEN, RAW_PASSWORD))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);

            then(userRepository).shouldHaveNoInteractions();
            then(refreshTokenService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("매핑된 계정이 없으면 AUTH-020을 던진다")
        void rejectsMissingUser() {
            given(repository.consumeToken(TOKEN)).willReturn(Optional.of("gone"));
            given(userRepository.findByPublicId("gone")).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.resetPassword(TOKEN, RAW_PASSWORD))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.USER_NOT_FOUND);

            then(refreshTokenService).shouldHaveNoInteractions();
        }

        private User givenTokenMapsToUser() {
            User user = UserFixtures.localUser(EMAIL, "$2a$04$oldhasholdhasholdhash");
            given(repository.consumeToken(TOKEN)).willReturn(Optional.of(user.getPublicId()));
            given(userRepository.findByPublicId(user.getPublicId())).willReturn(Optional.of(user));
            return user;
        }
    }

    private void givenCooldownAcquired() {
        given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(true);
    }

    private void givenRegistered(boolean registered) {
        given(userRepository.findByProviderAndEmail(Provider.HARUCUT, EMAIL))
                .willReturn(registered ? Optional.of(UserFixtures.localUser(EMAIL, "$2a$04$hash")) : Optional.empty());
    }

    private User givenUser() {
        User user = UserFixtures.localUser(EMAIL, "$2a$04$hash");
        given(userRepository.findByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(Optional.of(user));
        return user;
    }

    @Test
    @DisplayName("재설정 코드를 틀린 횟수가 상한을 넘으면 코드를 지우고 AUTH-040 — 대입으로 계정을 뺏지 못한다")
    void removesResetCodeWhenMissesExceeded() {
        given(userRepository.findByProviderAndEmail(Provider.HARUCUT, "a@b.c"))
                .willReturn(Optional.of(UserFixtures.localUser("a@b.c", "$2a$04$hash")));
        given(repository.findCode("a@b.c")).willReturn(Optional.of("ABCDEF"));
        given(emailRateLimit.codeAttemptsExceeded("a@b.c")).willReturn(true);

        assertThatThrownBy(() -> service.verifyResetCode("a@b.c", "ZZZZZZ"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Too many");
        then(repository).should().removeCode("a@b.c");
        then(repository).should(never()).saveToken(anyString(), anyString());
    }

    @Test
    @DisplayName("일일 발송 상한을 넘으면 이미 보낸 재설정 코드를 덮어쓰지 않고 GEN-061")
    void dailyLimitKeepsExistingResetCode() {
        given(emailRateLimit.tryAcquireCooldown("a@b.c")).willReturn(true);
        given(userRepository.findByProviderAndEmail(Provider.HARUCUT, "a@b.c"))
                .willReturn(Optional.of(UserFixtures.localUser("a@b.c", "$2a$04$hash")));
        given(emailRateLimit.dailySendLimitExceeded()).willReturn(true);

        assertThatThrownBy(() -> service.sendResetCode("a@b.c"))
                .isInstanceOf(BusinessException.class);
        then(repository).should(never()).saveCode(anyString(), anyString());
        then(emailRateLimit).should().releaseCooldown("a@b.c");
    }
}
