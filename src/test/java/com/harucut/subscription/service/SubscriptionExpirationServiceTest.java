package com.harucut.subscription.service;

import org.springframework.test.util.ReflectionTestUtils;
import com.harucut.support.PaymentFixtures;
import com.harucut.support.SubscriptionFixtures;
import com.harucut.payment.config.PaymentProperties;
import com.harucut.payment.entity.BillingKey;
import com.harucut.payment.enums.BillingKeyStatus;
import com.harucut.payment.repository.BillingKeyRepository;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.subscription.store.config.StoreProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("SubscriptionExpirationService")
class SubscriptionExpirationServiceTest {

    private static final Long SUB_ID = 5L;
    private static final Long USER_ID = 1L;
    private static final LocalDateTime BASE_TIME = LocalDateTime.of(2032, 1, 10, 0, 0);

    @Mock
    private UserSubscriptionRepository userSubscriptionRepository;

    @Mock
    private BillingKeyRepository billingKeyRepository;

    private SubscriptionExpirationService service;

    @BeforeEach
    void setUp() {
        PaymentProperties payment = mock(PaymentProperties.class);
        lenient().when(payment.graceDays()).thenReturn(3);
        StoreProperties store = mock(StoreProperties.class);
        lenient().when(store.graceDays()).thenReturn(3);
        service = new SubscriptionExpirationService(userSubscriptionRepository, billingKeyRepository,
                payment, store);
    }

    @Test
    @DisplayName("만료 대상이면 BASIC으로 강등하고 활성 빌링키를 해제한다")
    void expiresToFreeAndReleasesBillingKeys() {
        UserSubscription subscription = canceledSubscription();
        BillingKey billingKey = PaymentFixtures.billingKey(USER_ID, "bk-1");
        given(userSubscriptionRepository.lockById(SUB_ID)).willReturn(Optional.of(subscription));
        given(billingKeyRepository.findAllByUserIdAndStatus(USER_ID, BillingKeyStatus.ACTIVE))
                .willReturn(List.of(billingKey));

        service.expire(SUB_ID, BASE_TIME);

        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
        assertThat(subscription.getCurrentPeriodStart()).isNull();
        assertThat(subscription.getCurrentPeriodEnd()).isNull();
        assertThat(subscription.isAutoRenew()).isFalse();
        assertThat(billingKey.getStatus()).isEqualTo(BillingKeyStatus.DELETED);
    }

    @Test
    @DisplayName("구독이 사라졌으면 아무것도 하지 않는다")
    void missingSubscriptionDoesNothing() {
        given(userSubscriptionRepository.lockById(SUB_ID)).willReturn(Optional.empty());

        service.expire(SUB_ID, BASE_TIME);

        then(billingKeyRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("리더가 고른 뒤 갱신이 커밋됐으면(기한 연장·상태 ACTIVE) 잠그고 다시 봐서 건너뛴다 — 강등하지 않는다")
    void skipsWhenRenewedMeanwhile() {
        UserSubscription renewed = SubscriptionFixtures.store(USER_ID, SubscriptionSource.APP_STORE, PlanTier.PLUS,
                SubscriptionStatus.ACTIVE, BASE_TIME.minusMonths(1), BASE_TIME.plusMonths(1), true);
        given(userSubscriptionRepository.lockById(SUB_ID)).willReturn(Optional.of(renewed));

        service.expire(SUB_ID, BASE_TIME);

        assertThat(renewed.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(renewed.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        then(billingKeyRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("재확인 조건은 리더와 같다 — 스토어 ACTIVE 는 유예(3일) 뒤에만, 웹 PAST_DUE 도 유예 뒤에만")
    void expirableMatchesReader() {
        UserSubscription store = SubscriptionFixtures.store(USER_ID, SubscriptionSource.PLAY_STORE, PlanTier.PLUS,
                SubscriptionStatus.ACTIVE, BASE_TIME.minusMonths(1), BASE_TIME.minusDays(2), true);
        assertThat(service.isExpirable(store, BASE_TIME)).isFalse();
        store.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE,
                BASE_TIME.minusMonths(1), BASE_TIME.minusDays(3), true);
        assertThat(service.isExpirable(store, BASE_TIME)).isTrue();

        UserSubscription web = SubscriptionFixtures.paid(USER_ID, PlanTier.PLUS, BASE_TIME.minusMonths(1), BASE_TIME.minusDays(1));
        assertThat(service.isExpirable(web, BASE_TIME)).isFalse();   // 웹 ACTIVE 는 갱신 배치 몫
        web.markPastDue();
        assertThat(service.isExpirable(web, BASE_TIME)).isFalse();
        assertThat(service.isExpirable(canceledSubscription(), BASE_TIME)).isTrue();
    }

    // ── fixtures ──────────────────────────────

    private UserSubscription canceledSubscription() {
        UserSubscription subscription = SubscriptionFixtures.paid(USER_ID, PlanTier.PLUS, BASE_TIME.minusMonths(1), BASE_TIME.minusDays(1));
        subscription.cancelAutoRenew();
        return subscription;
    }

    @Test
    @DisplayName("만료 판정 진리표 — 기한 없음은 대상 아님, CANCELED 는 기한 정각부터, 웹(출처 없음 포함) PAST_DUE 는 결제 유예 정각부터, 스토어 ACTIVE·PAST_DUE 는 스토어 유예 정각부터")
    void expirableTruthTable() {
        // 유예 일수를 달리해 어느 쪽 유예를 보는지 가른다: 결제 3일, 스토어 5일
        PaymentProperties payment = mock(PaymentProperties.class);
        lenient().when(payment.graceDays()).thenReturn(3);
        StoreProperties store = mock(StoreProperties.class);
        lenient().when(store.graceDays()).thenReturn(5);
        SubscriptionExpirationService service = new SubscriptionExpirationService(userSubscriptionRepository, billingKeyRepository, payment, store);

        // 기한 없음(BASIC 불변식) — 상태가 무엇이든 대상이 아니다
        UserSubscription basic = UserSubscription.createBasic(USER_ID);
        assertThat(service.isExpirable(basic, BASE_TIME)).isFalse();
        ReflectionTestUtils.setField(basic, "subscriptionStatus", SubscriptionStatus.CANCELED);
        assertThat(service.isExpirable(basic, BASE_TIME)).isFalse();

        // CANCELED — 출처와 상관없이 기한 정각부터, 그 전에는 아니다
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.CANCELED, BASE_TIME), BASE_TIME)).isTrue();
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.CANCELED, BASE_TIME.plusSeconds(1)), BASE_TIME)).isFalse();
        assertThat(service.isExpirable(row(SubscriptionSource.APP_STORE, SubscriptionStatus.CANCELED, BASE_TIME), BASE_TIME)).isTrue();
        assertThat(service.isExpirable(row(SubscriptionSource.APP_STORE, SubscriptionStatus.CANCELED, BASE_TIME.plusSeconds(1)), BASE_TIME)).isFalse();

        // 웹 PAST_DUE — 결제 유예(3일) 정각부터. 출처가 비어 있는 옛 행도 웹으로 본다
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.PAST_DUE, BASE_TIME.minusDays(3)), BASE_TIME)).isTrue();
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.PAST_DUE, BASE_TIME.minusDays(3).plusSeconds(1)), BASE_TIME)).isFalse();
        assertThat(service.isExpirable(row(null, SubscriptionStatus.PAST_DUE, BASE_TIME.minusDays(3)), BASE_TIME)).isTrue();
        assertThat(service.isExpirable(row(null, SubscriptionStatus.PAST_DUE, BASE_TIME.minusDays(3).plusSeconds(1)), BASE_TIME)).isFalse();
        // 웹 ACTIVE·EXPIRED 는 기한이 한참 지나도 이 배치 몫이 아니다
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.ACTIVE, BASE_TIME.minusDays(30)), BASE_TIME)).isFalse();
        assertThat(service.isExpirable(row(null, SubscriptionStatus.ACTIVE, BASE_TIME.minusDays(30)), BASE_TIME)).isFalse();
        assertThat(service.isExpirable(row(SubscriptionSource.WEB, SubscriptionStatus.EXPIRED, BASE_TIME.minusDays(30)), BASE_TIME)).isFalse();

        // 스토어 ACTIVE·PAST_DUE — 스토어 유예(5일) 정각부터. 결제 유예(3일)는 적용하지 않는다
        for (SubscriptionSource source : List.of(SubscriptionSource.APP_STORE, SubscriptionSource.PLAY_STORE)) {
            for (SubscriptionStatus status : List.of(SubscriptionStatus.ACTIVE, SubscriptionStatus.PAST_DUE)) {
                assertThat(service.isExpirable(row(source, status, BASE_TIME.minusDays(5)), BASE_TIME)).isTrue();
                assertThat(service.isExpirable(row(source, status, BASE_TIME.minusDays(5).plusSeconds(1)), BASE_TIME)).isFalse();
                assertThat(service.isExpirable(row(source, status, BASE_TIME.minusDays(3)), BASE_TIME)).isFalse();
            }
            assertThat(service.isExpirable(row(source, SubscriptionStatus.EXPIRED, BASE_TIME.minusDays(30)), BASE_TIME)).isFalse();
        }
    }

    private static UserSubscription row(SubscriptionSource source, SubscriptionStatus status, LocalDateTime end) {
        UserSubscription subscription = UserSubscription.createBasic(USER_ID);
        ReflectionTestUtils.setField(subscription, "source", source);
        ReflectionTestUtils.setField(subscription, "planTier", PlanTier.PLUS);
        ReflectionTestUtils.setField(subscription, "subscriptionStatus", status);
        ReflectionTestUtils.setField(subscription, "currentPeriodStart", end.minusMonths(1));
        ReflectionTestUtils.setField(subscription, "currentPeriodEnd", end);
        return subscription;
    }
}
