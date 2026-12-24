package com.harucut.auth.cookie;

import com.harucut.auth.dto.AuthTokenCookies;
import com.harucut.auth.jwt.IssuedToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class CookieManagerTest {

    private static final IssuedToken ACCESS = new IssuedToken("token-value", Duration.ofMinutes(30));
    private static final IssuedToken REFRESH = new IssuedToken("refresh-value", Duration.ofDays(14));

    @Test
    @DisplayName("토큰 쿠키는 HttpOnly이고 만료가 토큰 ttl과 같다")
    void createsHttpOnlyCookie() {
        AuthTokenCookies cookies = new CookieManager(new CookieProperties("harucut.com", true, "Lax"))
                .tokenCookies(ACCESS, REFRESH);

        ResponseCookie cookie = cookies.accessTokenCookie();
        assertThat(cookie.getName()).isEqualTo("accessToken");
        assertThat(cookie.getValue()).isEqualTo("token-value");
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.isSecure()).isTrue();
        assertThat(cookie.getPath()).isEqualTo("/");
        assertThat(cookie.getMaxAge()).isEqualTo(Duration.ofMinutes(30));
        assertThat(cookie.getSameSite()).isEqualTo("Lax");
        assertThat(cookie.getDomain()).isEqualTo("harucut.com");

        assertThat(cookies.refreshTokenCookie().getName()).isEqualTo("refreshToken");
        assertThat(cookies.refreshTokenCookie().getValue()).isEqualTo("refresh-value");
        assertThat(cookies.refreshTokenCookie().getMaxAge()).isEqualTo(Duration.ofDays(14));
    }

    @Test
    @DisplayName("secure=false 설정이면 Secure가 빠진다")
    void respectsSecureProperty() {
        ResponseCookie cookie = new CookieManager(new CookieProperties("localhost", false, "Lax"))
                .tokenCookies(ACCESS, REFRESH).accessTokenCookie();

        assertThat(cookie.isSecure()).isFalse();
    }

    @Test
    @DisplayName("만료 쿠키는 maxAge만 0이고 나머지 속성은 토큰 쿠키와 같다")
    void expiredCookieMatchesTokenCookieAttributes() {
        CookieManager manager = new CookieManager(new CookieProperties("harucut.com", true, "Lax"));

        AuthTokenCookies tokens = manager.tokenCookies(ACCESS, REFRESH);
        AuthTokenCookies expiredPair = manager.expiredTokenCookies();

        assertExpiredTwin(expiredPair.accessTokenCookie(), tokens.accessTokenCookie());
        assertExpiredTwin(expiredPair.refreshTokenCookie(), tokens.refreshTokenCookie());
    }

    private static void assertExpiredTwin(ResponseCookie expired, ResponseCookie token) {
        assertThat(expired.getMaxAge()).isEqualTo(Duration.ZERO);
        assertThat(expired.getValue()).isEmpty();

        assertThat(expired.getName()).isEqualTo(token.getName());
        assertThat(expired.getDomain()).isEqualTo(token.getDomain());
        assertThat(expired.getPath()).isEqualTo(token.getPath());
        assertThat(expired.getSameSite()).isEqualTo(token.getSameSite());
        assertThat(expired.isSecure()).isEqualTo(token.isSecure());
        assertThat(expired.isHttpOnly()).isEqualTo(token.isHttpOnly());
    }
}
