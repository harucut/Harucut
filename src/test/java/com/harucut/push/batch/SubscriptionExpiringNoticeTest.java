package com.harucut.push.batch;

import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.support.FixedClockConfig;
import com.harucut.support.SubscriptionFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

@DisplayName("구독 만료 예고 — 대상 판정과 배치 루프")
class SubscriptionExpiringNoticeTest {

    private static final LocalDate TODAY = FixedClockConfig.FIXED_NOW.toLocalDate();
    private static final LocalDateTime WINDOW_START = TODAY.plusDays(3).atStartOfDay();

    @Test
    @DisplayName("대상 — 자동 갱신을 끈(CANCELED) 구독이 오늘+3일 00:00(포함)부터 그다음 날 00:00(제외) 사이에 끝날 때")
    void targetWindow() {
        assertThat(SubscriptionExpiringNoticeService.isTarget(canceledEndingAt(WINDOW_START), TODAY)).isTrue();
        assertThat(SubscriptionExpiringNoticeService.isTarget(canceledEndingAt(WINDOW_START.plusDays(1).minusSeconds(1)), TODAY)).isTrue();
        assertThat(SubscriptionExpiringNoticeService.isTarget(canceledEndingAt(WINDOW_START.minusSeconds(1)), TODAY)).isFalse();
        assertThat(SubscriptionExpiringNoticeService.isTarget(canceledEndingAt(WINDOW_START.plusDays(1)), TODAY)).isFalse();
    }

    @Test
    @DisplayName("대상 아님 — 자동 갱신 중(ACTIVE)이거나 기한이 없는(BASIC) 구독")
    void notTarget() {
        UserSubscription renewing = SubscriptionFixtures.paid(1L, PlanTier.PLUS, WINDOW_START.minusDays(30), WINDOW_START.plusHours(15));
        assertThat(SubscriptionExpiringNoticeService.isTarget(renewing, TODAY)).isFalse();

        UserSubscription basicCanceled = UserSubscription.createBasic(1L);
        basicCanceled.cancelAutoRenew();
        assertThat(SubscriptionExpiringNoticeService.isTarget(basicCanceled, TODAY)).isFalse();
    }

    @Test
    @DisplayName("배치 — 시계의 오늘로 후보를 고르고, 한 건이 실패해도 건너뛰고 나머지를 이어 간다(예외를 밖으로 내지 않는다)")
    void schedulerSkipsFailuresAndContinues() {
        SubscriptionExpiringNoticeService noticeService = mock(SubscriptionExpiringNoticeService.class);
        given(noticeService.candidates(TODAY)).willReturn(List.of(1L, 2L, 3L));
        given(noticeService.notify(1L, TODAY)).willReturn(true);
        given(noticeService.notify(2L, TODAY)).willThrow(new IllegalStateException("잠금 실패"));
        given(noticeService.notify(3L, TODAY)).willReturn(false);
        SubscriptionExpiringNoticeScheduler scheduler =
                new SubscriptionExpiringNoticeScheduler(noticeService, FixedClockConfig.at(FixedClockConfig.FIXED_NOW));

        assertThatCode(scheduler::run).doesNotThrowAnyException();

        then(noticeService).should().notify(1L, TODAY);
        then(noticeService).should().notify(2L, TODAY);
        then(noticeService).should().notify(3L, TODAY);
    }

    @Test
    @DisplayName("배치 — 후보가 없으면 아무도 알리지 않는다")
    void schedulerWithNoCandidates() {
        SubscriptionExpiringNoticeService noticeService = mock(SubscriptionExpiringNoticeService.class);
        given(noticeService.candidates(TODAY)).willReturn(List.of());

        new SubscriptionExpiringNoticeScheduler(noticeService, FixedClockConfig.at(FixedClockConfig.FIXED_NOW)).run();

        then(noticeService).should().candidates(TODAY);
        then(noticeService).shouldHaveNoMoreInteractions();
    }

    private static UserSubscription canceledEndingAt(LocalDateTime end) {
        UserSubscription subscription = SubscriptionFixtures.paid(1L, PlanTier.PLUS, end.minusDays(30), end);
        subscription.cancelAutoRenew();
        return subscription;
    }
}
