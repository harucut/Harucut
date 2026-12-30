package com.harucut.event.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.dto.PhotoDtos;
import com.harucut.media.compose.ComposeFailureCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PhotoService — 실패 사유 접기와 목록 커서")
class PhotoServiceRulesTest {

    @ParameterizedTest
    @EnumSource(ComposeFailureCode.class)
    @DisplayName("failure: 작업에 남은 failureCode 를 그대로 내보낸다 — 파일이 없는 두 가지만 retryable=false")
    void failureIsTheStoredCode(ComposeFailureCode code) {
        boolean missing = code == ComposeFailureCode.SOURCE_MISSING || code == ComposeFailureCode.ASSET_MISSING;

        // 문구에 다른 종류로 읽힐 말이 있어도 코드가 이긴다
        assertThat(PhotoService.failure(code, "NoSuchKey: timeout")).isEqualTo(new PhotoDtos.Failure(code.name(), !missing));
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', nullValues = "null", value = {
            "null|UNKNOWN|true",
            "java.lang.OutOfMemoryError|UNKNOWN|true",
            "Task timed out after 60.00 seconds|TIMED_OUT|true",
            "[SOURCE_MISSING] uploads/a.jpg|SOURCE_MISSING|false"})
    @DisplayName("failure: 코드가 없는 옛 작업은 실행기 통지와 같은 규칙으로 읽고, 알 수 없으면 UNKNOWN — 다른 종류로 꾸미지 않는다")
    void failureWithoutCode(String reason, String code, boolean retryable) {
        assertThat(PhotoService.failure(null, reason)).isEqualTo(new PhotoDtos.Failure(code, retryable));
    }

    @Test
    @DisplayName("커서: (created_at, id) 를 base64url(패딩 없음)로 싣고 그대로 되읽는다")
    void cursorRoundTrip() {
        PhotoService.Cursor cursor = new PhotoService.Cursor(LocalDateTime.of(2026, 12, 25, 9, 30, 15, 123_000_000), 4821L);

        String encoded = cursor.encode();

        assertThat(encoded).doesNotContain("=", "+", "/");
        assertThat(new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8)).isEqualTo("2026-12-25T09:30:15.123|4821");
        assertThat(PhotoService.Cursor.decode(encoded)).isEqualTo(cursor);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("커서: 없거나 비었으면 처음부터(null)")
    void blankCursorMeansStart(String value) {
        assertThat(PhotoService.Cursor.decode(value)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"!!!not-base64!!!", "bm8tcGlwZQ", "MjAyNi0xMi0yNVQwOTozMHxhYmM", "bm90LWEtZGF0ZXwx"})
    @DisplayName("커서: 해석할 수 없으면 400 GEN-002 — base64 아님·구분자 없음·id 가 숫자 아님·시각이 아님")
    void brokenCursorIsRejected(String value) {
        assertThatThrownBy(() -> PhotoService.Cursor.decode(value)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE));
    }
}
