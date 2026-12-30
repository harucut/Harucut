package com.harucut.subscription.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.subscription.policy.Retention;
import com.harucut.subscription.policy.PlanPolicy;
import com.harucut.subscription.policy.FrameLimit;
import com.harucut.subscription.exception.SubscriptionErrorCode;
import com.harucut.support.FixedClockConfig;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.BDDMockito.given;

// 요금제 한도 임시 통일(전부 무제한) 상태의 기대값이다.
// 정책이 다시 갈라지면 git 이력의 이전 버전이 요금제별 시나리오 목록이다 —
// SUBS-003(보관 한도 초과)·SUBS-002(내역 기간 초과) throw 경로는 지금 어떤 요금제로도
// 도달할 수 없어 커버리지를 잃은 상태고, 그때 반드시 되살려야 한다
@ExtendWith(MockitoExtension.class)
class SubscriptionPolicyServiceTest {

    private static final Long USER_ID = 1L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 16, 12, 0);

    @Mock
    private UserSubscriptionRepository userSubscriptionRepository;

    private SubscriptionPolicyService policyService;

    @BeforeEach
    void setUp() {
        Clock fixedClock = FixedClockConfig.at(NOW);
        policyService = new SubscriptionPolicyService(userSubscriptionRepository, fixedClock);
    }

    @Nested
    @DisplayName("assertFrameRetentionLimit")
    class AssertFrameRetentionLimit {

        @Test
        @DisplayName("모든 요금제가 몇 개를 보유해도 허용된다")
        void allTiersAlwaysAllow() {
            for (PlanTier tier : PlanTier.values()) {
                givenTier(tier);

                assertThatCode(() ->
                        policyService.assertFrameRetentionLimit(USER_ID, Integer.MAX_VALUE))
                        .doesNotThrowAnyException();
            }
        }
    }

    @Nested
    @DisplayName("resolveFrameRetentionCap")
    class ResolveFrameRetentionCap {

        @Test
        @DisplayName("모든 요금제가 무제한이라 null이다")
        void allTiersReturnNull() {
            for (PlanTier tier : PlanTier.values()) {
                givenTier(tier);

                assertThat(policyService.resolveFrameRetentionCap(USER_ID)).isNull();
            }
        }
    }

    @Nested
    @DisplayName("resolveHistoryCutoff")
    class ResolveHistoryCutoff {

        @Test
        @DisplayName("모든 요금제가 cutoff 없음 — null")
        void allTiersReturnNull() {
            for (PlanTier tier : PlanTier.values()) {
                givenTier(tier);

                assertThat(policyService.resolveHistoryCutoff(USER_ID)).isNull();
            }
        }
    }

    @Nested
    @DisplayName("assertHistoryAccessible")
    class AssertHistoryAccessible {

        @Test
        @DisplayName("아무리 오래된 내역도 모든 요금제에서 접근할 수 있다")
        void anyTierAccessesAnything() {
            for (PlanTier tier : PlanTier.values()) {
                givenTier(tier);

                assertThatCode(() -> policyService.assertHistoryAccessible(
                        USER_ID, NOW.minusYears(10)))
                        .doesNotThrowAnyException();
            }
        }

        @Test
        @DisplayName("생성 시각을 모르는 내역은 막지 않는다")
        void unknownCreatedAtIsAccessible() {
            givenTier(PlanTier.BASIC);

            assertThatCode(() -> policyService.assertHistoryAccessible(USER_ID, null))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("구독이 없는 경우")
    class Fallback {

        // 만료된 PLUS → BASIC 강등(effectiveTier)은 정책이 전부 같아진 지금 여기서는
        // 관측할 수 없다 — UserSubscriptionTest가 tier 판정 자체를 커버한다
        @Test
        @DisplayName("구독 행이 없으면 예외가 아니라 BASIC 정책으로 판정한다")
        void noSubscriptionFallsBackToBasic() {
            given(userSubscriptionRepository.findByUserId(USER_ID)).willReturn(Optional.empty());

            assertThat(policyService.resolveHistoryCutoff(USER_ID)).isNull();
            assertThatCode(() -> policyService.assertFrameRetentionLimit(USER_ID, 0))
                    .doesNotThrowAnyException();
        }
    }

    private void givenTier(PlanTier tier) {
        UserSubscription subscription = UserSubscription.createBasic(USER_ID);
        if (tier != PlanTier.BASIC) {
            subscription.activatePaid(tier,
                    LocalDateTime.of(2026, 8, 1, 0, 0), LocalDateTime.of(2026, 9, 1, 0, 0));
        }
        given(userSubscriptionRepository.findByUserId(USER_ID)).willReturn(Optional.of(subscription));
    }

    /*
     * 지금은 모든 요금제가 무제한이라 한도 초과 길은 실제 요금제로는 닿지 않는다. 한도를 다시 켰을 때의 계약(SUBS-002·003, 상한 값, 기준 시각)을
     * 한도가 있는 요금제를 흉내 내 고정한다 — 서비스가 요금제의 정책을 그대로 따르는지를 본다.
     */
    @Nested
    @DisplayName("한도가 있는 요금제라면")
    class LimitedPlan {

        @Test
        @DisplayName("프레임 상한에 닿으면 SUBS-003, 그 아래는 통과 — 상한 값을 그대로 돌려준다")
        void frameLimit() {
            givenPolicy(new PlanPolicy(new FrameLimit.Limited(3), new Retention.Unlimited()));

            assertThatCode(() -> policyService.assertFrameRetentionLimit(USER_ID, 2)).doesNotThrowAnyException();
            assertCode(() -> policyService.assertFrameRetentionLimit(USER_ID, 3), SubscriptionErrorCode.PLAN_FRAME_RETENTION_EXCEEDED);
            assertThat(policyService.resolveFrameRetentionCap(USER_ID)).isEqualTo(3);
        }

        @Test
        @DisplayName("보관 기간 밖의 내역은 SUBS-002, 경계(정확히 기간만큼 전)는 접근 가능 — 기준 시각은 주입한 시계")
        void historyRetention() {
            givenPolicy(new PlanPolicy(new FrameLimit.Unlimited(), new Retention.Days(7)));

            assertThat(policyService.resolveHistoryCutoff(USER_ID)).isEqualTo(NOW.minusDays(7));
            assertThat(policyService.isHistoryAccessible(USER_ID, NOW.minusDays(7))).isTrue();
            assertThat(policyService.isHistoryAccessible(USER_ID, NOW.minusDays(7).minusSeconds(1))).isFalse();
            assertThatCode(() -> policyService.assertHistoryAccessible(USER_ID, NOW.minusDays(7))).doesNotThrowAnyException();
            assertCode(() -> policyService.assertHistoryAccessible(USER_ID, NOW.minusDays(7).minusSeconds(1)),
                    SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED);
        }

        private void givenPolicy(PlanPolicy policy) {
            PlanTier limited = mock(PlanTier.class);
            given(limited.getPolicy()).willReturn(policy);
            UserSubscription subscription = mock(UserSubscription.class);
            given(subscription.effectiveTier(NOW)).willReturn(limited);
            given(userSubscriptionRepository.findByUserId(USER_ID)).willReturn(Optional.of(subscription));
        }
    }
}
