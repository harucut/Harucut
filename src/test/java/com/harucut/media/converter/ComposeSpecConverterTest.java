package com.harucut.media.converter;

import com.harucut.media.compose.ComposeSpec;
import com.harucut.support.ComposeFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ComposeSpecConverter")
class ComposeSpecConverterTest {

    private final ComposeSpecConverter converter = new ComposeSpecConverter(JsonMapper.builder().build());

    @Test
    @DisplayName("스펙은 JSON 으로 저장되고 같은 값으로 돌아온다")
    void roundTrip() {
        ComposeSpec spec = ComposeFixtures.spec("#FFE4E1");

        String json = converter.convertToDatabaseColumn(spec);

        assertThat(json).contains("\"canvasWidth\":2000").contains("#FFE4E1");
        assertThat(converter.convertToEntityAttribute(json)).isEqualTo(spec);
    }

    @Test
    @DisplayName("null 스펙은 null 컬럼이다")
    void nullAttribute() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    @DisplayName("비어 있는 컬럼은 null 스펙이다 — 깨진 JSON 과 구분한다")
    void emptyColumn(String dbData) {
        assertThat(converter.convertToEntityAttribute(dbData)).isNull();
    }

    @Test
    @DisplayName("깨진 JSON 은 크게 실패한다 — 깨진 스펙으로 그리는 척하지 않는다(짧은 값·200자를 넘는 값 모두)")
    void brokenJsonFailsLoudly() {
        assertThatThrownBy(() -> converter.convertToEntityAttribute("{not-json"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("저장된 렌더 스펙 JSON이 깨져 있다");
        assertThatThrownBy(() -> converter.convertToEntityAttribute("{\"canvasWidth\":" + "x".repeat(300)))
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(tools.jackson.core.JacksonException.class);
    }
}
