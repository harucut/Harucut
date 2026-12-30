package com.harucut.auth.oauth2;

import com.harucut.auth.oauth2.app.AppLoginRequest;
import com.harucut.auth.oauth2.app.AppLoginService;
import com.harucut.auth.security.AuthenticatedUser;
import com.harucut.auth.service.AuthTokenIssuer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Optional;

@Component
@RequiredArgsConstructor
public class CustomOAuth2SuccessHandler implements AuthenticationSuccessHandler {

    private final AuthTokenIssuer authTokenIssuer;
    private final AppLoginService appLoginService;
    private final OAuth2CallbackUrls callbackUrls;

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request,
                                        HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        AuthenticatedUser user = ((CustomOAuth2User) authentication.getPrincipal()).authenticatedUser();

        // 앱(시스템 브라우저)에서 시작한 로그인 — 이 브라우저의 쿠키는 WebView 로 넘어가지 않는다. 쿠키 대신 일회용 코드를 앱 스킴으로
        Optional<AppLoginRequest> app = AppLoginRequest.of(request);
        if (app.isPresent()) {
            String challenge = app.get().codeChallenge();
            response.sendRedirect(challenge == null
                    ? callbackUrls.appInvalidRequest()   // PKCE 값이 없거나 모양이 틀렸다 — 교환할 수 없는 코드는 주지 않는다
                    : callbackUrls.appCode(appLoginService.issue(user.publicId(), challenge)));
            return;
        }

        authTokenIssuer.issue(user.publicId(), user.role(), user.status()).applyTo(response);

        response.sendRedirect(callbackUrls.web());
    }
}
