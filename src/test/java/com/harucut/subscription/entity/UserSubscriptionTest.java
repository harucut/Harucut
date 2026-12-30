package com.harucut.subscription.entity;

import com.harucut.subscription.config.PlanPricingProperties;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class UserSubscriptionTest {

    private static final Long USER_ID = 1L;
    private static final LocalDateTime PERIOD_START = LocalDateTime.of(2026, 8, 1, 0, 0);
    private static final LocalDateTime PERIOD_END = LocalDateTime.of(2026, 9, 1, 0, 0);

    @Nested
    @DisplayName("createBasic")
    class CreateBasic {

        @Test
        @DisplayName("가입 기본 구독은 BASIC/ACTIVE, 주기 없음, 자동갱신 없음이다")
        void initialState() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);

            assertThat(subscription.getUserId()).isEqualTo(USER_ID);
            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(subscription.getCurrentPeriodStart()).isNull();
            assertThat(subscription.getCurrentPeriodEnd()).isNull();
            assertThat(subscription.isAutoRenew()).isFalse();
        }
    }

    @Nested
    @DisplayName("effectiveTier")
    class EffectiveTier {

        @Test
        @DisplayName("BASIC은 언제 물어도 BASIC이다")
        void basicIsAlwaysBasic() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);

            assertThat(subscription.effectiveTier(LocalDateTime.of(2026, 8, 16, 12, 0)))
                    .isEqualTo(PlanTier.BASIC);
        }

        @Test
        @DisplayName("유료 tier에 만료일이 없으면 tier를 그대로 반환한다")
        void paidWithoutPeriodEndKeepsTier() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PRO, PERIOD_START, null);

            assertThat(subscription.effectiveTier(LocalDateTime.of(2030, 1, 1, 0, 0)))
                    .isEqualTo(PlanTier.PRO);
        }

        @Test
        @DisplayName("만료 직전에는 유료 tier가 유지된다")
        void beforePeriodEndKeepsTier() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PRO, PERIOD_START, PERIOD_END);

            assertThat(subscription.effectiveTier(PERIOD_END.minusNanos(1)))
                    .isEqualTo(PlanTier.PRO);
        }

        @Test
        @DisplayName("만료 시각 정각은 이미 BASIC이다 — 경계 포함")
        void atPeriodEndFallsToBasic() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PRO, PERIOD_START, PERIOD_END);

            assertThat(subscription.effectiveTier(PERIOD_END)).isEqualTo(PlanTier.BASIC);
        }

        @Test
        @DisplayName("만료 후에는 배치가 강등하기 전이라도 BASIC이다")
        void afterPeriodEndFallsToBasic() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PRO, PERIOD_START, PERIOD_END);

            assertThat(subscription.effectiveTier(PERIOD_END.plusNanos(1)))
                    .isEqualTo(PlanTier.BASIC);
        }

        @Test
        @DisplayName("해지 예약 상태여도 만료 전에는 유료 tier가 유지된다 — 환불 없음 정책")
        void canceledKeepsTierUntilPeriodEnd() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PLUS, PERIOD_START, PERIOD_END);
            subscription.cancelAutoRenew();

            assertThat(subscription.effectiveTier(PERIOD_END.minusNanos(1)))
                    .isEqualTo(PlanTier.PLUS);
        }
    }

    @Nested
    @DisplayName("상태 전이")
    class Transitions {

        @Test
        @DisplayName("activatePaid는 tier와 주기를 설정하고 ACTIVE, 자동갱신을 켠다")
        void activatePaid() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);

            subscription.activatePaid(PlanTier.PLUS, PERIOD_START, PERIOD_END);

            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(subscription.getCurrentPeriodStart()).isEqualTo(PERIOD_START);
            assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
            assertThat(subscription.isAutoRenew()).isTrue();
        }

        @Test
        @DisplayName("cancelAutoRenew는 CANCELED로 바꾸되 tier와 주기는 남긴다")
        void cancelAutoRenew() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PLUS, PERIOD_START, PERIOD_END);

            subscription.cancelAutoRenew();

            assertThat(subscription.isAutoRenew()).isFalse();
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);
            assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        }

        @Test
        @DisplayName("markPastDue는 상태만 연체로 바꾸고 tier·주기·자동갱신은 그대로 둔다")
        void markPastDue() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PLUS, PERIOD_START, PERIOD_END);

            subscription.markPastDue();

            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);
            assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
            assertThat(subscription.isAutoRenew()).isTrue();
        }

        @Test
        @DisplayName("renew는 주기를 갱신하고 ACTIVE로 되돌리되 자동갱신 의사는 건드리지 않는다")
        void renewAfterPastDue() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PLUS, PERIOD_START, PERIOD_END);
            subscription.markPastDue();

            LocalDateTime newStart = LocalDateTime.of(2026, 9, 1, 0, 0);
            LocalDateTime newEnd = LocalDateTime.of(2026, 10, 1, 0, 0);
            subscription.renew(newStart, newEnd);

            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(subscription.getCurrentPeriodStart()).isEqualTo(newStart);
            assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(newEnd);
            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);
            assertThat(subscription.isAutoRenew()).isTrue();
        }

        @Test
        @DisplayName("expireToFree는 BASIC 불변식(주기 null, 자동갱신 없음)을 복원한다")
        void expireToFree() {
            UserSubscription subscription = UserSubscription.createBasic(USER_ID);
            subscription.activatePaid(PlanTier.PRO, PERIOD_START, PERIOD_END);

            subscription.expireToFree();

            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
            assertThat(subscription.getCurrentPeriodStart()).isNull();
            assertThat(subscription.getCurrentPeriodEnd()).isNull();
            assertThat(subscription.isAutoRenew()).isFalse();
        }

    }

    @Test
    @DisplayName("activateStore — 같은 출처의 연장은 시작 시각을 남기고, 출처가 바뀌거나 시작이 비어 있으면 새 시작 시각을 쓴다")
    void activateStoreKeepsStartWithinSameSource() {
        LocalDateTime t0 = LocalDateTime.of(2026, 7, 1, 0, 0);
        UserSubscription subscription = UserSubscription.createBasic(1L);

        // 시작이 비어 있다(무료) → 새 시작
        subscription.activateStore(SubscriptionSource.APP_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, t0, t0.plusMonths(1), true);
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(t0);

        // 같은 출처 → 시작은 그대로, 나머지는 모두 덮는다
        subscription.activateStore(SubscriptionSource.APP_STORE, PlanTier.PRO, SubscriptionStatus.CANCELED, t0.plusDays(10), t0.plusMonths(2), false);
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(t0);
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PRO);
        assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(t0.plusMonths(2));
        assertThat(subscription.isAutoRenew()).isFalse();

        // 다른 출처 → 새 시작
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, t0.plusDays(20), t0.plusMonths(3), true);
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(t0.plusDays(20));
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.PLAY_STORE);

        // 같은 출처인데 시작이 비어 있는 행(옛 데이터) → 새 시작
        org.springframework.test.util.ReflectionTestUtils.setField(subscription, "currentPeriodStart", null);
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, t0.plusDays(30), t0.plusMonths(3), true);
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(t0.plusDays(30));
    }

    @Test
    @DisplayName("출처가 스토어인가 — 앱스토어·플레이만 참, 웹과 출처 없음(null)은 거짓")
    void isStore() {
        assertThat(SubscriptionSource.isStore(SubscriptionSource.APP_STORE)).isTrue();
        assertThat(SubscriptionSource.isStore(SubscriptionSource.PLAY_STORE)).isTrue();
        assertThat(SubscriptionSource.isStore(SubscriptionSource.WEB)).isFalse();
        assertThat(SubscriptionSource.isStore(null)).isFalse();
    }

    @Test
    @DisplayName("요금제 가격 — 등급마다 제 값을 돌려준다")
    void priceOf() {
        PlanPricingProperties pricing = new PlanPricingProperties(1, 3900, 9900);

        assertThat(pricing.priceOf(PlanTier.BASIC)).isEqualTo(1);
        assertThat(pricing.priceOf(PlanTier.PLUS)).isEqualTo(3900);
        assertThat(pricing.priceOf(PlanTier.PRO)).isEqualTo(9900);
    }
}
