package com.harucut.auth.controller;

import com.harucut.auth.email.EmailVerificationService;
import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.service.AuthRateLimits;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;

@SecuredWebMvcTest(EmailAuthController.class)
class EmailAuthControllerTest extends SecurityBeansMockSupport {

    private static final String CODE_URI = "/api/email-auth/code";
    private static final String VERIFY_URI = "/api/email-auth/verification";

    @Autowired
    private MockMvcTester mockMvc;

    @MockitoBean
    private AuthRateLimits authRateLimits;

    @MockitoBean
    private EmailVerificationService emailVerificationService;

    @Nested
    @DisplayName("POST /api/email-auth/code")
    class SendCode {

        @Test
        @DisplayName("로그인 없이 부를 수 있고, 빈도 제한을 본 뒤 정규화한 이메일로 코드를 보낸다")
        void sendsToNormalizedEmail() {
            assertThat(post(CODE_URI, """
                    {"email":"  User@Harucut.com  "}"""))
                    .hasStatusOk()
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-000"));

            InOrder order = inOrder(authRateLimits, emailVerificationService);
            order.verify(authRateLimits).checkMailRequest(any());
            order.verify(emailVerificationService).sendVerificationCode("user@harucut.com");
        }

        @Test
        @DisplayName("IP 빈도 제한에 걸리면 429 GEN-061이고 메일을 보내지 않는다")
        void rateLimited() {
            willThrow(new BusinessException(GlobalErrorCode.TOO_MANY_REQUESTS))
                    .given(authRateLimits).checkMailRequest(any());

            assertThat(post(CODE_URI, """
                    {"email":"user@harucut.com"}"""))
                    .hasStatus(HttpStatus.TOO_MANY_REQUESTS)
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-061"));

            then(emailVerificationService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("이메일 형식이 아니거나 없으면 GEN-003이고 빈도 제한도 세지 않는다")
        void invalidEmail() {
            assertInvalid(post(CODE_URI, """
                    {"email":"not-an-email"}"""), "email");
            assertInvalid(post(CODE_URI, "{}"), "email");

            then(authRateLimits).shouldHaveNoInteractions();
            then(emailVerificationService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("서비스의 거절(이미 가입 AUTH-030)은 그 코드 그대로 409로 나간다")
        void alreadyRegistered() {
            willThrow(new BusinessException(AuthErrorCode.EMAIL_ALREADY_IN_USE))
                    .given(emailVerificationService).sendVerificationCode("user@harucut.com");

            assertThat(post(CODE_URI, """
                    {"email":"user@harucut.com"}"""))
                    .hasStatus(HttpStatus.CONFLICT)
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("AUTH-030"));
        }
    }

    @Nested
    @DisplayName("POST /api/email-auth/verification")
    class Verify {

        @Test
        @DisplayName("이메일은 정규화하고 코드는 앞뒤 공백만 떼어 넘긴다 — 빈도 제한은 보지 않는다")
        void normalizesEmailAndTrimsCode() {
            assertThat(post(VERIFY_URI, """
                    {"email":" User@Harucut.com ","code":"  abC234 "}"""))
                    .hasStatusOk()
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-000"));

            then(emailVerificationService).should().verifyCode("user@harucut.com", "abC234");
            then(authRateLimits).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("code가 없거나 공백뿐이면 GEN-003이고 서비스를 부르지 않는다")
        void blankCode() {
            assertInvalid(post(VERIFY_URI, """
                    {"email":"user@harucut.com"}"""), "code");
            assertInvalid(post(VERIFY_URI, """
                    {"email":"user@harucut.com","code":"   "}"""), "code");

            then(emailVerificationService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("틀린 코드(AUTH-003)는 400으로 나간다")
        void wrongCode() {
            willThrow(new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE))
                    .given(emailVerificationService).verifyCode("user@harucut.com", "ZZZZZZ");

            assertThat(post(VERIFY_URI, """
                    {"email":"user@harucut.com","code":"ZZZZZZ"}"""))
                    .hasStatus(HttpStatus.BAD_REQUEST)
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("AUTH-003"));
        }
    }

    private void assertInvalid(MockMvcTester.MockMvcRequestBuilder request, String field) {
        assertThat(request)
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", f -> assertThat(f).isEqualTo(field));
    }

    private MockMvcTester.MockMvcRequestBuilder post(String uri, String json) {
        return mockMvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(json);
    }
}
