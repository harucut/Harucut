package com.harucut.auth.controller;

import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.auth.cookie.CookieManager;
import com.harucut.auth.dto.AuthTokenCookies;
import com.harucut.auth.jwt.JwtProperties;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.auth.service.RefreshTokenService;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.*;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;

@SecuredWebMvcTest(TokenController.class)
@Import(CookieManager.class)
class TokenControllerTest extends SecurityBeansMockSupport {

    private static final String REISSUE_URI = "/api/harucut/reissue";
    private static final String LOGOUT_URI = "/api/harucut/logout";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private Clock clock;

    @MockitoBean
    private RefreshTokenService refreshTokenService;

    @Nested
    @DisplayName("POST /reissue")
    class Reissue {

        @Test
        @DisplayName("refresh 쿠키가 없으면 400 GEN-004이고 서비스를 부르지 않는다")
        void missingCookie() {
            assertThat(mockMvc.post().uri(REISSUE_URI))
                    .hasStatus(HttpStatus.BAD_REQUEST)
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-004"));

            then(refreshTokenService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("정상 재발급이면 200과 새 쿠키 2개가 내려간다")
        void success() {
            given(refreshTokenService.reissue(any())).willReturn(new AuthTokenCookies(
                    ResponseCookie.from(CookieManager.ACCESS_TOKEN, "new-access").httpOnly(true).path("/").build(),
                    ResponseCookie.from(CookieManager.REFRESH_TOKEN, "new-refresh").httpOnly(true).path("/").build()));

            MvcTestResult result = mockMvc.post().uri(REISSUE_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, "whatever"))
                    .exchange();

            assertThat(result).hasStatusOk();

            List<String> cookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
            assertThat(cookies).hasSize(2);
            assertThat(cookies.get(0)).startsWith("accessToken=new-access");
            assertThat(cookies.get(1)).startsWith("refreshToken=new-refresh");
        }

        @Test
        @DisplayName("만료된 access 쿠키가 붙어 있어도 재발급은 통과한다")
        void expiredAccessCookieDoesNotBlock() {
            given(refreshTokenService.reissue(any())).willReturn(new AuthTokenCookies(
                    ResponseCookie.from(CookieManager.ACCESS_TOKEN, "new-access").build(),
                    ResponseCookie.from(CookieManager.REFRESH_TOKEN, "new-refresh").build()));

            assertThat(mockMvc.post().uri(REISSUE_URI)
                    .cookie(cookie(CookieManager.ACCESS_TOKEN, expiredAccessToken()))
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, "whatever")))
                    .hasStatusOk();
        }
    }

    @Nested
    @DisplayName("DELETE /logout")
    class Logout {

        @Test
        @DisplayName("refresh 쿠키의 기기 세션만 끊는다 — 다른 기기는 그대로다")
        void revokesOnlyThisSession() {
            String refresh = jwtTokenService.createRefreshToken("public-id-42").value();

            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, refresh))
                    .exchange();

            assertThat(result).hasStatusOk();
            then(refreshTokenService).should().revokeSession(jwtTokenService.parse(refresh));
            then(refreshTokenService).should(never()).revokeAll(anyString());
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("access 쿠키만 있으면 어느 세션인지 모른다 — 쿠키만 지우고 세션은 건드리지 않는다")
        void accessCookieAloneRevokesNothing() {
            User user = UserFixtures.localUser("user@harucut.com", "encoded", UserStatus.ACTIVE, UserRole.ROLE_USER);

            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.ACCESS_TOKEN, accessToken(user)))
                    .exchange();

            assertThat(result).hasStatusOk();
            then(refreshTokenService).shouldHaveNoInteractions();
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("토큰이 하나도 없어도 200이고 Redis를 건드리지 않는다")
        void noTokenStillSucceeds() {
            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI).exchange();

            assertThat(result).hasStatusOk()
                    .bodyJson()
                    .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-000"));

            then(refreshTokenService).shouldHaveNoInteractions();
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("쓰레기 refresh 쿠키여도 200이고 Redis를 건드리지 않는다")
        void garbageRefreshCookieStillSucceeds() {
            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, "not-a-jwt-at-all"))
                    .exchange();

            assertThat(result).hasStatusOk();
            then(refreshTokenService).shouldHaveNoInteractions();
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("refresh 쿠키 자리에 access 토큰이 들어 있으면 세션을 건드리지 않고 쿠키만 지운다")
        void accessTokenInRefreshCookieRevokesNothing() {
            User user = UserFixtures.localUser("user@harucut.com", "encoded", UserStatus.ACTIVE, UserRole.ROLE_USER);

            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, accessToken(user)))
                    .exchange();

            assertThat(result).hasStatusOk();
            then(refreshTokenService).shouldHaveNoInteractions();
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("값이 빈 refresh 쿠키는 없는 것과 같다")
        void blankRefreshCookie() {
            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, ""))
                    .exchange();

            assertThat(result).hasStatusOk();
            then(refreshTokenService).shouldHaveNoInteractions();
            assertExpiredCookies(result);
        }

        @Test
        @DisplayName("전체 기기 로그아웃 경로는 없다 — DELETE /logout/all 은 세션을 끊지 않는다")
        void logoutAllIsGone() {
            String refresh = jwtTokenService.createRefreshToken("public-id-42").value();
            User user = UserFixtures.localUser("user@harucut.com", "encoded", UserStatus.ACTIVE, UserRole.ROLE_USER);

            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI + "/all")
                    .cookie(cookie(CookieManager.ACCESS_TOKEN, accessToken(user)), cookie(CookieManager.REFRESH_TOKEN, refresh))
                    .exchange();

            assertThat(result.getResponse().getStatus()).isBetween(400, 499);
            then(refreshTokenService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("Redis 삭제가 실패해도 200과 만료 쿠키를 준다")
        void survivesRedisFailure() {
            String refresh = jwtTokenService.createRefreshToken("public-id-42").value();
            willThrow(new RedisConnectionFailureException("down"))
                    .given(refreshTokenService).revokeSession(jwtTokenService.parse(refresh));

            MvcTestResult result = mockMvc.delete().uri(LOGOUT_URI)
                    .cookie(cookie(CookieManager.REFRESH_TOKEN, refresh))
                    .exchange();

            assertThat(result).hasStatusOk();
            assertExpiredCookies(result);
        }
    }

    private void assertExpiredCookies(MvcTestResult result) {
        List<String> cookies = result.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        assertThat(cookies).hasSize(2);
        assertThat(cookies).allSatisfy(c -> assertThat(c).contains("Max-Age=0", "HttpOnly", "Path=/"));
        assertThat(cookies.get(0)).startsWith("accessToken=;");
        assertThat(cookies.get(1)).startsWith("refreshToken=;");
    }

    private String accessToken(User user) {
        return AccessCookies.token(jwtTokenService, user);
    }

    private String expiredAccessToken() {
        return AccessCookies.expiredToken(jwtProperties, clock);
    }

    private Cookie cookie(String name, String value) {
        return new Cookie(name, value);
    }
}
