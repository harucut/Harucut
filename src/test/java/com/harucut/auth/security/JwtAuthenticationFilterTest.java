package com.harucut.auth.security;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.config.SecurityPaths;
import com.harucut.support.AuthTestObjects;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

/**
 * 필터 하나만 세워 다음 필터가 보는 인증 객체를 직접 본다. 체인 전체에 건 동작(상태 코드·인가)은 SecurityFilterChainTest,
 * 정지 계정의 실제 흐름은 AccountBlockIntegrationTest 가 본다.
 */
class JwtAuthenticationFilterTest {

    private static final String PUBLIC_ID = "public-id-1";
    private static final String PROTECTED_PATH = "/api/auth/status";
    private static final String PUBLIC_PATH = "/api/notices";

    private final JwtTokenService jwtTokenService =
            AuthTestObjects.jwtTokenService(FixedClockConfig.at(LocalDateTime.of(2026, 11, 2, 9, 0)));
    private final AccountStateGuard accountStateGuard = mock(AccountStateGuard.class);
    private final JwtAuthenticationFilter filter = new JwtAuthenticationFilter(SecurityPaths.publicMatcher(), jwtTokenService,
            new CustomAuthenticationEntryPoint(JsonMapper.builder().build()), accountStateGuard);

    private final AtomicBoolean chainCalled = new AtomicBoolean();
    private final AtomicReference<Authentication> seenByChain = new AtomicReference<>();
    private final FilterChain chain = (request, response) -> {
        chainCalled.set(true);
        seenByChain.set(SecurityContextHolder.getContext().getAuthentication());
    };
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("유효한 access 토큰이면 토큰의 사용자·역할·상태를 principal 로 세우고 다음 필터로 넘긴다 — DB 는 보지 않는다")
    void authenticatesFromToken() throws Exception {
        filter.doFilter(request(PROTECTED_PATH, access(UserRole.ROLE_ADMIN, UserStatus.ACTIVE)), response, chain);

        assertThat(chainCalled).isTrue();
        Authentication authentication = seenByChain.get();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getPrincipal()).isEqualTo(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_ADMIN, UserStatus.ACTIVE));
        assertThat(authentication.getName()).isEqualTo(PUBLIC_ID);
        assertThat(authentication.getCredentials()).isNull();
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");
        then(accountStateGuard).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("토큰이 없으면 인증을 세우지 않고 그대로 넘긴다 — 거절은 인가 단계의 몫이다")
    void noTokenPassesThrough() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", PROTECTED_PATH);
        request.setServletPath(PROTECTED_PATH);

        filter.doFilter(request, response, chain);

        assertThat(chainCalled).isTrue();
        assertThat(seenByChain.get()).isNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("정지 토큰은 지금 상태로 본다 — 그사이 해제됐으면 ACTIVE 권한으로, 계정이 없으면 토큰 그대로 BLOCKED 로")
    void blockedTokenUsesCurrentState() throws Exception {
        given(accountStateGuard.current(PUBLIC_ID))
                .willReturn(Optional.of(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE)), Optional.empty());

        filter.doFilter(request(PROTECTED_PATH, access(UserRole.ROLE_USER, UserStatus.BLOCKED)), response, chain);
        assertThat(seenByChain.get().getPrincipal()).isEqualTo(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE));
        assertThat(seenByChain.get().getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_USER");

        filter.doFilter(request(PROTECTED_PATH, access(UserRole.ROLE_USER, UserStatus.BLOCKED)), response, chain);
        assertThat(seenByChain.get().getPrincipal()).isEqualTo(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.BLOCKED));
        assertThat(seenByChain.get().getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_BLOCKED");
    }

    @Test
    @DisplayName("보호 경로에 못 쓰는 토큰이면 401 을 직접 쓰고 다음 필터로 넘기지 않는다 — 남아 있던 인증도 지운다")
    void badTokenOnProtectedPath() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("stale", null, "ROLE_ADMIN"));

        filter.doFilter(request(PROTECTED_PATH, "not-a-jwt"), response, chain);

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":\"AUTH-011\"");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("refresh 토큰을 access 자리에 넣으면 보호 경로에서 401 AUTH-011")
    void refreshTokenIsNotAccess() throws Exception {
        filter.doFilter(request(PROTECTED_PATH, jwtTokenService.createRefreshToken(PUBLIC_ID).value()), response, chain);

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":\"AUTH-011\"");
    }

    @Test
    @DisplayName("공개 경로에 못 쓰는 토큰이 붙어 오면 비로그인으로 넘긴다 — 401 을 쓰지 않고, 남아 있던 인증은 지운다")
    void badTokenOnPublicPath() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("stale", null, "ROLE_ADMIN"));

        filter.doFilter(request(PUBLIC_PATH, "not-a-jwt"), response, chain);

        assertThat(chainCalled).isTrue();
        assertThat(seenByChain.get()).isNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEmpty();
    }

    private String access(UserRole role, UserStatus status) {
        return jwtTokenService.createAccessToken(PUBLIC_ID, role, status).value();
    }

    private static MockHttpServletRequest request(String path, String accessToken) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        request.setCookies(new Cookie("accessToken", accessToken));
        return request;
    }
}
