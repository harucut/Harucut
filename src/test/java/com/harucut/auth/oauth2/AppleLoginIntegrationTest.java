package com.harucut.auth.oauth2;

import com.harucut.auth.service.RefreshTokenService;
import com.harucut.support.CommitsRows;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

@CommitsRows
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "server.request.header.forwarded.strategy=web-server"
})
@ActiveProfiles("test")
class AppleLoginIntegrationTest {
    private static HttpServer provider;
    private static String issuer;
    private static RSAKey signingKey;
    private static final AtomicReference<String> idToken = new AtomicReference<>();
    private static final AtomicReference<String> tokenRequest = new AtomicReference<>();

    @Value("${local.server.port}") private int port;
    @Autowired private UserRepository users;
    @MockitoBean private RefreshTokenService refreshTokens;

    @DynamicPropertySource
    static void discovery(DynamicPropertyRegistry properties) throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
        provider.createContext("/.well-known/openid-configuration", exchange -> json(exchange, """
                {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize","token_endpoint":"%1$s/token",
                 "jwks_uri":"%1$s/keys","response_types_supported":["code"],"subject_types_supported":["pairwise"],
                 "id_token_signing_alg_values_supported":["RS256"],"token_endpoint_auth_methods_supported":["client_secret_post"]}
                """.formatted(issuer)));
        provider.createContext("/keys", exchange -> json(exchange, "{\"keys\":[" + signingKey.toPublicJWK() + "]}"));
        provider.createContext("/token", exchange -> {
            tokenRequest.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            json(exchange, """
                    {"access_token":"test-access","token_type":"Bearer","expires_in":3600,"id_token":"%s"}
                    """.formatted(idToken.get()));
        });
        provider.start();
        properties.add("spring.security.oauth2.client.provider.apple.issuer-uri", () -> issuer);
        properties.add("spring.security.oauth2.client.provider.kakao.issuer-uri", () -> issuer);
    }

    @AfterAll
    static void stopProvider() {
        if (provider != null) provider.stop(0);
    }

    @Test
    void firstLoginUsesAppleNameAndReturningUserKeepsEditedNickname() throws Exception {
        String appleUser = """
                {"name":{"firstName":"민수","lastName":"김"}}
                """;
        signIn(appleUser);
        var account = users.findByProviderAndProviderId(Provider.APPLE, "apple-sub").orElseThrow();
        assertThat(account.getUsername()).isEqualTo("김민수");
        account.changeUsername("새닉네임");
        users.saveAndFlush(account);

        signIn(null);
        var returning = users.findByProviderAndProviderId(Provider.APPLE, "apple-sub").orElseThrow();
        assertThat(returning.getPublicId()).isEqualTo(account.getPublicId());
        assertThat(returning.getUsername()).isEqualTo("새닉네임");
    }

    private void signIn(String appleUser) throws Exception {
        HttpClient browser = HttpClient.newHttpClient();
        String backend = "http://127.0.0.1:" + port;
        var start = browser.send(HttpRequest.newBuilder(URI.create(backend + "/oauth2/authorization/apple"))
                .header("X-Forwarded-Proto", "https").build(), HttpResponse.BodyHandlers.discarding());
        assertThat(start.statusCode()).isEqualTo(302);
        String sessionCookie = start.headers().allValues("Set-Cookie").stream()
                .filter(cookie -> cookie.startsWith("JSESSIONID=")).findFirst().orElseThrow();
        assertThat(sessionCookie).contains("SameSite=None", "Secure", "HttpOnly");
        var authorize = UriComponentsBuilder.fromUriString(start.headers().firstValue("Location").orElseThrow())
                .build(true);
        assertThat(authorize.getPath()).isEqualTo("/authorize");
        var parameters = authorize.getQueryParams();
        assertThat(parameters.getFirst("response_mode")).isEqualTo("form_post");
        assertThat(URLDecoder.decode(parameters.getFirst("scope"), UTF_8).split(" "))
                .containsExactlyInAnyOrder("openid", "email", "name");
        assertThat(URLDecoder.decode(parameters.getFirst("redirect_uri"), UTF_8))
                .startsWith("https://").endsWith("/login/oauth2/code/apple");
        String nonce = parameters.getFirst("nonce");
        String state = parameters.getFirst("state");
        assertThat(nonce).isNotBlank();
        assertThat(state).isNotBlank();

        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(issuer).audience("test-services-id")
                .subject("apple-sub").issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", nonce).claim("email", "relay@privaterelay.appleid.com").build();
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(), claims);
        token.sign(new RSASSASigner(signingKey));
        idToken.set(token.serialize());

        String formBody = "code=test-code&state=" + state;
        if (appleUser != null) {
            formBody += "&user=" + URLEncoder.encode(appleUser, UTF_8);
        }
        var callback = HttpRequest.newBuilder(URI.create(backend + "/login/oauth2/code/apple"))
                .header("X-Forwarded-Proto", "https").header("Origin", "https://appleid.apple.com")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Cookie", sessionCookie.split(";", 2)[0])
                .POST(HttpRequest.BodyPublishers.ofString(formBody)).build();
        var result = browser.send(callback, HttpResponse.BodyHandlers.discarding());
        assertThat(tokenRequest.get()).contains("code=test-code", "client_id=test-services-id", "client_secret=test-client-secret");
        assertThat(result.statusCode()).isEqualTo(302);
        assertThat(result.headers().firstValue("Location")).hasValue("http://localhost:5173/oauth2/callback");
        assertThat(result.headers().allValues("Set-Cookie"))
                .anyMatch(cookie -> cookie.startsWith("accessToken=")).anyMatch(cookie -> cookie.startsWith("refreshToken="));
    }

    private static void json(HttpExchange exchange, String json) throws IOException {
        try (exchange) {
            byte[] body = json.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
