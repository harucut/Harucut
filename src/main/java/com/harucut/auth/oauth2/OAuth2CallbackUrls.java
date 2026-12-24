package com.harucut.auth.oauth2;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 소셜 로그인이 끝난 뒤 돌려보낼 주소 — 웹은 프론트의 콜백 화면, 앱은 앱 스킴.
 * 목적지는 설정에서만 온다(요청 파라미터에서 읽으면 오픈 리다이렉트가 된다). 실패 이유는 싣지 않고 종류만 싣는다.
 */
@Component
public class OAuth2CallbackUrls {

    private static final String WEB_CALLBACK_PATH = "/oauth2/callback";
    private static final String FAILED = "?error=oauth2";

    private final String webCallbackUrl;
    private final String appCallbackUrl;

    public OAuth2CallbackUrls(@Value("${frontend.url}") String frontendUrl,
                              @Value("${app.oauth2.callback-url}") String appCallbackUrl) {
        this.webCallbackUrl = frontendUrl + WEB_CALLBACK_PATH;
        this.appCallbackUrl = appCallbackUrl;
    }

    public String web() {
        return webCallbackUrl;
    }

    public String webFailed() {
        return webCallbackUrl + FAILED;
    }

    /** 앱이 세션 쿠키로 바꿀 일회용 코드를 싣는다 */
    public String appCode(String code) {
        return appCallbackUrl + "?code=" + code;
    }

    /** PKCE 값이 없거나 모양이 틀렸다 */
    public String appInvalidRequest() {
        return appCallbackUrl + "?error=invalid_request";
    }

    public String appFailed() {
        return appCallbackUrl + FAILED;
    }
}
