package com.harucut.support;

import com.harucut.auth.cookie.CookieManager;
import com.harucut.auth.jwt.JwtProperties;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.user.entity.User;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.http.Cookie;

import java.time.Clock;
import java.time.Duration;

// 시험 요청에 싣는 accessToken 쿠키 — 진짜 JwtTokenService 로 서명한다
public final class AccessCookies {

    private AccessCookies() {
    }

    public static Cookie of(JwtTokenService jwtTokenService, String publicId, UserRole role, UserStatus status) {
        return new Cookie(CookieManager.ACCESS_TOKEN, jwtTokenService.createAccessToken(publicId, role, status).value());
    }

    /** 이 사용자의 지금 역할·상태로 서명한 access 토큰 원문 */
    public static String token(JwtTokenService jwtTokenService, User user) {
        return jwtTokenService.createAccessToken(user.getPublicId(), user.getUserRole(), user.getUserStatus()).value();
    }

    /** Authorization 헤더 값 — {@code Bearer <token>} */
    public static String bearer(JwtTokenService jwtTokenService, User user) {
        return "Bearer " + token(jwtTokenService, user);
    }

    /** 서명은 맞지만 이미 만료된 access 토큰 — 만료 시간보다 1분 더 과거의 시계로 발급한다 */
    public static String expiredToken(JwtProperties jwtProperties, Clock clock) {
        Clock past = Clock.offset(clock, jwtProperties.accessExpiration().plus(Duration.ofMinutes(1)).negated());
        return new JwtTokenService(jwtProperties, past)
                .createAccessToken("expired-user", UserRole.ROLE_USER, UserStatus.ACTIVE).value();
    }
}
