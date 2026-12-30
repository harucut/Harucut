package com.harucut.auth.oauth2;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KakaoEmailVerifierTest {

    @Test
    @DisplayName("인증·유효하고 같은 이메일이면 확인된 것이다(대소문자 무시)")
    void verifiedSameEmail() {
        assertThat(KakaoEmailVerifier.verified(body(true, true, "User@Kakao.com"), "user@kakao.com")).isTrue();
    }

    @Test
    @DisplayName("인증되지 않은 이메일은 확인되지 않은 것이다")
    void notVerified() {
        assertThat(KakaoEmailVerifier.verified(body(false, true, "user@kakao.com"), "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("다른 카카오계정에 쓰여 만료된 이메일(is_email_valid=false)은 확인되지 않은 것이다")
    void notValid() {
        assertThat(KakaoEmailVerifier.verified(body(true, false, "user@kakao.com"), "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("카카오가 준 이메일이 로그인 이메일과 다르면 확인되지 않은 것이다")
    void differentEmail() {
        assertThat(KakaoEmailVerifier.verified(body(true, true, "other@kakao.com"), "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("kakao_account 가 없거나 값이 빠지면 확인되지 않은 것이다")
    void missing() {
        assertThat(KakaoEmailVerifier.verified(Map.of(), "user@kakao.com")).isFalse();
        assertThat(KakaoEmailVerifier.verified(null, "user@kakao.com")).isFalse();
        assertThat(KakaoEmailVerifier.verified(Map.of("kakao_account", Map.of("email", "user@kakao.com")), "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("인증·유효 표시가 있어도 이메일 값이 없거나 문자열이 아니면 확인되지 않은 것이다")
    void emailMissingOrNotText() {
        assertThat(KakaoEmailVerifier.verified(body(true, true, null), "user@kakao.com")).isFalse();
        assertThat(KakaoEmailVerifier.verified(
                Map.of("kakao_account", Map.of("is_email_verified", true, "is_email_valid", true, "email", 42)),
                "user@kakao.com")).isFalse();
        assertThat(KakaoEmailVerifier.verified(Map.of("kakao_account", "not-an-object"), "user@kakao.com")).isFalse();
    }

    @Test
    @DisplayName("인증·유효 표시는 JSON true 여야 한다 — 문자열 \"true\" 는 확인된 것이 아니다")
    void flagsMustBeBooleanTrue() {
        assertThat(KakaoEmailVerifier.verified(
                Map.of("kakao_account", Map.of("is_email_verified", "true", "is_email_valid", true, "email", "user@kakao.com")),
                "user@kakao.com")).isFalse();
        assertThat(KakaoEmailVerifier.verified(
                Map.of("kakao_account", Map.of("is_email_verified", true, "is_email_valid", "true", "email", "user@kakao.com")),
                "user@kakao.com")).isFalse();
    }

    private static Map<String, Object> body(boolean verified, boolean valid, String email) {
        Map<String, Object> account = new HashMap<>();
        account.put("is_email_verified", verified);
        account.put("is_email_valid", valid);
        account.put("email", email);
        return Map.of("kakao_account", account);
    }
}
