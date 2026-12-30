package com.harucut.auth.security;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.BusinessException;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

/** 어느 요청에서 계정 상태를 다시 보는가. 판정 자체는 AccountStateGuardTest */
class AccountStateInterceptorTest {

    private static final AuthenticatedUser USER = new AuthenticatedUser("public-id-1", UserRole.ROLE_ADMIN, UserStatus.ACTIVE);

    private final AccountStateGuard guard = mock(AccountStateGuard.class);
    private final AccountStateInterceptor interceptor = new AccountStateInterceptor(guard);
    private final HandlerMethod handler = mock(HandlerMethod.class);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/events/abc/photos", "/api/auth/me/events", "/api/auth/projects/p1",
            "/api/auth/workspaces", "/api/auth/booth-devices/d1", "/api/auth/invitations/i1"})
    @DisplayName("사진·행사 관리 경로는 로그인한 계정의 지금 상태를 본다 — ADMIN 은 요구하지 않는다")
    void checkedPaths(String path) {
        signIn(USER);

        assertThat(preHandle(path, handler)).isTrue();

        then(guard).should().requireUsable("public-id-1", false);
    }

    @Test
    @DisplayName("관리자 경로는 지금도 ADMIN 인지까지 본다")
    void adminPath() {
        signIn(USER);

        assertThat(preHandle("/api/admin/users", handler)).isTrue();

        then(guard).should().requireUsable("public-id-1", true);
    }

    @Test
    @DisplayName("판정이 던진 거절은 그대로 올라간다(공통 오류 봉투로 나간다)")
    void rejectionPropagates() {
        signIn(USER);
        willThrow(new BusinessException(AuthErrorCode.ACCOUNT_BLOCKED)).given(guard).requireUsable("public-id-1", false);

        assertCode(() -> preHandle("/api/auth/workspaces", handler), AuthErrorCode.ACCOUNT_BLOCKED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/user/info", "/api/auth/status", "/api/harucut/exit", "/api/auth/frames"})
    @DisplayName("그 밖의 경로는 로그인해 있어도 조회하지 않는다")
    void uncheckedPaths(String path) {
        signIn(USER);

        assertThat(preHandle(path, handler)).isTrue();

        then(guard).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("컨트롤러 메서드가 아닌 핸들러(정적 자원 등)는 건너뛴다")
    void nonControllerHandler() {
        signIn(USER);

        assertThat(preHandle("/api/admin/users", new Object())).isTrue();

        then(guard).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("비로그인·익명이면 조회하지 않고 넘긴다 — 인가는 보안 필터 체인의 몫이다")
    void unauthenticated() {
        assertThat(preHandle("/api/admin/users", handler)).isTrue();

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertThat(preHandle("/api/admin/users", handler)).isTrue();

        then(guard).shouldHaveNoInteractions();
    }

    private boolean preHandle(String path, Object handler) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        return interceptor.preHandle(request, new MockHttpServletResponse(), handler);
    }

    private static void signIn(AuthenticatedUser user) {
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(user, null, user.authorities());
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
