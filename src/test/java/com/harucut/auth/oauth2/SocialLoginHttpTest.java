package com.harucut.auth.oauth2;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("SocialLoginHttp — 소셜 제공자 호출")
class SocialLoginHttpTest {

    private static final Duration GIVE_UP = SocialLoginHttp.READ_TIMEOUT.plusSeconds(5);

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("답하지 않는 제공자를 제한 시간 안에 포기한다 — 토큰 교환과 사용자 정보 둘 다")
    void givesUpOnSilentProvider() throws IOException {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ClientRegistration registration = registration(silent.getLocalPort());

            assertTimeoutPreemptively(GIVE_UP, () -> assertThatThrownBy(() ->
                    SocialLoginHttp.tokenClient().getTokenResponse(grant(registration))).isInstanceOf(OAuth2AuthorizationException.class));
            assertTimeoutPreemptively(GIVE_UP, () -> assertThatThrownBy(() ->
                    SocialLoginHttp.userService().loadUser(userRequest(registration))).isInstanceOf(OAuth2AuthenticationException.class));
        }
    }

    @Test
    @DisplayName("기본 구성과 같다 — 폼으로 토큰을 받아 읽고, 제공자의 OAuth 오류 응답은 그 오류 코드로 올린다")
    void sameBehaviourAsDefault() throws IOException {
        AtomicReference<String> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/token", exchange -> {
            form.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean refused = form.get().contains("code=bad");
            byte[] body = (refused ? "{\"error\":\"invalid_grant\"}"
                    : "{\"access_token\":\"at\",\"token_type\":\"bearer\",\"expires_in\":60,\"id_token\":\"it\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(refused ? 400 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        ClientRegistration registration = registration(server.getAddress().getPort());

        OAuth2AccessTokenResponse response = SocialLoginHttp.tokenClient().getTokenResponse(grant(registration));

        assertThat(response.getAccessToken().getTokenValue()).isEqualTo("at");
        assertThat(response.getAdditionalParameters()).containsEntry("id_token", "it");
        assertThat(form.get()).contains("grant_type=authorization_code").contains("code=good");
        assertThatThrownBy(() -> SocialLoginHttp.tokenClient().getTokenResponse(grant(registration, "bad")))
                .isInstanceOfSatisfying(OAuth2AuthorizationException.class,
                        e -> assertThat(e.getError().getErrorCode()).isEqualTo("invalid_grant"));
    }

    private static ClientRegistration registration(int port) {
        String base = "http://127.0.0.1:" + port;
        return ClientRegistration.withRegistrationId("kakao").clientId("id").clientSecret("secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri("https://app.test/callback")
                .authorizationUri(base + "/authorize").tokenUri(base + "/token")
                .userInfoUri(base + "/me").userNameAttributeName("id").build();
    }

    private static OAuth2AuthorizationCodeGrantRequest grant(ClientRegistration registration) {
        return grant(registration, "good");
    }

    private static OAuth2AuthorizationCodeGrantRequest grant(ClientRegistration registration, String code) {
        OAuth2AuthorizationRequest request = OAuth2AuthorizationRequest.authorizationCode().clientId("id").state("s")
                .authorizationUri(registration.getProviderDetails().getAuthorizationUri()).redirectUri(registration.getRedirectUri()).build();
        OAuth2AuthorizationResponse response = OAuth2AuthorizationResponse.success(code).state("s").redirectUri(registration.getRedirectUri()).build();
        return new OAuth2AuthorizationCodeGrantRequest(registration, new OAuth2AuthorizationExchange(request, response));
    }

    private static OAuth2UserRequest userRequest(ClientRegistration registration) {
        return new OAuth2UserRequest(registration, new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at",
                Instant.now(), Instant.now().plusSeconds(60)));
    }
}
