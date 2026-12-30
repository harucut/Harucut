package com.harucut.auth.security;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 403 의 코드 고르기 — 체인에 건 동작은 SecurityFilterChainTest 가 본다 */
class CustomAccessDeniedHandlerTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("정지 계정이면 AUTH-042")
    void blocked() {
        signIn(UserStatus.BLOCKED);

        assertThat(CustomAccessDeniedHandler.deniedCode()).isEqualTo(AuthErrorCode.ACCOUNT_BLOCKED);
    }

    @ParameterizedTest
    @EnumSource(value = UserStatus.class, names = "BLOCKED", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("정지가 아닌 계정의 거절은 GEN-021")
    void notBlocked(UserStatus status) {
        signIn(status);

        assertThat(CustomAccessDeniedHandler.deniedCode()).isEqualTo(GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("인증이 없거나 우리 principal 이 아니면(익명) GEN-021")
    void noPrincipal() {
        assertThat(CustomAccessDeniedHandler.deniedCode()).isEqualTo(GlobalErrorCode.FORBIDDEN);

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertThat(CustomAccessDeniedHandler.deniedCode()).isEqualTo(GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("응답은 403 과 공통 오류 봉투(JSON)다")
    void writesEnvelope() throws Exception {
        signIn(UserStatus.BLOCKED);
        MockHttpServletResponse response = new MockHttpServletResponse();

        new CustomAccessDeniedHandler(JsonMapper.builder().build())
                .handle(new MockHttpServletRequest(), response, new AccessDeniedException("denied"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(JsonMapper.builder().build().readTree(response.getContentAsString()).path("code").stringValue())
                .isEqualTo("AUTH-042");
    }

    private static void signIn(UserStatus status) {
        AuthenticatedUser user = new AuthenticatedUser("public-id-1", UserRole.ROLE_USER, status);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(user, null, user.authorities()));
    }
}
