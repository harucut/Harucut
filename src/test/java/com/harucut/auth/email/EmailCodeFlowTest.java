package com.harucut.auth.email;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.mail.MailService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;

import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@DisplayName("메일 코드 발송·검증 — 가입 인증과 비밀번호 재설정이 같이 쓰는 흐름")
class EmailCodeFlowTest {

    private static final String EMAIL = "user@harucut.com";
    private static final String LOOKALIKE = "user@harucüt.com";
    private static final String CODE = "ABC234";

    @Mock
    private VerificationCodeGenerator generator;

    @Mock
    private EmailCodeRepository repository;

    @Mock
    private EmailRateLimit emailRateLimit;

    @Mock
    private MailService mailService;

    private EmailCodeFlow flow;

    @BeforeEach
    void setUp() {
        flow = new EmailCodeFlow(generator, repository, emailRateLimit, mailService);
    }

    @Nested
    @DisplayName("acquireCooldown")
    class AcquireCooldown {

        @Test
        @DisplayName("쿨다운을 잡으면 통과하고 아무것도 풀지 않는다")
        void acquires() {
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(true);

            flow.acquireCooldown(EMAIL, LOOKALIKE);

            then(emailRateLimit).should(never()).releaseCooldown(any());
        }

        @Test
        @DisplayName("쿨다운 중이면 AUTH-040을 던진다")
        void rejectedWhileCooldown() {
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(false);

            assertCode(() -> flow.acquireCooldown(EMAIL), AuthErrorCode.TOO_MANY_REQUESTS);

            then(emailRateLimit).should(never()).releaseCooldown(any());
        }

        @Test
        @DisplayName("못 잡으면 앞서 잡아 둔 주소의 쿨다운을 풀고 AUTH-040을 던진다")
        void releasesHeldCooldownWhenRejected() {
            given(emailRateLimit.tryAcquireCooldown(EMAIL)).willReturn(false);

            assertCode(() -> flow.acquireCooldown(EMAIL, LOOKALIKE), AuthErrorCode.TOO_MANY_REQUESTS);

            then(emailRateLimit).should().releaseCooldown(LOOKALIKE);
            then(emailRateLimit).should(never()).releaseCooldown(EMAIL);
        }
    }

    @Nested
    @DisplayName("send")
    class Send {

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("생성한 코드를 받는 주소를 열쇠로 저장하고, 쿨다운은 그대로 둔다")
        void storesCode(EmailCodePurpose purpose) {
            given(generator.generate()).willReturn(CODE);

            flow.send(purpose, EMAIL, List.of(EMAIL));

            then(repository).should().save(purpose, EMAIL, CODE);
            then(emailRateLimit).should(never()).releaseCooldown(any());
        }

        @ParameterizedTest
        @CsvSource({
                "SIGNUP, [Harucut] 회원가입 이메일 인증 코드입니다.",
                "PASSWORD_RESET, [Harucut] 비밀번호 재설정 코드입니다."
        })
        @DisplayName("쓰임새의 제목으로, 템플릿의 자리를 모두 채워 생성한 코드가 든 본문을 받는 주소로만 보낸다")
        void sendsRenderedTemplate(EmailCodePurpose purpose, String subject) {
            given(generator.generate()).willReturn(CODE);

            flow.send(purpose, EMAIL, List.of(LOOKALIKE, EMAIL));

            ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
            then(mailService).should().sendHtml(eq(EMAIL), eq(subject), html.capture());
            then(mailService).shouldHaveNoMoreInteractions();
            assertThat(html.getValue()).contains(CODE).doesNotContain("{{");
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("일일 발송 상한을 넘으면 보내지 않고 GEN-061 — 이미 보낸 코드를 덮어쓰지 않고, 잡아 둔 쿨다운은 모두 풀어 준다")
        void stopsAtDailyLimit(EmailCodePurpose purpose) {
            given(emailRateLimit.dailySendLimitExceeded()).willReturn(true);

            assertCode(() -> flow.send(purpose, EMAIL, List.of(LOOKALIKE, EMAIL)), GlobalErrorCode.TOO_MANY_REQUESTS);

            then(repository).shouldHaveNoInteractions();
            then(mailService).shouldHaveNoInteractions();
            then(emailRateLimit).should().releaseCooldown(LOOKALIKE);
            then(emailRateLimit).should().releaseCooldown(EMAIL);
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("SMTP 전송이 실패하면 MailException을 AUTH-090으로 감싸고, 잡아 둔 쿨다운을 모두 풀어 즉시 재요청을 허용한다")
        void releasesCooldownsOnMailFailure(EmailCodePurpose purpose) {
            given(generator.generate()).willReturn(CODE);
            willThrow(new MailSendException("smtp down"))
                    .given(mailService).sendHtml(any(), any(), any());

            assertCode(() -> flow.send(purpose, EMAIL, List.of(LOOKALIKE, EMAIL)), AuthErrorCode.EMAIL_SEND_FAILED);

            then(emailRateLimit).should().releaseCooldown(LOOKALIKE);
            then(emailRateLimit).should().releaseCooldown(EMAIL);
        }
    }

    @Nested
    @DisplayName("verify")
    class Verify {

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("코드가 일치하면 code를 지운다")
        void consumesMatchingCode(EmailCodePurpose purpose) {
            given(repository.find(purpose, EMAIL)).willReturn(Optional.of(CODE));

            flow.verify(purpose, EMAIL, CODE);

            then(repository).should().remove(purpose, EMAIL);
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("대소문자가 달라도 검증에 성공한다 — 입력이 소문자여도, 저장된 코드가 소문자여도")
        void verifiesIgnoringCase(EmailCodePurpose purpose) {
            given(repository.find(purpose, EMAIL)).willReturn(Optional.of(CODE), Optional.of(CODE.toLowerCase()));

            flow.verify(purpose, EMAIL, CODE.toLowerCase());
            flow.verify(purpose, EMAIL, CODE);

            then(emailRateLimit).shouldHaveNoInteractions();
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("코드가 틀리면 AUTH-003을 던지되 재시도할 수 있게 code를 남긴다")
        void wrongCodeKeepsCodeForRetry(EmailCodePurpose purpose) {
            given(repository.find(purpose, EMAIL)).willReturn(Optional.of(CODE));

            assertCode(() -> flow.verify(purpose, EMAIL, "ZZZZZZ"), AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(repository).should(never()).remove(any(), any());
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("코드가 만료되거나 발급된 적이 없으면 AUTH-003을 던진다 — 틀린 횟수로 세지 않는다")
        void missingCode(EmailCodePurpose purpose) {
            given(repository.find(purpose, EMAIL)).willReturn(Optional.empty());

            assertCode(() -> flow.verify(purpose, EMAIL, CODE), AuthErrorCode.INVALID_VERIFICATION_CODE);

            then(repository).should(never()).remove(any(), any());
            then(emailRateLimit).shouldHaveNoInteractions();
        }

        @ParameterizedTest
        @EnumSource(EmailCodePurpose.class)
        @DisplayName("코드를 틀린 횟수가 상한을 넘으면 코드를 지우고 AUTH-040 — 대입으로 뚫지 못한다")
        void removesCodeWhenMissesExceeded(EmailCodePurpose purpose) {
            given(repository.find(purpose, EMAIL)).willReturn(Optional.of(CODE));
            given(emailRateLimit.codeAttemptsExceeded(EMAIL)).willReturn(true);

            assertCode(() -> flow.verify(purpose, EMAIL, "ZZZZZZ"), AuthErrorCode.TOO_MANY_REQUESTS);

            then(repository).should().remove(purpose, EMAIL);
        }
    }
}
