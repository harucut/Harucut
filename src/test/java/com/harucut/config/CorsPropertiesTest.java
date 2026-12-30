package com.harucut.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CorsProperties")
class CorsPropertiesTest {

    @Test
    @DisplayName("출처는 공백을 떼고, 뒤 슬래시 하나를 떼고, 소문자로 — 빈 항목은 버린다")
    void normalizes() {
        CorsProperties properties = new CorsProperties(List.of(" https://Harucut.com/ ", "", "   ", "http://localhost:3000"));

        assertThat(properties.allowedOrigins()).containsExactly("https://harucut.com", "http://localhost:3000");
    }

    @Test
    @DisplayName("설정이 없으면(null) 빈 목록 — 어떤 출처도 허용하지 않는다")
    void nullMeansEmpty() {
        assertThat(new CorsProperties(null).allowedOrigins()).isEmpty();
    }

    @Test
    @DisplayName("normalize 는 뒤 슬래시가 없으면 그대로 두고, 있으면 하나만 뗀다")
    void normalize() {
        assertThat(CorsProperties.normalize("https://A.example")).isEqualTo("https://a.example");
        assertThat(CorsProperties.normalize("https://a.example//")).isEqualTo("https://a.example/");
    }
}
