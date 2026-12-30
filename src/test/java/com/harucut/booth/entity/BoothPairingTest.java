package com.harucut.booth.entity;

import com.harucut.booth.enums.PairingStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("BoothPairing — 연결 거래의 열림·잠김")
class BoothPairingTest {

    private static final LocalDateTime EXPIRES = LocalDateTime.of(2026, 12, 25, 12, 10);

    @Test
    @DisplayName("openAt: OPEN 이고 만료 전일 때만 — 만료 시각과 같은 순간은 닫혀 있고, 닫은 거래는 만료 전이어도 아니다")
    void openAt() {
        BoothPairing pairing = pairing();
        assertThat(pairing.openAt(EXPIRES.minusNanos(1))).isTrue();
        assertThat(pairing.openAt(EXPIRES)).isFalse();
        pairing.close();
        assertThat(pairing.getStatus()).isEqualTo(PairingStatus.CLOSED);
        assertThat(pairing.openAt(EXPIRES.minusMinutes(5))).isFalse();
    }

    @Test
    @DisplayName("lockedOut: 닫혔고 실패가 한도에 닿았을 때만 — 재발급으로 닫힌 거래(실패 한도 미만)와 아직 열린 거래는 아니다")
    void lockedOut() {
        BoothPairing open = pairing();
        ReflectionTestUtils.setField(open, "failedAttempts", 5);
        assertThat(open.lockedOut(5)).isFalse();          // 한도에 닿았어도 아직 OPEN 이면 잠긴 것이 아니다

        BoothPairing reissued = pairing();
        ReflectionTestUtils.setField(reissued, "failedAttempts", 4);
        reissued.close();
        assertThat(reissued.lockedOut(5)).isFalse();      // 닫혔지만 실패 한도 때문이 아니다

        BoothPairing locked = pairing();
        ReflectionTestUtils.setField(locked, "failedAttempts", 5);
        locked.close();
        assertThat(locked.lockedOut(5)).isTrue();
    }

    @Test
    @DisplayName("close: OPEN 만 CLOSED 로 — 이미 교환된(REDEEMED) 거래는 건드리지 않는다")
    void closeOnlyOpen() {
        BoothPairing redeemed = pairing();
        ReflectionTestUtils.setField(redeemed, "status", PairingStatus.REDEEMED);
        redeemed.close();
        assertThat(redeemed.getStatus()).isEqualTo(PairingStatus.REDEEMED);
    }

    private static BoothPairing pairing() {
        return new BoothPairing(1L, "ABCD", "h".repeat(64), EXPIRES);
    }
}
