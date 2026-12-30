package com.harucut.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Times")
class TimesTest {

    private static final Clock SEOUL = Clock.fixed(Instant.parse("2026-07-22T01:00:00Z"), ZoneId.of("Asia/Seoul"));
    private static final Clock UTC = Clock.fixed(Instant.parse("2026-07-22T01:00:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("offset — 저장 시각을 시계의 시간대로 읽는다(같은 벽시계 숫자, 시계마다 다른 오프셋)")
    void offset() {
        LocalDateTime stored = LocalDateTime.of(2026, 7, 22, 10, 0);

        assertThat(Times.offset(stored, SEOUL)).isEqualTo(OffsetDateTime.of(stored, ZoneOffset.ofHours(9)));
        assertThat(Times.offset(stored, SEOUL).getOffset()).isEqualTo(ZoneOffset.ofHours(9));
        assertThat(Times.offset(stored, UTC).getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(Times.offset(stored, UTC).toLocalDateTime()).isEqualTo(stored);
    }

    @Test
    @DisplayName("local — 다른 오프셋으로 온 시각도 같은 순간의 시계 시간대 벽시계로 바꾼다")
    void local() {
        assertThat(Times.local(OffsetDateTime.parse("2026-07-22T01:00:00Z"), SEOUL)).isEqualTo(LocalDateTime.of(2026, 7, 22, 10, 0));
        assertThat(Times.local(OffsetDateTime.parse("2026-07-22T10:00:00+09:00"), SEOUL)).isEqualTo(LocalDateTime.of(2026, 7, 22, 10, 0));
        assertThat(Times.local(OffsetDateTime.parse("2026-07-22T10:00:00+09:00"), UTC)).isEqualTo(LocalDateTime.of(2026, 7, 22, 1, 0));
    }

    @Test
    @DisplayName("null 은 null 로 돌려준다 — 두 방향 모두")
    void nulls() {
        assertThat(Times.offset(null, SEOUL)).isNull();
        assertThat(Times.local(null, SEOUL)).isNull();
    }

    @Test
    @DisplayName("offset 과 local 은 같은 시계에서 서로 되돌린다")
    void roundTrip() {
        LocalDateTime stored = LocalDateTime.of(2026, 12, 31, 23, 59, 59);

        assertThat(Times.local(Times.offset(stored, SEOUL), SEOUL)).isEqualTo(stored);
    }
}
