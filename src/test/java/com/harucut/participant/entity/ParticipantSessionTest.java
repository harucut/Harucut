package com.harucut.participant.entity;

import com.harucut.participant.enums.SessionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ParticipantSession — 쓸 수 있는 세션")
class ParticipantSessionTest {

    private static final LocalDateTime EXPIRES = LocalDateTime.of(2026, 12, 25, 12, 0);

    @Test
    @DisplayName("usable: 회수되지 않았고 만료 전일 때만 — RESTRICTED·ACTIVE 는 되고, 만료 시각과 같은 순간·REVOKED 는 안 된다")
    void usable() {
        ParticipantSession session = ParticipantSession.restricted(1L, "h".repeat(64), EXPIRES);
        assertThat(session.getStatus()).isEqualTo(SessionStatus.RESTRICTED);
        assertThat(session.usable(EXPIRES.minusNanos(1))).isTrue();
        assertThat(session.usable(EXPIRES)).isFalse();

        ReflectionTestUtils.setField(session, "status", SessionStatus.ACTIVE);
        assertThat(session.usable(EXPIRES.minusNanos(1))).isTrue();

        ReflectionTestUtils.setField(session, "status", SessionStatus.REVOKED);
        assertThat(session.usable(EXPIRES.minusHours(1))).isFalse();
    }
}
