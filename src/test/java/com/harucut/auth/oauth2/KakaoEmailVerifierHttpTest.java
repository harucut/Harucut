package com.harucut.auth.oauth2;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 카카오 사용자 정보 API 호출 경로. 검증기가 자기 요청 팩토리(타임아웃)를 끼우므로 MockRestServiceServer 는 못 쓴다 —
 * 요청을 가로채 가짜 응답을 주는 인터셉터를 카카오 자리에 둔다. 실제 네트워크는 타지 않는다.
 */
class KakaoEmailVerifierHttpTest {

    private static final String VERIFIED_BODY = """
            {"id":1,"kakao_account":{"is_email_verified":true,"is_email_valid":true,"email":"user@kakao.com"}}""";

    private final List<HttpRequest> requests = new ArrayList<>();

    @Test
    @DisplayName("이 로그인의 액세스 토큰을 Bearer 로 실어 /v2/user/me 를 GET 하고, 인증된 같은 이메일이면 true")
    void asksKakaoWithBearerToken() {
        KakaoEmailVerifier verifier = verifierAnswering(HttpStatus.OK, VERIFIED_BODY);

        assertThat(verifier.isVerified("access-token", "user@kakao.com")).isTrue();

        assertThat(requests).hasSize(1);
        HttpRequest request = requests.get(0);
        assertThat(request.getMethod()).isEqualTo(HttpMethod.GET);
        assertThat(request.getURI()).hasToString("https://kapi.kakao.com/v2/user/me");
        assertThat(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer access-token");
    }

    @Test
    @DisplayName("카카오가 인증되지 않은 이메일이라 답하면 false")
    void unverifiedAnswer() {
        KakaoEmailVerifier verifier = verifierAnswering(HttpStatus.OK, """
                {"kakao_account":{"is_email_verified":false,"is_email_valid":true,"email":"user@kakao.com"}}""");

        assertThat(verifier.isVerified("access-token", "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("카카오가 4xx·5xx 로 답하면 확인하지 못한 것 — 예외를 올리지 않고 false(로그인은 가입 경로로 간다)")
    void errorStatusIsNotVerified() {
        assertThat(verifierAnswering(HttpStatus.UNAUTHORIZED, "{\"msg\":\"this access token does not exist\",\"code\":-401}")
                .isVerified("expired-token", "user@kakao.com")).isFalse();
        assertThat(verifierAnswering(HttpStatus.SERVICE_UNAVAILABLE, "")
                .isVerified("access-token", "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("연결이 끊기거나 시간 초과면 false")
    void ioFailureIsNotVerified() {
        KakaoEmailVerifier verifier = new KakaoEmailVerifier(RestClient.builder().requestInterceptor((request, body, execution) -> {
            requests.add(request);
            throw new IOException("read timed out");
        }));

        assertThat(verifier.isVerified("access-token", "user@kakao.com")).isFalse();
        assertThat(requests).hasSize(1);
    }

    @Test
    @DisplayName("액세스 토큰이나 이메일이 없으면 카카오를 부르지 않고 false")
    void missingInputSkipsCall() {
        KakaoEmailVerifier verifier = verifierAnswering(HttpStatus.OK, VERIFIED_BODY);

        assertThat(verifier.isVerified(null, "user@kakao.com")).isFalse();
        assertThat(verifier.isVerified("access-token", null)).isFalse();

        assertThat(requests).isEmpty();
    }

    private KakaoEmailVerifier verifierAnswering(HttpStatus status, String json) {
        return new KakaoEmailVerifier(RestClient.builder().requestInterceptor((request, body, execution) -> {
            requests.add(request);
            MockClientHttpResponse response = new MockClientHttpResponse(json.getBytes(StandardCharsets.UTF_8), status);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        }));
    }
}
