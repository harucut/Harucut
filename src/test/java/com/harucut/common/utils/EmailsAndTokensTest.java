package com.harucut.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Emails · OpaqueTokens")
class EmailsAndTokensTest {

    @Test
    @DisplayName("이메일 정규화 — 앞뒤 공백을 떼고 소문자로, null 은 null(검증 애너테이션이 거절하게 그대로 둔다)")
    void normalize() {
        assertThat(Emails.normalize("  User@Harucut.COM ")).isEqualTo("user@harucut.com");
        assertThat(Emails.normalize("")).isEmpty();
        assertThat(Emails.normalize(null)).isNull();
    }

    @Test
    @DisplayName("토큰은 32바이트의 base64url(패딩 없음, 43자)이고 매번 다르다")
    void generate() {
        String token = OpaqueTokens.generate();

        assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
        assertThat(OpaqueTokens.generate()).isNotEqualTo(token);
    }

    @Test
    @DisplayName("해시는 SHA-256 의 소문자 16진수 64자 — DB 의 char(64) 열과 맞는다")
    void hash() {
        assertThat(OpaqueTokens.hash("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(OpaqueTokens.hash(OpaqueTokens.generate())).hasSize(64);
    }
}
