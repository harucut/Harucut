package com.harucut.auth.dto;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;

/** 응답에 함께 실리는 인증 쿠키 한 쌍 — 발급한 토큰이거나, 둘 다 지우는 만료 쿠키다. Set-Cookie 는 access, refresh 순으로 싣는다 */
public record AuthTokenCookies(
        ResponseCookie accessTokenCookie,
        ResponseCookie refreshTokenCookie
) {

    public ResponseEntity.BodyBuilder applyTo(ResponseEntity.BodyBuilder response) {
        return response
                .header(HttpHeaders.SET_COOKIE, accessTokenCookie.toString())
                .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.toString());
    }

    public void applyTo(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, accessTokenCookie.toString());
        response.addHeader(HttpHeaders.SET_COOKIE, refreshTokenCookie.toString());
    }
}
