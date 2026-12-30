package com.harucut.participant.entity;

import com.harucut.participant.enums.CaptureRunStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CaptureRun — 회차의 활성 판정·닫기")
class CaptureRunTest {

    private static final LocalDateTime EXPIRES = LocalDateTime.of(2026, 12, 25, 12, 30);

    @Test
    @DisplayName("activeAt: ACTIVE 이고 만료 전일 때만 — 만료 시각과 같은 순간부터는 아니고, 닫은 회차는 만료 전이어도 아니다")
    void activeAt() {
        CaptureRun run = CaptureRun.start(1L, 2L, 3L, 7L, EXPIRES);
        assertThat(run.activeAt(EXPIRES.minusNanos(1))).isTrue();
        assertThat(run.activeAt(EXPIRES)).isFalse();
        assertThat(run.activeAt(EXPIRES.plusSeconds(1))).isFalse();

        run.close(EXPIRES.minusMinutes(10));
        assertThat(run.activeAt(EXPIRES.minusMinutes(5))).isFalse();
    }

    @Test
    @DisplayName("close: CLOSED 로 바꾸고 기기의 활성 자리를 비우며 stateVersion 을 올린다 — 부스 화면이 늦게 온 이전 응답을 가려낸다")
    void close() {
        CaptureRun run = CaptureRun.start(1L, 2L, 3L, 7L, EXPIRES);
        assertThat(run.getStateVersion()).isEqualTo(1);
        assertThat(run.getActiveBoothDeviceId()).isEqualTo(7L);

        run.close(EXPIRES.minusMinutes(10));

        assertThat(run.getStatus()).isEqualTo(CaptureRunStatus.CLOSED);
        assertThat(run.getActiveBoothDeviceId()).isNull();
        assertThat(run.getBoothDeviceId()).isEqualTo(7L);
        assertThat(run.getClosedAt()).isEqualTo(EXPIRES.minusMinutes(10));
        assertThat(run.getStateVersion()).isEqualTo(2);
    }
}
