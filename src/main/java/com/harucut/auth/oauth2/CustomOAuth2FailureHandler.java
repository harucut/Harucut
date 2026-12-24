package com.harucut.auth.oauth2;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.harucut.auth.oauth2.app.AppLoginRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Slf4j
@Component
@RequiredArgsConstructor
public class CustomOAuth2FailureHandler implements AuthenticationFailureHandler {

    private final OAuth2CallbackUrls callbackUrls;

    @Override
    public void onAuthenticationFailure(HttpServletRequest request,
                                        HttpServletResponse response,
                                        AuthenticationException exception) throws IOException {
        log.warn("[oauth2] 인증 실패", exception);
        // 앱에서 시작한 로그인이면 앱으로 돌려보낸다 — 사용자가 취소한 경우도 여기로 온다
        response.sendRedirect(AppLoginRequest.of(request).isPresent() ? callbackUrls.appFailed() : callbackUrls.webFailed());
    }
}
