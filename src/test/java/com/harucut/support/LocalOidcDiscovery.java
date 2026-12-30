package com.harucut.support;

import com.sun.net.httpserver.HttpServer;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 스프링 시큐리티는 컨텍스트가 뜰 때마다 카카오·애플의 OIDC 설정(issuer-uri)을 인터넷에서 읽는다. 그쪽이 느리면 코드와 무관하게 CI 가 깨진다
 * (2026-11-23 #72 SocketTimeoutException). 시험 JVM 안의 서버가 대신 답한다 — META-INF/spring.factories 로 모든 시험 컨텍스트에 걸린다.
 * 제 서버를 쓰는 시험(@DynamicPropertySource)이 이 값보다 앞선다.
 */
public class LocalOidcDiscovery implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static boolean started;

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        start();
    }

    // 시스템 속성은 application.yaml 보다 앞서고 @DynamicPropertySource 보다 뒤다. 서버는 데몬 스레드라 JVM 과 함께 끝난다
    private static synchronized void start() {
        if (started) {
            return;
        }
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            for (String provider : List.of("kakao", "apple")) {
                String issuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + provider;
                byte[] body = """
                        {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize","token_endpoint":"%1$s/token","jwks_uri":"%1$s/keys",
                         "response_types_supported":["code"],"subject_types_supported":["public"],"id_token_signing_alg_values_supported":["RS256"]}
                        """.formatted(issuer).getBytes(StandardCharsets.UTF_8);
                server.createContext("/" + provider + "/.well-known/openid-configuration", exchange -> {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                System.setProperty("spring.security.oauth2.client.provider." + provider + ".issuer-uri", issuer);
            }
            Thread thread = new Thread(server::start, "local-oidc-discovery");
            thread.setDaemon(true);
            thread.start();
            started = true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
