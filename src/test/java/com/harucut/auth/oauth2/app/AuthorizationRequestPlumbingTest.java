package com.harucut.auth.oauth2.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;

import static com.harucut.auth.oauth2.app.AppLoginFixtures.CHALLENGE;
import static org.assertj.core.api.Assertions.assertThat;

/** 인가 요청 해석기(앱 표시·애플 form_post)와 인가 요청 저장소(콜백에서 꺼낸 요청을 남김) — 스프링이 부르는 메서드 전부 */
class AuthorizationRequestPlumbingTest {

    private static final ClientRegistration APPLE = ClientRegistration.withRegistrationId("apple")
            .clientId("client").clientSecret("secret")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/apple")
            .authorizationUri("https://appleid.apple.com/auth/authorize")
            .tokenUri("https://appleid.apple.com/auth/token")
            .scope("openid")
            .build();

    private final AppAwareAuthorizationRequestResolver resolver = new AppAwareAuthorizationRequestResolver(
            new InMemoryClientRegistrationRepository(
                    CommonOAuth2Provider.GOOGLE.getBuilder("google").clientId("client").clientSecret("secret").build(), APPLE));
    private final RememberingAuthorizationRequestRepository repository = new RememberingAuthorizationRequestRepository();

    @Test
    @DisplayName("웹에서 시작한 요청에는 앱 표시도 PKCE 값도 싣지 않는다 — client 가 app 이 아니면 code_challenge 가 있어도 무시한다")
    void webStartCarriesNoAppMark() {
        MockHttpServletRequest start = start("google");
        start.setParameter(AppLoginRequest.CLIENT_PARAM, "web");
        start.setParameter(AppLoginRequest.CHALLENGE_PARAM, CHALLENGE);

        OAuth2AuthorizationRequest resolved = resolver.resolve(start);

        assertThat(resolved.getAttributes()).doesNotContainKeys(AppLoginRequest.CLIENT_ATTRIBUTE, AppLoginRequest.CHALLENGE_ATTRIBUTE);
        assertThat(resolved.getAdditionalParameters()).doesNotContainKey("response_mode");
    }

    @Test
    @DisplayName("앱에서 시작했는데 PKCE 값의 모양이 틀리면 앱 표시만 싣고 PKCE 값은 싣지 않는다")
    void appStartWithBadChallenge() {
        MockHttpServletRequest start = start("google");
        start.setParameter(AppLoginRequest.CLIENT_PARAM, AppLoginRequest.APP);
        start.setParameter(AppLoginRequest.CHALLENGE_PARAM, "too-short");

        OAuth2AuthorizationRequest resolved = resolver.resolve(start);

        assertThat(resolved.getAttributes()).containsEntry(AppLoginRequest.CLIENT_ATTRIBUTE, AppLoginRequest.APP)
                .doesNotContainKey(AppLoginRequest.CHALLENGE_ATTRIBUTE);
    }

    @Test
    @DisplayName("애플은 인가 요청에 response_mode=form_post 를 싣는다 — 앱 표시와 함께여도")
    void appleUsesFormPost() {
        MockHttpServletRequest start = start("apple");
        start.setParameter(AppLoginRequest.CLIENT_PARAM, AppLoginRequest.APP);
        start.setParameter(AppLoginRequest.CHALLENGE_PARAM, CHALLENGE);

        OAuth2AuthorizationRequest resolved = resolver.resolve(start);

        assertThat(resolved.getAdditionalParameters()).containsEntry("response_mode", "form_post");
        assertThat(resolved.getAuthorizationRequestUri()).contains("response_mode=form_post");
        assertThat(resolved.getAttributes()).containsEntry(AppLoginRequest.CLIENT_ATTRIBUTE, AppLoginRequest.APP)
                .containsEntry(AppLoginRequest.CHALLENGE_ATTRIBUTE, CHALLENGE);
    }

    @Test
    @DisplayName("인가 시작 경로가 아니면 해석하지 않는다(null) — 앱 표시가 있어도")
    void otherPathIsNotResolved() {
        MockHttpServletRequest other = new MockHttpServletRequest("GET", "/api/auth/status");
        other.setServletPath("/api/auth/status");
        other.setParameter(AppLoginRequest.CLIENT_PARAM, AppLoginRequest.APP);

        assertThat(resolver.resolve(other)).isNull();
    }

    // 보호 자원에서 ClientAuthorizationRequiredException 이 났을 때 스프링이 부르는 쪽 — 같은 표시 규칙을 탄다
    @Test
    @DisplayName("등록 id 를 직접 받는 해석도 같은 규칙으로 앱 표시와 PKCE 값을 싣는다")
    void resolveByRegistrationId() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/anything");
        request.setServletPath("/anything");
        request.setParameter(AppLoginRequest.CLIENT_PARAM, AppLoginRequest.APP);
        request.setParameter(AppLoginRequest.CHALLENGE_PARAM, CHALLENGE);

        OAuth2AuthorizationRequest resolved = resolver.resolve(request, "google");

        assertThat(resolved.getAttributes())
                .containsEntry(OAuth2ParameterNames.REGISTRATION_ID, "google")
                .containsEntry(AppLoginRequest.CLIENT_ATTRIBUTE, AppLoginRequest.APP)
                .containsEntry(AppLoginRequest.CHALLENGE_ATTRIBUTE, CHALLENGE);
    }

    @Test
    @DisplayName("저장한 인가 요청은 같은 세션·state 로 읽을 수 있고, 읽기만으로는 요청 속성에 남기지 않는다")
    void loadDoesNotRemember() {
        MockHttpSession session = new MockHttpSession();
        OAuth2AuthorizationRequest saved = save(session);
        MockHttpServletRequest callback = callback(session, saved.getState());

        assertThat(repository.loadAuthorizationRequest(callback).getState()).isEqualTo(saved.getState());
        assertThat(callback.getAttribute(AppLoginRequest.REMOVED_REQUEST_ATTRIBUTE)).isNull();
    }

    @Test
    @DisplayName("콜백에서 꺼내면 세션에서 지우고 요청 속성에 남긴다 — 한 번 꺼낸 뒤에는 없다")
    void removeRemembersOnce() {
        MockHttpSession session = new MockHttpSession();
        OAuth2AuthorizationRequest saved = save(session);
        MockHttpServletRequest callback = callback(session, saved.getState());

        OAuth2AuthorizationRequest removed = repository.removeAuthorizationRequest(callback, new MockHttpServletResponse());

        assertThat(removed.getState()).isEqualTo(saved.getState());
        assertThat(callback.getAttribute(AppLoginRequest.REMOVED_REQUEST_ATTRIBUTE)).isSameAs(removed);
        assertThat(repository.loadAuthorizationRequest(callback(session, saved.getState()))).isNull();
    }

    @Test
    @DisplayName("세션에 인가 요청이 없는 콜백(state 불일치·세션 만료)이면 null 이고 요청 속성도 남기지 않는다")
    void removeWithoutSavedRequest() {
        MockHttpServletRequest callback = callback(new MockHttpSession(), "unknown-state");

        assertThat(repository.removeAuthorizationRequest(callback, new MockHttpServletResponse())).isNull();
        assertThat(callback.getAttribute(AppLoginRequest.REMOVED_REQUEST_ATTRIBUTE)).isNull();
        assertThat(AppLoginRequest.of(callback)).isEmpty();
    }

    private OAuth2AuthorizationRequest save(MockHttpSession session) {
        MockHttpServletRequest start = start("google");
        start.setSession(session);
        OAuth2AuthorizationRequest authorization = resolver.resolve(start);
        repository.saveAuthorizationRequest(authorization, start, new MockHttpServletResponse());
        return authorization;
    }

    private static MockHttpServletRequest start(String registrationId) {
        MockHttpServletRequest start = new MockHttpServletRequest("GET", "/oauth2/authorization/" + registrationId);
        start.setServletPath("/oauth2/authorization/" + registrationId);
        return start;
    }

    private static MockHttpServletRequest callback(MockHttpSession session, String state) {
        MockHttpServletRequest callback = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        callback.setSession(session);
        callback.setParameter(OAuth2ParameterNames.STATE, state);
        return callback;
    }
}
