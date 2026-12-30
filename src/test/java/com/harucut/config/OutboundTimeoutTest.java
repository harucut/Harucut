package com.harucut.config;

import com.harucut.auth.oauth2.unlink.KakaoOAuth2UnlinkService;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.JdkClientHttpRequestFactoryBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/*
 * 받기만 하고 답하지 않는 상대를 제한 시간 안에 포기하는가 — application.yaml 의 제한이 실제로 걸리는지 본다.
 * 제한이 없으면 Redis 는 60초, HTTP 는 끝없이 기다린다.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("바깥 호출의 제한 시간 — 답하지 않는 상대")
class OutboundTimeoutTest {

    private static ServerSocket silent;

    @DynamicPropertySource
    static void silentServer(DynamicPropertyRegistry registry) throws IOException {
        silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", silent::getLocalPort);
        registry.add("kakao.auth.unlink-url", () -> "http://127.0.0.1:" + silent.getLocalPort() + "/unlink");
    }

    @AfterAll
    static void close() throws IOException {
        silent.close();
    }

    @Autowired private RateLimiter rateLimiter;
    @Autowired private KakaoOAuth2UnlinkService unlinkService;
    @Autowired private ClientRegistrationRepository clientRegistrations;
    @Autowired private ClientHttpRequestFactoryBuilder<?> httpClients;

    @Test
    @DisplayName("시험 컨텍스트는 카카오·애플 OIDC 설정을 인터넷에서 읽지 않는다 — 그쪽이 느려도 CI 가 깨지지 않는다(LocalOidcDiscovery)")
    void oidcDiscoveryIsLocal() {
        assertThat(List.of("kakao", "apple")).allSatisfy(provider -> assertThat(clientRegistrations.findByRegistrationId(provider)
                .getProviderDetails().getIssuerUri()).startsWith("http://127.0.0.1:").endsWith("/" + provider));
    }

    @Test
    @DisplayName("바깥 HTTP 호출은 JDK 클라이언트로 나간다 — 딸려 온 라이브러리(AWS SDK 의 Apache)가 바꿔 놓지 않는다")
    void httpClientIsJdk() {
        assertThat(httpClients).isInstanceOf(JdkClientHttpRequestFactoryBuilder.class);
    }

    @Test
    @DisplayName("Redis 가 멈추면 빈도 제한은 몇 초 안에 허용으로 넘어간다")
    void redisHang() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertThat(rateLimiter.tryAcquire("timeout", "x", 1, Duration.ofMinutes(1))).isTrue());
    }

    @Test
    @DisplayName("카카오 연결 해제가 멈추면 몇 초 안에 실패로 끝난다 — 탈퇴 배치가 그 회원에서 멈추지 않는다")
    void kakaoHang() {
        User user = User.socialUser(Provider.KAKAO, "k-1", "k@timeout.test", "사람");

        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertThatThrownBy(() -> unlinkService.unlink(user)).isInstanceOf(RuntimeException.class));
    }
}
