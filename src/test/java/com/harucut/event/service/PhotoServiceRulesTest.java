package com.harucut.event.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.dto.PhotoDtos;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PhotoService — 실패 사유 접기와 목록 커서")
class PhotoServiceRulesTest {

    @ParameterizedTest(name = "{0} → {1} (retryable={2})")
    @CsvSource(delimiter = '|', value = {
            "NoSuchKey: uploads/a.jpg|INPUT_MISSING|false",
            "S3 object Not Found|INPUT_MISSING|false",
            "input MISSING for slot 2|INPUT_MISSING|false",
            "Read timeout after 30s|TIMEOUT|true",
            "Task timed out after 60.00 seconds|TIMEOUT|true",
            "EventAgeExceeded|TIMEOUT|true",
            "java.lang.OutOfMemoryError|COMPOSE_FAILED|true",
            "사진함에서 삭제|COMPOSE_FAILED|true"})
    @DisplayName("failure: 내부 실패 사유를 화면용 코드로 접는다(대소문자 무시) — 입력 없음은 다시 해도 안 되고, 시간 초과·그 밖은 다시 할 수 있다")
    void failureFolds(String reason, String code, boolean retryable) {
        assertThat(PhotoService.failure(reason)).isEqualTo(new PhotoDtos.Failure(code, retryable));
    }

    @Test
    @DisplayName("failure: 사유가 없으면 COMPOSE_FAILED(다시 할 수 있음), 입력 없음이 시간 초과보다 먼저다")
    void failureWithoutReason() {
        assertThat(PhotoService.failure(null)).isEqualTo(new PhotoDtos.Failure("COMPOSE_FAILED", true));
        assertThat(PhotoService.failure("timeout while reading: NoSuchKey")).isEqualTo(new PhotoDtos.Failure("INPUT_MISSING", false));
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
