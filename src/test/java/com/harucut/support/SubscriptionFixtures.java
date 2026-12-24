package com.harucut.support;

import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;

import java.time.LocalDateTime;

// 구독 준비 — 가입 직후의 BASIC 행(UserSubscription.createBasic)에서 유료 상태로 올린 것. 해지·연체는 받은 쪽에서 전이를 더 부른다
public final class SubscriptionFixtures {

    private SubscriptionFixtures() {
    }

    /** 웹 정기결제 구독 — ACTIVE, 자동갱신 */
    public static UserSubscription paid(Long userId, PlanTier tier, LocalDateTime start, LocalDateTime end) {
        UserSubscription subscription = UserSubscription.createBasic(userId);
        subscription.activatePaid(tier, start, end);
        return subscription;
    }

    /** 스토어 구독 — 상태·자동갱신은 스토어 구매를 옮긴 값 그대로 */
    public static UserSubscription store(Long userId, SubscriptionSource source, PlanTier tier, SubscriptionStatus status,
                                         LocalDateTime start, LocalDateTime end, boolean autoRenew) {
        UserSubscription subscription = UserSubscription.createBasic(userId);
        subscription.activateStore(source, tier, status, start, end, autoRenew);
        return subscription;
    }
}
