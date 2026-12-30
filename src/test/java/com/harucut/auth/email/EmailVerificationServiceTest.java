package com.harucut.auth.email;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.BusinessException;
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

import java.util.List;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

// 쿨다운·일일 상한·코드 저장·메일 발송·코드 대조는 EmailCodeFlowTest 가 본다. 여기는 가입 인증만의 사전 조건과 검증 뒤 할 일
@ExtendWith(MockitoExtension.class)
class EmailVerificationServiceTest {

    private static final String EMAIL = "user@harucut.com";
    private static final String CODE = "ABC234";

    @Mock
    private EmailCodeFlow emailCodeFlow;

    @Mock
    private EmailVerificationRepository repository;

    @Mock
    private UserRepository userRepository;

    private EmailVerificationService service;

    @BeforeEach
    void setUp() {
        service = new EmailVerificationService(emailCodeFlow, repository, userRepository);
    }

    @Nested
    @DisplayName("sendVerificationCode")
    class SendVerificationCode {

        @Test
        @DisplayName("가입되지 않은 주소면 그 주소의 쿨다운을 잡고 가입 인증 코드를 그 주소로 보낸다")
        void sendsSignupCode() {
            given(userRepository.existsByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(false);

            service.sendVerificationCode(EMAIL);

            InOrder order = inOrder(emailCodeFlow);
            then(emailCodeFlow).should(order).acquireCooldown(EMAIL);
            then(emailCodeFlow).should(order).send(EmailCodePurpose.SIGNUP, EMAIL, List.of(EMAIL));
        }

        @Test
        @DisplayName("쿨다운 중이면 AUTH-040을 던지고 가입 여부도 보지 않고 메일을 보내지 않는다")
        void rejectedWhileCooldown() {
            willThrow(new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS)).given(emailCodeFlow).acquireCooldown(EMAIL);

            assertCode(() -> service.sendVerificationCode(EMAIL), AuthErrorCode.TOO_MANY_REQUESTS);

            then(userRepository).shouldHaveNoInteractions();
            then(emailCodeFlow).should(never()).send(any(), any(), any());
        }

        @Test
        @DisplayName("이미 가입된 이메일이면 AUTH-030을 던지고 코드를 저장하지도 보내지도 않는다")
        void rejectsAlreadyRegistered() {
            given(userRepository.existsByProviderAndEmail(Provider.HARUCUT, EMAIL)).willReturn(true);

            assertCode(() -> service.sendVerificationCode(EMAIL), AuthErrorCode.EMAIL_ALREADY_IN_USE);

            then(emailCodeFlow).should(never()).send(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("verifyCode")
    class VerifyCode {

        @Test
        @DisplayName("가입 인증 코드가 맞으면 verified를 심는다")
        void promotesToVerified() {
            service.verifyCode(EMAIL, CODE);

            InOrder order = inOrder(emailCodeFlow, repository);
            then(emailCodeFlow).should(order).verify(EmailCodePurpose.SIGNUP, EMAIL, CODE);
            then(repository).should(order).markVerified(EMAIL);
        }

        @Test
        @DisplayName("코드가 틀리거나 없으면 그 오류를 그대로 던지고 verified를 심지 않는다")
        void rejectedCodeIsNotVerified() {
            willThrow(new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE))
                    .given(emailCodeFlow).verify(EmailCodePurpose.SIGNUP, EMAIL, "ZZZZZZ");

            assertCode(() -> service.verifyCode(EMAIL, "ZZZZZZ"), AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(repository).should(never()).markVerified(any());
        }
    }

    @Nested
    @DisplayName("requireVerified / clearVerified")
    class VerifiedFlag {

        @Test
        @DisplayName("verified 키가 있으면 통과시키되 지우지 않는다")
        void passesWithoutClearing() {
            given(repository.isVerified(EMAIL)).willReturn(true);

            assertThatCode(() -> service.requireVerified(EMAIL))
                    .doesNotThrowAnyException();

            then(repository).should(never()).removeVerified(any());
        }

        @Test
        @DisplayName("verified 키가 없으면 AUTH-004를 던진다")
        void rejectsUnverified() {
            given(repository.isVerified(EMAIL)).willReturn(false);

            assertCode(() -> service.requireVerified(EMAIL), AuthErrorCode.EMAIL_NOT_VERIFIED);
        }

        @Test
        @DisplayName("clearVerified는 상태를 보지 않고 지운다")
        void clearsWithoutChecking() {
            service.clearVerified(EMAIL);

            then(repository).should().removeVerified(EMAIL);
            then(repository).should(never()).isVerified(any());
        }
    }
}
