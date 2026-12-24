package com.harucut.auth.cookie;

import com.harucut.auth.dto.AuthTokenCookies;
import com.harucut.auth.jwt.IssuedToken;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class CookieManager {

    public static final String ACCESS_TOKEN = "accessToken";
    public static final String REFRESH_TOKEN = "refreshToken";

    private final CookieProperties properties;

    /** 발급한 두 토큰을 싣는 쿠키 — 쿠키의 수명은 각 토큰의 수명과 같다 */
    public AuthTokenCookies tokenCookies(IssuedToken accessToken, IssuedToken refreshToken) {
        return new AuthTokenCookies(
                createTokenCookie(ACCESS_TOKEN, accessToken),
                createTokenCookie(REFRESH_TOKEN, refreshToken));
    }

    /** 두 쿠키를 지운다(로그아웃·탈퇴) — 수명만 0 이고 나머지 속성은 토큰 쿠키와 같아야 브라우저가 같은 쿠키로 본다 */
    public AuthTokenCookies expiredTokenCookies() {
        return new AuthTokenCookies(createExpiredCookie(ACCESS_TOKEN), createExpiredCookie(REFRESH_TOKEN));
    }

    private ResponseCookie createExpiredCookie(String name) {
        return base(name, "")
                .maxAge(0)
                .build();
    }

    private ResponseCookie createTokenCookie(String name, IssuedToken token) {
        return base(name, token.value())
                .maxAge(token.ttl())
                .build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String name, String value) {
        return ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(properties.secure())
                .path("/")
                .sameSite(properties.sameSite())
                .domain(properties.domain());
    }
}
