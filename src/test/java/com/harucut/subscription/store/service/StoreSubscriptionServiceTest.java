package com.harucut.subscription.store.service;

import com.harucut.payment.entity.PaymentOrder;
import com.harucut.payment.enums.OrderStatus;
import com.harucut.payment.enums.OrderType;
import com.harucut.payment.exception.PaymentErrorCode;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.webhook.WebhookReceiptRepository;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.exception.SubscriptionErrorCode;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.subscription.store.StoreEnvironment;
import com.harucut.subscription.store.StorePlatform;
import com.harucut.subscription.store.StorePurchaseStatus;
import com.harucut.subscription.store.config.StoreProperties;
import com.harucut.subscription.store.dto.StorePurchaseDtos;
import com.harucut.subscription.store.entity.StorePurchase;
import com.harucut.subscription.store.repository.StorePurchaseRepository;
import com.harucut.subscription.store.verifier.AppStoreNotification;
import com.harucut.subscription.store.verifier.AppStoreVerifier;
import com.harucut.subscription.store.verifier.PlayStoreVerifier;
import com.harucut.subscription.store.verifier.StoreVerificationException;
import com.harucut.subscription.store.verifier.VerifiedPurchase;
import com.harucut.support.FixedClockConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ReflectionUtils;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/*
 * 통합 시험(StoreSubscriptionIntegrationTest·StoreNotificationIntegrationTest)이 실제 DB 로 만들 수 없는 길만 목으로 본다 —
 * 설정이 다른 경우(푸시 토큰 미설정·BASIC 으로 잡힌 상품), 검증기 실패, 그리고 두 요청이 겹칠 때만 나는 경합 분기.
 */
@DisplayName("StoreSubscriptionService — 설정·경합 분기(단위)")
class StoreSubscriptionServiceTest {

    private static final LocalDateTime NOW = FixedClockConfig.FIXED_NOW;
    private static final Clock CLOCK = FixedClockConfig.at(NOW);
    private static final String PLUS = "harucut.plus.monthly";
    private static final Long OWNER = 5L;

    private final UserSubscriptionRepository subscriptionRepository = mock(UserSubscriptionRepository.class);
    private final StorePurchaseRepository purchaseRepository = mock(StorePurchaseRepository.class);
    private final AppStoreVerifier appStoreVerifier = mock(AppStoreVerifier.class);
    private final PlayStoreVerifier playStoreVerifier = mock(PlayStoreVerifier.class);
    private final WebhookReceiptRepository receiptRepository = mock(WebhookReceiptRepository.class);
    private final PaymentOrderRepository paymentOrderRepository = mock(PaymentOrderRepository.class);

    @Test
    @DisplayName("구글 RTDN — 푸시 토큰이 설정에 없으면 빈 토큰으로도 받지 않는다(PAY-008), 토큰이 없거나 다르면 PAY-008 — 구매를 조회하지 않는다")
    void playNotificationToken() {
        assertCode(() -> service("").playNotification("", "purchase-token", PLUS), PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        assertCode(() -> service("push-secret").playNotification(null, "purchase-token", PLUS), PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);
        assertCode(() -> service("push-secret").playNotification("push-secreT", "purchase-token", PLUS), PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID);

        then(purchaseRepository).shouldHaveNoInteractions();
        then(playStoreVerifier).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("구글 RTDN — 구매 토큰이 없는 알림(테스트 알림)과 모르는 구매 토큰은 Play 를 다시 조회하지 않고 끝낸다")
    void playNotificationWithoutKnownPurchase() {
        service("push-secret").playNotification("push-secret", null, null);
        then(purchaseRepository).shouldHaveNoInteractions();

        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("unknown"))).willReturn(Optional.empty());
        service("push-secret").playNotification("push-secret", "unknown", PLUS);

        then(playStoreVerifier).shouldHaveNoInteractions();
        then(subscriptionRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("구글 RTDN — 알림에 상품 id 가 없으면 저장된 상품 id 로 다시 조회하고, 조회가 실패하면 삼키고 아무것도 바꾸지 않는다(다음 알림이 다시 본다)")
    void playNotificationVerifierFailure() {
        StorePurchase known = purchase(OWNER, StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(10), NOW.minusDays(1));
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token")))
                .willReturn(Optional.of(known));
        given(playStoreVerifier.verify(PLUS, "purchase-token")).willThrow(new StoreVerificationException("Play 응답 없음"));

        assertThatCode(() -> service("push-secret").playNotification("push-secret", "purchase-token", null)).doesNotThrowAnyException();

        then(playStoreVerifier).should().verify(PLUS, "purchase-token");
        then(subscriptionRepository).shouldHaveNoInteractions();
        then(receiptRepository).shouldHaveNoInteractions();
        assertThat(known.getExpiresAt()).isEqualTo(NOW.plusDays(10));
    }

    @Test
    @DisplayName("구글 RTDN — 알림에 상품 id 가 있으면 그 id 로 다시 조회하고, 수신 기록 없이(알림 id 가 없다) 구매와 구독에 반영한다")
    void playNotificationApplies() {
        StorePurchase known = purchase(OWNER, StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(10), NOW.minusDays(1));
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, NOW.minusDays(20), NOW.plusDays(10), true);
        VerifiedPurchase renewed = verified(StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(40), NOW);
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token")))
                .willReturn(Optional.of(known));
        given(playStoreVerifier.verify("harucut.pro.monthly", "purchase-token")).willReturn(renewed);
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token"))).willReturn(Optional.of(known));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.PLAY_STORE)).willReturn(List.of(known));

        service("push-secret").playNotification("push-secret", "purchase-token", "harucut.pro.monthly");

        then(receiptRepository).shouldHaveNoInteractions();
        assertThat(known.getExpiresAt()).isEqualTo(NOW.plusDays(40));
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(40));
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(NOW.minusDays(20));   // 같은 출처의 연장은 시작 시각을 남긴다
    }

    @Test
    @DisplayName("알림 반영 경합 — 주인 없는 줄로 들어갔는데 그사이 앱이 등록해 주인이 생겼으면, 주인 있는 길(구독 행부터 잠금)로 한 번 다시 한다")
    void retriesOnceWhenOwnerAppears() {
        VerifiedPurchase renewed = verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(40), NOW);
        StorePurchase claimed = purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(10), NOW.minusDays(1));
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        given(appStoreVerifier.verifyNotification("signed")).willReturn(new AppStoreNotification("n-1", "DID_RENEW", null, renewed, true));
        // 첫 조회 때는 아직 주인이 없었다 → 주인 없는 길, 두 번째 조회에는 주인이 보인다
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, StorePurchase.hash("tx-1")))
                .willReturn(Optional.empty(), Optional.of(claimed));
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.of(claimed));
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(receiptRepository.recordOnce(NOW, "APP_STORE", "n-1", "DID_RENEW")).willReturn(1);
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.APP_STORE)).willReturn(List.of(claimed));

        service("push-secret").appStoreNotification("signed");

        // 주인 없는 길에서는 수신 기록을 남기지 않았다 — 다시 한 주인 있는 길에서 한 번만
        then(receiptRepository).should(times(1)).recordOnce(NOW, "APP_STORE", "n-1", "DID_RENEW");
        assertThat(claimed.getExpiresAt()).isEqualTo(NOW.plusDays(40));
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(40));
    }

    @Test
    @DisplayName("알림 반영 경합 — 두 번 모두 주인을 못 보고 들어가 주인이 생겨 있으면 실패로 끝낸다(웹훅 500 → 스토어가 재전송)")
    void givesUpAfterTwoRaces() {
        VerifiedPurchase renewed = verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(40), NOW);
        StorePurchase claimed = purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(10), NOW.minusDays(1));
        given(appStoreVerifier.verifyNotification("signed")).willReturn(new AppStoreNotification("n-1", "DID_RENEW", null, renewed, true));
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.empty());
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.of(claimed));

        assertThatThrownBy(() -> service("push-secret").appStoreNotification("signed"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("n-1");

        then(purchaseRepository).should(times(2)).findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"));
        then(receiptRepository).shouldHaveNoInteractions();
        then(subscriptionRepository).shouldHaveNoInteractions();
        assertThat(claimed.getExpiresAt()).isEqualTo(NOW.plusDays(10));
    }

    @Test
    @DisplayName("주인 없는 구매를 처음 넣을 때 — 상품이 설정에 없으면 BASIC 등급으로, 주인 없이(user_id null) 넣는다")
    void unownedInsertUsesBasicForUnknownProduct() {
        VerifiedPurchase unknownProduct = new VerifiedPurchase(StorePlatform.APP_STORE, "tx-9", "harucut.unknown", NOW.plusDays(10), true, false,
                false, StoreEnvironment.SANDBOX, null, NOW);
        StorePurchase unowned = purchase(null, StorePlatform.APP_STORE, "tx-9", NOW.plusDays(10), NOW);
        given(appStoreVerifier.verifyNotification("signed")).willReturn(new AppStoreNotification("n-9", "SUBSCRIBED", null, unknownProduct, true));
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, StorePurchase.hash("tx-9"))).willReturn(Optional.empty());
        given(purchaseRepository.insertIfAbsent(isNull(), eq("APP_STORE"), eq("tx-9"), eq(StorePurchase.hash("tx-9")), eq("harucut.unknown"),
                eq("BASIC"), eq("ACTIVE"), eq(true), eq(NOW.plusDays(10)), eq("SANDBOX"), eq(NOW), eq(NOW))).willReturn(1);
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-9"))).willReturn(Optional.of(unowned));
        given(receiptRepository.recordOnce(NOW, "APP_STORE", "n-9", "SUBSCRIBED")).willReturn(1);

        service("push-secret").appStoreNotification("signed");

        then(purchaseRepository).should().insertIfAbsent(isNull(), eq("APP_STORE"), eq("tx-9"), eq(StorePurchase.hash("tx-9")),
                eq("harucut.unknown"), eq("BASIC"), eq("ACTIVE"), eq(true), eq(NOW.plusDays(10)), eq("SANDBOX"), eq(NOW), eq(NOW));
        then(subscriptionRepository).shouldHaveNoInteractions();
        assertThat(unowned.getUserId()).isNull();
    }

    @Test
    @DisplayName("구매 등록 — 설정이 BASIC 으로 잡은 상품은 모르는 상품과 같다(SUBS-010), 구독 행을 잠그지 않는다")
    void productMappedToBasicIsUnknown() {
        given(appStoreVerifier.verifyTransaction("proof")).willReturn(
                new VerifiedPurchase(StorePlatform.APP_STORE, "tx-1", "harucut.free", NOW.plusDays(10), true, false, false,
                        StoreEnvironment.SANDBOX, null, NOW));

        assertCode(() -> service("push-secret").purchase("UserPublic01",
                new StorePurchaseDtos.PurchaseRequest(StorePlatform.APP_STORE, "harucut.free", "proof")), SubscriptionErrorCode.UNKNOWN_STORE_PRODUCT);

        then(subscriptionRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("구매 등록 — 스토어로 옮길 때 지우는 웹 갱신 주문은 잠근 뒤에도 CREATED 인 것만이다. 그사이 청구가 집었거나 사라진 주문은 건드리지 않는다")
    void pendingRenewalTakenByChargerIsNotDeleted() {
        VerifiedPurchase verified = verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW);
        StorePurchase bound = purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW);
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        PaymentOrder stillCreated = PaymentOrder.createRenewal(OWNER, PlanTier.PLUS, 3900, "renewal:1");
        PaymentOrder charging = PaymentOrder.createRenewal(OWNER, PlanTier.PLUS, 3900, "renewal:2");
        charging.markCharging();
        given(appStoreVerifier.verifyTransaction("proof")).willReturn(verified);
        given(subscriptionRepository.lockByUserPublicId("UserPublic01")).willReturn(Optional.of(subscription));
        given(purchaseRepository.insertIfAbsent(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(),
                any(), anyString(), any(), any())).willReturn(1);
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.of(bound));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.APP_STORE)).willReturn(List.of(bound));
        given(paymentOrderRepository.findIdsByUserIdAndOrderTypeAndStatus(OWNER, OrderType.RENEWAL, OrderStatus.CREATED)).willReturn(List.of(1L, 2L, 3L));
        given(paymentOrderRepository.lockById(1L)).willReturn(Optional.of(stillCreated));
        given(paymentOrderRepository.lockById(2L)).willReturn(Optional.of(charging));
        given(paymentOrderRepository.lockById(3L)).willReturn(Optional.empty());

        service("push-secret").purchase("UserPublic01", new StorePurchaseDtos.PurchaseRequest(StorePlatform.APP_STORE, PLUS, "proof"));

        then(paymentOrderRepository).should().delete(stillCreated);
        then(paymentOrderRepository).should(never()).delete(charging);
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
    }

    private StoreSubscriptionService service(String pushToken) {
        StoreProperties properties = new StoreProperties("mock", new StoreProperties.Mock(false),
                Map.of(PLUS, PlanTier.PLUS, "harucut.pro.monthly", PlanTier.PRO, "harucut.free", PlanTier.BASIC),
                new StoreProperties.Apple("com.harucut.app", "", true), new StoreProperties.Google("com.harucut.app", pushToken), 3);
        return new StoreSubscriptionService(subscriptionRepository, purchaseRepository, appStoreVerifier, playStoreVerifier, properties,
                receiptRepository, paymentOrderRepository, CLOCK, new TransactionTemplate(new NoopTransactionManager()));
    }

    private static VerifiedPurchase verified(StorePlatform platform, String storeKey, LocalDateTime expiresAt, LocalDateTime signedAt) {
        return new VerifiedPurchase(platform, storeKey, PLUS, expiresAt, true, false, false, StoreEnvironment.SANDBOX, null, signedAt);
    }

    // StorePurchase 는 INSERT IGNORE 로만 생긴다(공개 생성자가 없다) — DB 가 돌려줄 행을 직접 만든다
    private static StorePurchase purchase(Long userId, StorePlatform platform, String storeKey, LocalDateTime expiresAt, LocalDateTime lastEventAt) {
        try {
            StorePurchase purchase = ReflectionUtils.accessibleConstructor(StorePurchase.class).newInstance();
            ReflectionTestUtils.setField(purchase, "userId", userId);
            ReflectionTestUtils.setField(purchase, "platform", platform);
            ReflectionTestUtils.setField(purchase, "storeKey", storeKey);
            ReflectionTestUtils.setField(purchase, "storeKeyHash", StorePurchase.hash(storeKey));
            ReflectionTestUtils.setField(purchase, "productId", PLUS);
            ReflectionTestUtils.setField(purchase, "planTier", PlanTier.PLUS);
            ReflectionTestUtils.setField(purchase, "status", StorePurchaseStatus.ACTIVE);
            ReflectionTestUtils.setField(purchase, "autoRenew", true);
            ReflectionTestUtils.setField(purchase, "expiresAt", expiresAt);
            ReflectionTestUtils.setField(purchase, "environment", StoreEnvironment.SANDBOX);
            ReflectionTestUtils.setField(purchase, "lastVerifiedAt", lastEventAt);
            ReflectionTestUtils.setField(purchase, "lastEventAt", lastEventAt);
            return purchase;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class NoopTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @Test
    @DisplayName("구매가 등급을 주는가 — 환불·만료 상태가 아니고 기한 전일 때만(기한 정각은 아니다)")
    void grantsAt() {
        StorePurchase purchase = purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(1), NOW);

        assertThat(purchase.grantsAt(NOW)).isTrue();
        assertThat(purchase.grantsAt(NOW.plusDays(1))).isFalse();
        for (StorePurchaseStatus status : StorePurchaseStatus.values()) {
            ReflectionTestUtils.setField(purchase, "status", status);
            assertThat(purchase.grantsAt(NOW)).as(status.name())
                    .isEqualTo(status != StorePurchaseStatus.EXPIRED && status != StorePurchaseStatus.REVOKED);
        }
    }

    @Test
    @DisplayName("복원 — 다른 계정 것(SUBS-008)이 아닌 실패는 삼키지 않고 그대로 올린다")
    void restoreRethrowsOtherFailures() {
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        given(appStoreVerifier.verifyTransaction("proof")).willReturn(verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW));
        given(subscriptionRepository.lockByUserPublicId("UserPublic01")).willReturn(Optional.of(subscription));
        given(purchaseRepository.insertIfAbsent(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(),
                any(), anyString(), any(), any()))
                .willThrow(new com.harucut.common.exception.BusinessException(SubscriptionErrorCode.NO_ACTIVE_SUBSCRIPTION));

        assertCode(() -> service("push-secret").restore("UserPublic01", new StorePurchaseDtos.RestoreRequest(StorePlatform.APP_STORE,
                List.of(new StorePurchaseDtos.RestoreItem(PLUS, "proof")))), SubscriptionErrorCode.NO_ACTIVE_SUBSCRIPTION);
    }

    @Test
    @DisplayName("구글 RTDN — 주인 없는 구매면 수신 기록 없이 주인 없는 행에만 반영하고, 웹으로 구독 중인 주인의 구매가 끝났으면 구매만 갱신하고 구독은 두지 않는다")
    void playNotificationLeavesOtherSourceSubscription() {
        // 주인 없는 구매(알림 id 가 없다 → 수신 기록을 남기지 않는다)
        StorePurchase unowned = purchase(null, StorePlatform.PLAY_STORE, "token-a", NOW.plusDays(10), NOW.minusDays(1));
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("token-a"))).willReturn(Optional.of(unowned));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("token-a"))).willReturn(Optional.of(unowned));
        given(playStoreVerifier.verify(PLUS, "token-a")).willReturn(verified(StorePlatform.PLAY_STORE, "token-a", NOW.plusDays(40), NOW));

        service("push-secret").playNotification("push-secret", "token-a", PLUS);

        assertThat(unowned.getExpiresAt()).isEqualTo(NOW.plusDays(40));
        then(receiptRepository).shouldHaveNoInteractions();
        then(subscriptionRepository).shouldHaveNoInteractions();

        // 앱스토어로 구독 중인 주인의 플레이 구매가 환불됐다 — 플레이가 출처일 때만 내리므로 구독은 그대로
        StorePurchase owned = purchase(OWNER, StorePlatform.PLAY_STORE, "token-b", NOW.plusDays(10), NOW.minusDays(1));
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        subscription.activateStore(SubscriptionSource.APP_STORE, PlanTier.PRO, SubscriptionStatus.ACTIVE, NOW.minusDays(5), NOW.plusDays(25), true);
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("token-b"))).willReturn(Optional.of(owned));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("token-b"))).willReturn(Optional.of(owned));
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(playStoreVerifier.verify(PLUS, "token-b")).willReturn(new VerifiedPurchase(StorePlatform.PLAY_STORE, "token-b", PLUS, NOW.plusDays(10),
                false, true, false, StoreEnvironment.SANDBOX, null, NOW));

        service("push-secret").playNotification("push-secret", "token-b", PLUS);

        assertThat(owned.getStatus()).isEqualTo(StorePurchaseStatus.REVOKED);
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PRO);
        then(purchaseRepository).should(never()).findAllByUserIdAndPlatform(any(), any());
    }

    @Test
    @DisplayName("구매 동기화 — 이 플랫폼이 출처였고 등급을 주는 구매가 하나도 없으면 무료로 내린다, 남은 구매가 결제 재시도·자동갱신 끔이면 그 상태를 옮긴다")
    void syncFollowsBestPurchase() {
        StorePurchase refunded = purchase(OWNER, StorePlatform.PLAY_STORE, "token-c", NOW.plusDays(10), NOW.minusDays(1));
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, NOW.minusDays(5), NOW.plusDays(10), true);
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("token-c"))).willReturn(Optional.of(refunded));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("token-c"))).willReturn(Optional.of(refunded));
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.PLAY_STORE)).willReturn(List.of(refunded));
        given(playStoreVerifier.verify(PLUS, "token-c")).willReturn(
                new VerifiedPurchase(StorePlatform.PLAY_STORE, "token-c", PLUS, NOW.plusDays(10), true, false, true, StoreEnvironment.SANDBOX, null, NOW),
                new VerifiedPurchase(StorePlatform.PLAY_STORE, "token-c", PLUS, NOW.plusDays(10), false, false, false, StoreEnvironment.SANDBOX, null,
                        NOW.plusSeconds(1)),
                new VerifiedPurchase(StorePlatform.PLAY_STORE, "token-c", PLUS, NOW.plusDays(10), false, true, false, StoreEnvironment.SANDBOX, null,
                        NOW.plusSeconds(2)));

        service("push-secret").playNotification("push-secret", "token-c", PLUS);
        assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.PLUS);

        service("push-secret").playNotification("push-secret", "token-c", PLUS);
        assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(subscription.isAutoRenew()).isFalse();
        assertThat(subscription.getCurrentPeriodStart()).isEqualTo(NOW.minusDays(5));

        service("push-secret").playNotification("push-secret", "token-c", PLUS);
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(subscription.getSource()).isNull();
        assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
    }

    @Test
    @DisplayName("복원 — 유효한 구매가 하나도 없으면 아무것도 건드리지 않는다: 구독 동기화도, 웹 갱신 주문 삭제도 없다")
    void restoreWithNothingValidTouchesNothing() {
        UserSubscription subscription = com.harucut.support.SubscriptionFixtures.paid(OWNER, PlanTier.PLUS, NOW.minusDays(25), NOW.plusDays(5));
        given(subscriptionRepository.lockByUserPublicId("UserPublic01")).willReturn(Optional.of(subscription));
        given(appStoreVerifier.verifyTransaction("expired")).willReturn(verified(StorePlatform.APP_STORE, "tx-old", NOW.minusDays(1), NOW.minusDays(40)));

        service("push-secret").restore("UserPublic01", new StorePurchaseDtos.RestoreRequest(StorePlatform.APP_STORE,
                List.of(new StorePurchaseDtos.RestoreItem(PLUS, "expired"))));

        then(purchaseRepository).shouldHaveNoInteractions();
        then(paymentOrderRepository).shouldHaveNoInteractions();
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.WEB);
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(5));
    }

    @Test
    @DisplayName("복원 — 하나라도 복원했으면 구독을 스토어로 맞추고, 아직 청구하지 않은 웹 갱신 주문을 지운다")
    void restoreCancelsPendingWebRenewal() {
        StorePurchase bound = purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW);
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        PaymentOrder pending = PaymentOrder.createRenewal(OWNER, PlanTier.PLUS, 3900, "renewal:1");
        given(appStoreVerifier.verifyTransaction("proof")).willReturn(verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW));
        given(subscriptionRepository.lockByUserPublicId("UserPublic01")).willReturn(Optional.of(subscription));
        given(purchaseRepository.insertIfAbsent(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(),
                any(), anyString(), any(), any())).willReturn(1);
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.of(bound));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.APP_STORE)).willReturn(List.of(bound));
        given(paymentOrderRepository.findIdsByUserIdAndOrderTypeAndStatus(OWNER, OrderType.RENEWAL, OrderStatus.CREATED)).willReturn(List.of(1L));
        given(paymentOrderRepository.lockById(1L)).willReturn(Optional.of(pending));

        service("push-secret").restore("UserPublic01", new StorePurchaseDtos.RestoreRequest(StorePlatform.APP_STORE,
                List.of(new StorePurchaseDtos.RestoreItem(PLUS, "proof"))));

        then(paymentOrderRepository).should().delete(pending);
        assertThat(subscription.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(30));
    }

    @Test
    @DisplayName("구매 등록 — 방금 넣은 행에는 이벤트 시각 규칙을 다시 적용하지 않고, 이미 있던 행에만 적용한다")
    void appliesEventRuleOnlyToExistingRow() {
        VerifiedPurchase verified = verified(StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW);
        StorePurchase bound = org.mockito.Mockito.spy(purchase(OWNER, StorePlatform.APP_STORE, "tx-1", NOW.plusDays(30), NOW.minusDays(1)));
        given(appStoreVerifier.verifyTransaction("proof")).willReturn(verified);
        given(subscriptionRepository.lockByUserPublicId("UserPublic01")).willReturn(Optional.of(UserSubscription.createBasic(OWNER)));
        given(purchaseRepository.insertIfAbsent(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean(),
                any(), anyString(), any(), any())).willReturn(1, 0);
        given(purchaseRepository.lockByKey(StorePlatform.APP_STORE, StorePurchase.hash("tx-1"))).willReturn(Optional.of(bound));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.APP_STORE)).willReturn(List.of(bound));
        StorePurchaseDtos.PurchaseRequest request = new StorePurchaseDtos.PurchaseRequest(StorePlatform.APP_STORE, PLUS, "proof");

        service("push-secret").purchase("UserPublic01", request);
        then(bound).should(never()).applyIfNewer(any(), any(), any());

        service("push-secret").purchase("UserPublic01", request);
        then(bound).should().applyIfNewer(verified, PlanTier.PLUS, NOW);
    }

    @Test
    @DisplayName("구글 RTDN — 이미 반영한 것보다 옛 소식이면 한 번 보고 끝낸다: 다시 시도하지 않고(경합으로 치지 않는다) 구독도 그대로다")
    void oldNewsIsNotRetried() {
        StorePurchase known = purchase(OWNER, StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(10), NOW);
        UserSubscription subscription = UserSubscription.createBasic(OWNER);
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE, NOW.minusDays(20), NOW.plusDays(10), true);
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token")))
                .willReturn(Optional.of(known));
        given(playStoreVerifier.verify(PLUS, "purchase-token"))
                .willReturn(verified(StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(10), NOW.minusDays(3)));   // 같은 기간의 더 이른 서명
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token"))).willReturn(Optional.of(known));

        service("push-secret").playNotification("push-secret", "purchase-token", PLUS);

        then(subscriptionRepository).should().lockByUserId(OWNER);
        then(purchaseRepository).should(never()).findAllByUserIdAndPlatform(any(), any());
        assertThat(known.getExpiresAt()).isEqualTo(NOW.plusDays(10));
        assertThat(subscription.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(10));
    }

    @Test
    @DisplayName("구글 RTDN — 무료가 된 계정(출처는 옛 웹)의 구매 소식: 등급을 주는 구매가 조회되지 않으면 구독을 올리지도 내리지도 않는다")
    void syncWithoutGrantingPurchaseLeavesOtherSourceRow() {
        StorePurchase known = purchase(OWNER, StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(10), NOW.minusDays(1));
        UserSubscription subscription = com.harucut.support.SubscriptionFixtures.paid(OWNER, PlanTier.PLUS, NOW.minusDays(40), NOW.minusDays(10));
        subscription.expireToFree();
        SubscriptionSource sourceBefore = subscription.getSource();
        given(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token")))
                .willReturn(Optional.of(known));
        given(playStoreVerifier.verify(PLUS, "purchase-token")).willReturn(verified(StorePlatform.PLAY_STORE, "purchase-token", NOW.plusDays(40), NOW));
        given(subscriptionRepository.lockByUserId(OWNER)).willReturn(Optional.of(subscription));
        given(purchaseRepository.lockByKey(StorePlatform.PLAY_STORE, StorePurchase.hash("purchase-token"))).willReturn(Optional.of(known));
        given(purchaseRepository.findAllByUserIdAndPlatform(OWNER, StorePlatform.PLAY_STORE)).willReturn(List.of());

        service("push-secret").playNotification("push-secret", "purchase-token", PLUS);

        assertThat(known.getExpiresAt()).isEqualTo(NOW.plusDays(40));
        assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(subscription.getSource()).isEqualTo(sourceBefore);
    }
}
