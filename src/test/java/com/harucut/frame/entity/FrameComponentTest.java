package com.harucut.frame.entity;

import com.harucut.frame.enums.ComponentType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// "안 보냈다"(null)의 번역과 opacity 읽기 — 응답·합성 상한 검사·발행본이 같이 쓰는 값이다
@DisplayName("FrameComponent — 생략 값의 기본값과 opacity")
class FrameComponentTest {

    @Test
    @DisplayName("너비·높이를 생략하면 0.0, 배율을 생략하면 1.0")
    void omittedDimensions() {
        FrameComponent component = FrameComponent.builder().source("봄").type(ComponentType.TEXT).build();

        assertThat(component.effectiveWidth()).isEqualTo(0.0);
        assertThat(component.effectiveHeight()).isEqualTo(0.0);
        assertThat(component.effectiveScale()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("보낸 값은 그대로다 — 배율 0 도 1 로 바꾸지 않는다")
    void givenDimensions() {
        FrameComponent component = FrameComponent.builder().source("봄").type(ComponentType.TEXT)
                .width(360.5).height(480.25).scale(0.0).build();

        assertThat(component.effectiveWidth()).isEqualTo(360.5);
        assertThat(component.effectiveHeight()).isEqualTo(480.25);
        assertThat(component.effectiveScale()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("opacity: 숫자면 0~1 로 자르고(정수도 숫자다), 없거나 숫자가 아니면 1")
    void opacity() {
        assertThat(withStyle(Map.of("opacity", 0.35)).opacity()).isEqualTo(0.35);
        assertThat(withStyle(Map.of("opacity", 0)).opacity()).isEqualTo(0.0);
        assertThat(withStyle(Map.of("opacity", 1)).opacity()).isEqualTo(1.0);
        assertThat(withStyle(Map.of("opacity", 1.7)).opacity()).isEqualTo(1.0);
        assertThat(withStyle(Map.of("opacity", -0.2)).opacity()).isEqualTo(0.0);
        assertThat(withStyle(Map.of("opacity", "0.5")).opacity()).isEqualTo(1.0);
        assertThat(withStyle(Map.of("borderRadius", 8)).opacity()).isEqualTo(1.0);
        assertThat(withStyle(null).opacity()).isEqualTo(1.0);
    }

    private static FrameComponent withStyle(Map<String, Object> style) {
        return FrameComponent.builder().source("uploads/a.png").type(ComponentType.STICKER).style(style).build();
    }
}
