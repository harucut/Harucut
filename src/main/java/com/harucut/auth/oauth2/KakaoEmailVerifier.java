package com.harucut.auth.oauth2;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * 카카오가 이 이메일을 인증했다고 확인해 주는가.
 *
 * 카카오 ID 토큰의 email 은 「유효한 값이 있을 때만」 실릴 뿐 인증 여부(email_verified)를 싣지 않는다.
 * 인증 여부는 사용자 정보 API(/v2/user/me)의 kakao_account.is_email_verified 로만 알 수 있다.
 * 회원 번호가 바뀐 계정을 이메일로 잇기 전에만 부른다 — 평소 로그인에는 호출이 늘지 않는다.
 */
@Slf4j
@Component
public class KakaoEmailVerifier {

    private static final String USER_ME_URI = "https://kapi.kakao.com/v2/user/me";

    private final RestClient restClient;

    /*
     * 이 호출은 로그인 트랜잭션 안에서 일어난다(SocialLoginService.resolve). 카카오가 늦으면 DB 연결을 쥔 채
     * 기다리게 되므로 짧게 끊는다. 끊기면 잇지 않고 기존처럼 가입 경로로 간다.
     */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(3);

    public KakaoEmailVerifier(RestClient.Builder restClientBuilder) {
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.restClient = restClientBuilder.requestFactory(requestFactory).build();
    }

    public boolean isVerified(String accessToken, String email) {
        if (accessToken == null || email == null) {
            return false;
        }
        try {
            Map<String, Object> body = restClient.get()
                    .uri(USER_ME_URI)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            return verified(body, email);
        } catch (RestClientException e) {
            // 확인하지 못하면 잇지 않는다 — 로그인은 기존처럼 가입 경로로 간다
            log.warn("[social-login] 카카오 이메일 인증 여부를 확인하지 못했다", e);
            return false;
        }
    }

    static boolean verified(Map<String, Object> body, String email) {
        if (body == null || !(body.get("kakao_account") instanceof Map<?, ?> account)) {
            return false;
        }
        return Boolean.TRUE.equals(account.get("is_email_verified"))
                && Boolean.TRUE.equals(account.get("is_email_valid"))
                && account.get("email") instanceof String accountEmail
                && accountEmail.equalsIgnoreCase(email);
    }
}
