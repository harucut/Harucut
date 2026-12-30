package com.harucut.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Texts")
class TextsTest {

    @Test
    @DisplayName("blankToNull — null·빈 문자열·공백뿐(탭·줄바꿈·전각 공백 포함)이면 null, 아니면 앞뒤 공백을 뗀 값(가운데 공백은 그대로)")
    void blankToNull() {
        assertThat(Texts.blankToNull(null)).isNull();
        assertThat(Texts.blankToNull("")).isNull();
        assertThat(Texts.blankToNull("   ")).isNull();
        assertThat(Texts.blankToNull("\t\n")).isNull();
        assertThat(Texts.blankToNull("\u3000")).isNull();
        assertThat(Texts.blankToNull("a")).isEqualTo("a");
        assertThat(Texts.blankToNull("  신랑 신부  ")).isEqualTo("신랑 신부");
        assertThat(Texts.blankToNull("\u3000메모\u3000")).isEqualTo("메모");
    }
}
