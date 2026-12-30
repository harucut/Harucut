package com.harucut.auth.service;

import com.harucut.auth.cookie.CookieManager;
import com.harucut.auth.dto.AuthTokenCookies;
import com.harucut.auth.jwt.IssuedToken;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 로그인 성공 뒤의 토큰 발급 — 이메일 로그인·소셜 로그인·앱 코드 교환이 같은 토큰과 쿠키를 내리게 한다 */
@Component
@RequiredArgsConstructor
public class AuthTokenIssuer {

    private final JwtTokenService jwtTokenService;
    private final RefreshTokenService refreshTokenService;
    private final CookieManager cookieManager;

    /** 이 역할·상태의 access 토큰과 새 기기 세션의 refresh 토큰을 만들고, 세션을 저장한 뒤 쿠키 쌍으로 돌려준다 */
    public AuthTokenCookies issue(String publicId, UserRole role, UserStatus status) {
        IssuedToken accessToken = jwtTokenService.createAccessToken(publicId, role, status);
        IssuedToken refreshToken = jwtTokenService.createRefreshToken(publicId);
        refreshTokenService.save(publicId, refreshToken);

        return cookieManager.tokenCookies(accessToken, refreshToken);
    }
}
