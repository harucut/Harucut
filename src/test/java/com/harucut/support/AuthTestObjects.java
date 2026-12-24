package com.harucut.support;

import com.harucut.auth.cookie.CookieManager;
import com.harucut.auth.cookie.CookieProperties;
import com.harucut.auth.jwt.JwtProperties;
import com.harucut.auth.service.JwtTokenService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Duration;

// Spring 없이 도는 인증 단위 시험이 진짜로 쓰는 부품 — 운영과 같은 수명(access 30분·refresh 14일), 로컬 쿠키 설정
public final class AuthTestObjects {

    public static final String JWT_SECRET = "test-secret-key-must-be-at-least-256-bits-for-hs256-algorithm-aa";
    public static final Duration ACCESS_TTL = Duration.ofMinutes(30);
    public static final Duration REFRESH_TTL = Duration.ofDays(14);

    private AuthTestObjects() {
    }

    public static JwtProperties jwtProperties() {
        return new JwtProperties(JWT_SECRET, ACCESS_TTL, REFRESH_TTL);
    }

    public static JwtTokenService jwtTokenService(Clock clock) {
        return new JwtTokenService(jwtProperties(), clock);
    }

    public static CookieManager cookieManager() {
        return new CookieManager(new CookieProperties("localhost", false, "Lax"));
    }

    /** 진짜 BCrypt 지만 가장 낮은 강도 — 시험이 느려지지 않게 */
    public static PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(4);
    }
}
