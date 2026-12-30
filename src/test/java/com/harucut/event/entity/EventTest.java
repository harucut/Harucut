package com.harucut.event.entity;

import com.harucut.event.enums.EventKind;
import com.harucut.event.enums.EventStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Event — 촬영 열림·상태 전이·주소 변경")
class EventTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 12, 0);

    @Test
    @DisplayName("captureOpen: 게시 전(DRAFT)은 닫혀 있고, 게시하면(LIVE) 일정이 없어도 열린다")
    void draftIsClosedLiveIsOpen() {
        Event event = draft();
        assertThat(event.captureOpen(NOW)).isFalse();
        event.publish(1L);
        assertThat(event.getStatus()).isEqualTo(EventStatus.LIVE);
        assertThat(event.captureOpen(NOW)).isTrue();
    }

    @Test
    @DisplayName("captureOpen: 일시 중지면 닫히고 재개하면 열린다")
    void pauseCloses() {
        Event event = live();
        event.pause();
        assertThat(event.isPaused()).isTrue();
        assertThat(event.captureOpen(NOW)).isFalse();
        event.resume();
        assertThat(event.captureOpen(NOW)).isTrue();
    }

    @Test
    @DisplayName("captureOpen: 시작 시각부터 열리고(같은 순간 포함) 종료 시각부터 닫힌다(같은 순간 닫힘)")
    void scheduleBounds() {
        Event event = live();
        event.schedule(NOW, NOW.plusHours(1));
        assertThat(event.captureOpen(NOW.minusNanos(1))).isFalse();
        assertThat(event.captureOpen(NOW)).isTrue();
        assertThat(event.captureOpen(NOW.plusHours(1).minusNanos(1))).isTrue();
        assertThat(event.captureOpen(NOW.plusHours(1))).isFalse();

        event.schedule(null, NOW.plusHours(1));   // 시작이 없으면 처음부터
        assertThat(event.captureOpen(NOW.minusYears(1))).isTrue();
        event.schedule(NOW, null);                // 종료가 없으면 끝없이
        assertThat(event.captureOpen(NOW.plusYears(1))).isTrue();
    }

    @Test
    @DisplayName("captureOpen: 상시 캠페인은 저장된 종료 시각이 지나도 열려 있다 — 시작 시각은 그대로 본다")
    void alwaysOnIgnoresEnd() {
        Event event = live();
        event.changeKind(EventKind.ALWAYS_ON);
        event.schedule(NOW, NOW.plusHours(1));
        assertThat(event.isAlwaysOn()).isTrue();
        assertThat(event.captureOpen(NOW.plusDays(30))).isTrue();
        assertThat(event.captureOpen(NOW.minusMinutes(1))).isFalse();
    }

    @Test
    @DisplayName("촬영 종료·보관 종료 뒤에는 닫혀 있다. 촬영 종료 뒤 재게시는 LIVE 로 돌리지 않는다")
    void closedStaysClosed() {
        Event event = live();
        event.closeCapture();
        assertThat(event.getStatus()).isEqualTo(EventStatus.CAPTURE_CLOSED);
        assertThat(event.captureOpen(NOW)).isFalse();
        event.publish(2L);
        assertThat(event.getStatus()).isEqualTo(EventStatus.CAPTURE_CLOSED);
        assertThat(event.getCurrentExperienceVersionId()).isEqualTo(2L);

        event.archive(NOW);
        assertThat(event.getStatus()).isEqualTo(EventStatus.ARCHIVED);
        assertThat(event.getArchivedAt()).isEqualTo(NOW);
        assertThat(event.captureOpen(NOW)).isFalse();
    }

    @Test
    @DisplayName("일시 중지·재개·촬영 종료는 LIVE 에서만 — 다른 상태면 그 상태를 적은 IllegalStateException 이고 아무것도 바뀌지 않는다")
    void transitionsNeedLive() {
        for (EventStatus status : EnumSet.complementOf(EnumSet.of(EventStatus.LIVE))) {
            Event event = in(status);
            for (Runnable action : Set.<Runnable>of(event::pause, event::resume, event::closeCapture)) {
                assertThatThrownBy(action::run).isInstanceOf(IllegalStateException.class).hasMessageContaining(status.name());
            }
            assertThat(event.getStatus()).isEqualTo(status);
            assertThat(event.isPaused()).isFalse();
        }
    }

    @Test
    @DisplayName("changeSlug: 게시 전에는 바뀌고, 한 번이라도 게시했으면 IllegalStateException 이고 주소는 그대로다")
    void changeSlugOnlyBeforePublish() {
        Event event = draft();
        event.changeSlug("new-slug");
        assertThat(event.getSlug()).isEqualTo("new-slug");

        event.publish(1L);
        assertThatThrownBy(() -> event.changeSlug("another")).isInstanceOf(IllegalStateException.class);
        assertThat(event.getSlug()).isEqualTo("new-slug");
    }

    private static Event draft() {
        return Event.draft(1L, "slug", "행사", 1L, "{}");
    }

    private static Event live() {
        Event event = draft();
        event.publish(1L);
        return event;
    }

    private static Event in(EventStatus status) {
        Event event = draft();
        switch (status) {
            case DRAFT -> {
            }
            case LIVE -> event.publish(1L);
            case CAPTURE_CLOSED -> {
                event.publish(1L);
                event.closeCapture();
            }
            case ARCHIVED -> event.archive(NOW);
        }
        return event;
    }
}
