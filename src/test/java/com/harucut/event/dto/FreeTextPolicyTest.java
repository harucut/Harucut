package com.harucut.event.dto;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.text.TextStyle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("FreeTextPolicy — 저장 전 검사와 기본값")
class FreeTextPolicyTest {

    private static final FreeTextPolicy.Box BOX = new FreeTextPolicy.Box(0.1, 0.86, 0.8, 0.08);
    private static final List<String> STYLES = List.of("pretendard-bold-dark");

    @Test
    @DisplayName("enabled 가 없으면 GEN-002, 끈 정책은 다른 키가 엉망이어도 통과한다")
    void enabledIsRequiredAndOffSkipsTheRest() {
        assertInvalid(new FreeTextPolicy(null, BOX, STYLES, null, null), "freeText.enabled");
        assertThatCode(() -> new FreeTextPolicy(false, null, null, 999, 999).validate()).doesNotThrowAnyException();
        assertThat(new FreeTextPolicy(false, null, null, null, null).on()).isFalse();
        assertThat(new FreeTextPolicy(null, null, null, null, null).on()).isFalse();
        assertThat(new FreeTextPolicy(true, BOX, STYLES, null, null).on()).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("incompleteBoxes")
    @DisplayName("켠 정책의 box 는 x·y·width·height 가 모두 있어야 한다")
    void boxNeedsAllFour(String name, FreeTextPolicy.Box box) {
        assertInvalid(new FreeTextPolicy(true, box, STYLES, null, null), "모두 필요");
    }

    static Stream<Arguments> incompleteBoxes() {
        return Stream.of(
                Arguments.of("box 없음", null),
                Arguments.of("x 없음", new FreeTextPolicy.Box(null, 0.1, 0.5, 0.1)),
                Arguments.of("y 없음", new FreeTextPolicy.Box(0.1, null, 0.5, 0.1)),
                Arguments.of("width 없음", new FreeTextPolicy.Box(0.1, 0.1, null, 0.1)),
                Arguments.of("height 없음", new FreeTextPolicy.Box(0.1, 0.1, 0.5, null)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("boxesOutsideCanvas")
    @DisplayName("box 는 캔버스 안(0~1 비율)이어야 한다 — 음수 좌표·0 이하 크기·오른쪽·아래로 넘침")
    void boxMustFitCanvas(String name, FreeTextPolicy.Box box) {
        assertInvalid(new FreeTextPolicy(true, box, STYLES, null, null), "캔버스 안");
    }

    static Stream<Arguments> boxesOutsideCanvas() {
        return Stream.of(
                Arguments.of("x 음수", new FreeTextPolicy.Box(-0.01, 0.1, 0.5, 0.1)),
                Arguments.of("y 음수", new FreeTextPolicy.Box(0.1, -0.01, 0.5, 0.1)),
                Arguments.of("width 0", new FreeTextPolicy.Box(0.1, 0.1, 0.0, 0.1)),
                Arguments.of("height 0", new FreeTextPolicy.Box(0.1, 0.1, 0.5, 0.0)),
                Arguments.of("오른쪽으로 넘침", new FreeTextPolicy.Box(0.6, 0.1, 0.41, 0.1)),
                Arguments.of("아래로 넘침", new FreeTextPolicy.Box(0.1, 0.95, 0.5, 0.06)));
    }

    @Test
    @DisplayName("box 는 가장자리에 딱 붙어도 된다 — 0 에서 시작하고 합이 정확히 1 (부동소수 오차 1e-9 까지 허용)")
    void boxMayTouchTheEdges() {
        assertThatCode(() -> new FreeTextPolicy(true, new FreeTextPolicy.Box(0.0, 0.0, 1.0, 1.0), STYLES, null, null).validate())
                .doesNotThrowAnyException();
        // 0.1 + 0.9, 0.7 + 0.3 은 이진 부동소수로 1 을 아주 조금 넘을 수 있다
        assertThatCode(() -> new FreeTextPolicy(true, new FreeTextPolicy.Box(0.1, 0.7, 0.9, 0.3), STYLES, null, null).validate())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("styleIds 는 하나 이상, 아는 스타일만, 중복 없이")
    void styleIds() {
        assertInvalid(new FreeTextPolicy(true, BOX, null, null, null), "하나 이상");
        assertInvalid(new FreeTextPolicy(true, BOX, List.of(), null, null), "하나 이상");
        assertInvalid(new FreeTextPolicy(true, BOX, List.of("pretendard-bold-dark", "pretendard-bold-dark"), null, null), "중복");
        assertInvalid(new FreeTextPolicy(true, BOX, List.of("no-such-style"), null, null), "없는 스타일");
        assertThatCode(() -> new FreeTextPolicy(true, BOX, List.of("pretendard-bold-dark", "pretendard-regular-light"), null, null).validate())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("maxLength 는 1~30, maxLines 는 1~3 — 경계값은 통과하고 바로 밖은 GEN-002, 안 보내면 검사하지 않는다")
    void limits() {
        for (int ok : new int[]{1, FreeTextPolicy.MAX_LENGTH_LIMIT}) {
            assertThatCode(() -> new FreeTextPolicy(true, BOX, STYLES, ok, null).validate()).doesNotThrowAnyException();
        }
        for (int bad : new int[]{0, FreeTextPolicy.MAX_LENGTH_LIMIT + 1}) {
            assertInvalid(new FreeTextPolicy(true, BOX, STYLES, bad, null), "maxLength");
        }
        for (int ok : new int[]{1, FreeTextPolicy.MAX_LINES_LIMIT}) {
            assertThatCode(() -> new FreeTextPolicy(true, BOX, STYLES, null, ok).validate()).doesNotThrowAnyException();
        }
        for (int bad : new int[]{0, FreeTextPolicy.MAX_LINES_LIMIT + 1}) {
            assertInvalid(new FreeTextPolicy(true, BOX, STYLES, null, bad), "maxLines");
        }
    }

    @Test
    @DisplayName("기본값: 글자 수 20·줄 수 1, 정한 값이 있으면 그 값. styles 는 id 순서대로, 없으면 빈 목록, 모르는 id 는 예외")
    void defaults() {
        FreeTextPolicy bare = new FreeTextPolicy(true, BOX, null, null, null);
        assertThat(bare.maxLengthOrDefault()).isEqualTo(20);
        assertThat(bare.maxLinesOrDefault()).isEqualTo(1);
        assertThat(bare.styles()).isEmpty();

        FreeTextPolicy set = new FreeTextPolicy(true, BOX, List.of("pretendard-bold-light", "pretendard-regular-dark"), 7, 3);
        assertThat(set.maxLengthOrDefault()).isEqualTo(7);
        assertThat(set.maxLinesOrDefault()).isEqualTo(3);
        assertThat(set.styles()).containsExactly(TextStyle.PRETENDARD_BOLD_LIGHT, TextStyle.PRETENDARD_REGULAR_DARK);

        assertThatThrownBy(() -> new FreeTextPolicy(true, BOX, Arrays.asList("nope"), null, null).styles())
                .isInstanceOf(NoSuchElementException.class);
    }

    private static void assertInvalid(FreeTextPolicy policy, String messagePart) {
        assertThatThrownBy(policy::validate).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
            assertThat(e.getMessage()).contains(messagePart);
        });
    }
}
