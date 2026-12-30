package com.harucut.subscription.store;

import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.subscription.store.entity.StorePurchase;
import com.harucut.common.exception.BusinessException;
import com.harucut.payment.enums.OrderStatus;
import com.harucut.payment.gateway.PgProvider;
import com.harucut.payment.gateway.dto.BillingKeyResult;
import com.harucut.payment.gateway.dto.PaymentResult;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.service.PaymentTransactionService;
import com.harucut.subscription.exception.SubscriptionErrorCode;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.subscription.store.repository.StorePurchaseRepository;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * 스토어 알림 (ADR-0011 §2) — 웹훅은 바깥 트랜잭션 없이 오고, 반영 트랜잭션은 구독 행 잠금으로 시작한다. 그래서 이 클래스는
 * 테스트 트랜잭션을 두지 않는다(요청마다 커밋) — 끝나면 만든 행을 지운다. 증빙은 목 검증기 형식("mock:" + JSON).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("스토어 알림 — 통합(요청마다 커밋)")
class StoreNotificationIntegrationTest extends StoreIntegrationTestSupport {

    @Autowired private UserRepository userRepository;
    @Autowired private UserSubscriptionRepository subscriptionRepository;
    @Autowired private StorePurchaseRepository purchaseRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PaymentTransactionService paymentTransactionService;
    @Autowired private PaymentOrderRepository paymentOrderRepository;

    private final List<Long> users = new ArrayList<>();
    private User user;
    // DB 왕복에서 마이크로초가 잘리지 않게
    private final LocalDateTime later = LocalDateTime.now().plusDays(30).truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void user() {
        user = save("notify-" + System.nanoTime() + "@harucut.com");
    }

    @AfterEach
    void cleanUp() {
        users.forEach(id -> {
            jdbcTemplate.update("delete from payment where payment_order_id in (select payment_order_id from payment_order where user_id = ?)", id);
            jdbcTemplate.update("delete from payment_order where user_id = ?", id);
            jdbcTemplate.update("delete from billing_key where user_id = ?", id);
            jdbcTemplate.update("delete from store_purchase where user_id = ?", id);
            jdbcTemplate.update("delete from user_subscription where user_id = ?", id);
            jdbcTemplate.update("delete from users where user_id = ?", id);
        });
        jdbcTemplate.update("delete from store_purchase where user_id is null");   // 등록 전에 알림이 남긴 주인 없는 행
        jdbcTemplate.update("delete from webhook_receipt where provider in ('APP_STORE', 'PLAY_STORE')");
    }

    @Test
    @DisplayName("앱스토어 알림: 자동갱신 끔 → CANCELED, 갱신 → 기한 연장, 늦게 온 옛 알림은 기한을 되돌리지 않음, 같은 알림은 한 번, 환불 → BASIC")
    void appStoreNotifications() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-12", PLUS, later, Map.of()))).hasStatusOk();

        notify("n-1", "DID_CHANGE_RENEWAL_STATUS", transaction("tx-12", later, Map.of("autoRenew", false)));
        UserSubscription canceled = subscription(user);
        assertThat(canceled.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(canceled.isAutoRenew()).isFalse();

        LocalDateTime renewed = later.plusMonths(1);
        notify("n-2", "DID_RENEW", transaction("tx-12", renewed, Map.of()));
        assertThat(subscription(user).getCurrentPeriodEnd()).isEqualTo(renewed);
        assertThat(subscription(user).getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        notify("n-3", "DID_RENEW", transaction("tx-12", later, Map.of()));   // 옛 알림
        assertThat(subscription(user).getCurrentPeriodEnd()).isEqualTo(renewed);

        notify("n-4", "REFUND", transaction("tx-12", renewed, Map.of("revoked", true)));
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(subscription(user).getSource()).isNull();
        notify("n-2", "DID_RENEW", transaction("tx-12", renewed.plusMonths(1), Map.of()));   // 재전송 — 이미 처리
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
        // 등록되지 않은 구매의 알림은 건너뛴다
        notify("n-5", "SUBSCRIBED", transaction("tx-unknown", later, Map.of()));
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).hasSize(1);
        assertThat(postWebhook("/api/payments/webhooks/app-store", "{\"signedPayload\":\"forged\"}")).hasStatus(400);
    }

    @Test
    @DisplayName("앱스토어 알림: 그 사이 웹으로 옮긴 계정은 구독을 건드리지 않고 구매만 갱신한다")
    void notificationAfterMovingToWeb() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-13", PLUS, later, Map.of()))).hasStatusOk();
        UserSubscription subscription = subscription(user);
        subscription.expireToFree();
        subscription.activatePaid(PlanTier.PRO, LocalDateTime.now(), later.plusDays(3));
        subscriptionRepository.save(subscription);

        notify("n-6", "DID_RENEW", transaction("tx-13", later.plusMonths(1), Map.of()));

        assertThat(subscription(user).getSource()).isEqualTo(SubscriptionSource.WEB);
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PRO);
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getExpiresAt()).isEqualTo(later.plusMonths(1)));
    }

    @Test
    @DisplayName("구글 RTDN: 푸시 토큰이 맞아야 하고(아니면 PAY-008), 알림이 오면 Play 로 다시 조회한 상태를 반영한다")
    void googlePlayNotifications() {
        // 구글은 purchaseToken 자체가 구매의 열쇠다 — 목 증빙에 storeKey 를 싣지 않아야 알림의 토큰으로 그 구매를 찾는다.
        // 서명 시각도 싣지 않는다: 목 검증기가 「다시 조회한 지금」으로 채우므로 재조회가 반영되면 마지막 이벤트 시각이 뒤로 간다
        String token = playToken(PLUS, later);
        assertThat(purchase(user, "PLAY_STORE", PLUS, token)).hasStatusOk();
        LocalDateTime registeredAt = playPurchase(token).getLastEventAt();

        assertCode(postWebhook("/api/payments/webhooks/google-play?token=wrong", rtdn(token)), 400, "PAY-008");
        assertCode(postWebhook("/api/payments/webhooks/google-play", rtdn(token)), 400, "PAY-008");
        assertThat(playPurchase(token).getLastEventAt()).isEqualTo(registeredAt);

        assertThat(postWebhook("/api/payments/webhooks/google-play?token=test-push-token", rtdn(token))).hasStatusOk();
        assertThat(playPurchase(token).getLastEventAt()).isAfter(registeredAt);
        assertThat(subscription(user).getSource()).isEqualTo(SubscriptionSource.PLAY_STORE);
        assertThat(subscription(user).getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(subscription(user).getCurrentPeriodEnd()).isEqualTo(later);
        // 모르는 토큰은 건너뛴다
        assertThat(postWebhook("/api/payments/webhooks/google-play?token=test-push-token", rtdn("mock:{}"))).hasStatusOk();
        assertThat(jdbcTemplate.queryForObject("select count(*) from webhook_receipt where provider = 'PLAY_STORE'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("구글 RTDN: 환불(voidedPurchaseNotification)도 그 토큰으로 다시 조회한다, 다른 패키지·구매 토큰 없는 알림은 200 으로 받고 아무것도 바꾸지 않는다")
    void googlePlayNotificationShapes() {
        String token = playToken(PLUS, later);
        assertThat(purchase(user, "PLAY_STORE", PLUS, token)).hasStatusOk();
        LocalDateTime registeredAt = playPurchase(token).getLastEventAt();
        String uri = "/api/payments/webhooks/google-play?token=test-push-token";

        assertThat(postWebhook(uri, rtdnData(Map.of("packageName", "com.other.app",
                "subscriptionNotification", Map.of("purchaseToken", token, "subscriptionId", PLUS))))).hasStatusOk();
        assertThat(postWebhook(uri, rtdnData(Map.of("packageName", "com.harucut.app", "testNotification", Map.of("version", "1.0"))))).hasStatusOk();
        assertThat(playPurchase(token).getLastEventAt()).isEqualTo(registeredAt);
        // 다른 패키지 알림도 푸시 토큰은 확인한다
        assertCode(postWebhook("/api/payments/webhooks/google-play?token=wrong", rtdnData(Map.of("packageName", "com.other.app"))), 400, "PAY-008");

        // 패키지 이름이 없는 알림은 그대로 처리한다 — 상품 id 가 없으면 저장된 상품으로 다시 조회한다
        assertThat(postWebhook(uri, rtdnData(Map.of("voidedPurchaseNotification", Map.of("purchaseToken", token))))).hasStatusOk();
        assertThat(playPurchase(token).getLastEventAt()).isAfter(registeredAt);
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PLUS);
    }

    @Test
    @DisplayName("웹훅 본문이 JSON 이 아니거나 RTDN data 가 base64·JSON 이 아니면 400 PAY-008")
    void unreadableWebhookBodies() {
        assertCode(postWebhook("/api/payments/webhooks/app-store", "not json"), 400, "PAY-008");
        assertCode(postWebhook("/api/payments/webhooks/google-play?token=test-push-token", "not json"), 400, "PAY-008");
        assertCode(postWebhook("/api/payments/webhooks/google-play?token=test-push-token",
                "{\"message\":{\"data\":\"***not-base64***\"}}"), 400, "PAY-008");
        assertCode(postWebhook("/api/payments/webhooks/google-play?token=test-push-token",
                "{\"message\":{\"data\":\"" + Base64.getEncoder().encodeToString("{broken".getBytes()) + "\"}}"), 400, "PAY-008");
        // signedPayload 가 없는 앱스토어 본문도 서명 실패다
        assertCode(postWebhook("/api/payments/webhooks/app-store", "{}"), 400, "PAY-008");
    }

    @Test
    @DisplayName("앱스토어 알림: 거래가 없는 알림(TEST 등)은 수신 기록만 한 번 남기고 200 — 재전송해도 한 행")
    void notificationWithoutTransaction() {
        String body = objectMapper.writeValueAsString(Map.of("signedPayload",
                "mock:" + objectMapper.writeValueAsString(Map.of("notificationId", "n-90", "type", "TEST"))));

        assertThat(postWebhook("/api/payments/webhooks/app-store", body)).hasStatusOk();
        assertThat(postWebhook("/api/payments/webhooks/app-store", body)).hasStatusOk();

        assertThat(jdbcTemplate.queryForList("select event_type from webhook_receipt where provider = 'APP_STORE' and webhook_id = 'n-90'",
                String.class)).containsExactly("TEST");
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
    }

    @Test
    @DisplayName("등록 전 구매의 알림: 같은 알림 재전송은 한 번만 반영하고, 새 알림은 주인 없는 행에 이벤트 시각 규칙으로 반영한다 — 구독은 누구 것도 바꾸지 않는다")
    void unownedPurchaseNotifications() {
        Map<String, Object> first = transaction("tx-91", later, Map.of());
        notify("n-91", "SUBSCRIBED", first);
        notify("n-91", "SUBSCRIBED", transaction("tx-91", later.plusMonths(2), Map.of()));   // 같은 알림 id 의 재전송 — 내용이 달라도 버린다
        assertThat(unowned("tx-91").getExpiresAt()).isEqualTo(later);

        notify("n-92", "DID_RENEW", transaction("tx-91", later.plusMonths(1), Map.of()));
        assertThat(unowned("tx-91").getExpiresAt()).isEqualTo(later.plusMonths(1));
        assertThat(unowned("tx-91").getUserId()).isNull();
        assertThat(jdbcTemplate.queryForObject("select count(*) from webhook_receipt where provider = 'APP_STORE' and webhook_id in ('n-91', 'n-92')",
                Integer.class)).isEqualTo(2);
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
    }

    @Test
    @DisplayName("만료 배치가 무료로 내린 뒤: 늦게 온 갱신 알림은 유효한 구매로 다시 올리고, 환불 알림은 무료를 그대로 둔다")
    void notificationsAfterExpiredToFree() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-93", PLUS, later, Map.of()))).hasStatusOk();
        UserSubscription expired = subscription(user);
        expired.expireToFree();
        subscriptionRepository.save(expired);

        notify("n-93", "DID_RENEW", transaction("tx-93", later.plusMonths(1), Map.of()));
        UserSubscription restored = subscription(user);
        assertThat(restored.getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(restored.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(restored.getCurrentPeriodEnd()).isEqualTo(later.plusMonths(1));

        restored.expireToFree();
        subscriptionRepository.save(restored);
        notify("n-94", "REFUND", transaction("tx-93", later.plusMonths(1), Map.of("revoked", true)));
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(subscription(user).getSource()).isNull();
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.REVOKED));
    }

    @Test
    @DisplayName("환불(REVOKED)·자동갱신 끔(CANCELED)으로 기록된 구매의 옛 증빙을 다시 내도 되돌리지 못한다 — 등록 SUBS-007, 복원은 건너뜀, 더 늦게 끝나는 새 갱신 증빙만 반영")
    void staleProofCannotRevertStoredState() {
        String proof = proof("tx-20", PLUS, later, Map.of());
        assertThat(purchase(user, "APP_STORE", PLUS, proof)).hasStatusOk();
        notify("n-20", "DID_CHANGE_RENEWAL_STATUS", transaction("tx-20", later, Map.of("autoRenew", false)));
        assertThat(purchase(user, "APP_STORE", PLUS, proof)).hasStatusOk();   // 같은 기한의 옛 증빙 — 저장 상태 유지
        assertThat(subscription(user).getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(subscription(user).isAutoRenew()).isFalse();

        notify("n-21", "REFUND", transaction("tx-20", later, Map.of("revoked", true)));
        assertThat(purchase(user, "APP_STORE", PLUS, proof)).hasStatus(400).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-007"));
        assertThat(restore(user, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", proof)))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("BASIC"));
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.REVOKED));

        // 환불 뒤 같은 원거래로 다시 구독(더 늦게 끝나는 새 거래) — 반영된다
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-20", PLUS, later.plusMonths(1), Map.of()))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("PLUS"));
    }

    @Test
    @DisplayName("저장 PRO 구매에 늦게 온 옛 PLUS 알림 — 상품·기한을 남기면 등급도 PRO 를 남긴다")
    void staleNotificationKeepsStoredTier() {
        assertThat(purchase(user, "APP_STORE", PRO, proof("tx-21", PRO, later, Map.of()))).hasStatusOk();

        notify("n-22", "DID_RENEW", transaction("tx-21", later.minusDays(10), Map.of(), PLUS));

        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> {
                    assertThat(row.getProductId()).isEqualTo(PRO);
                    assertThat(row.getPlanTier()).isEqualTo(PlanTier.PRO);
                });
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PRO);
    }

    @Test
    @DisplayName("환불 알림을 먼저 처리한 뒤 처리 순서가 뒤바뀐 옛 갱신 알림(같은 기한·더 이른 기한)은 환불을 되돌리지 못한다 — 애플의 환불 취소(REFUND_REVERSED)·더 늦게 끝나는 새 거래만 푼다")
    void staleRenewalAfterRefundKeepsRevoked() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-30", PLUS, later, Map.of()))).hasStatusOk();
        String beforeRefund = LocalDateTime.now().toString();   // 이 시각에 서명됐지만 늦게 도착하는 옛 갱신 알림
        notify("n-30", "REFUND", transaction("tx-30", later, Map.of("revoked", true)));

        notify("n-31", "DID_RENEW", transaction("tx-30", later, Map.of("signedAt", beforeRefund)));
        notify("n-32", "DID_RENEW", transaction("tx-30", later.minusDays(5), Map.of("signedAt", beforeRefund)));
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.REVOKED));

        // 환불 뒤에 서명된 소식(환불 취소)은 반영된다
        notify("n-33", "REFUND_REVERSED", transaction("tx-30", later, Map.of()));
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PLUS);
    }

    @Test
    @DisplayName("다음 기간 갱신이 저장된 뒤 이전 기간 거래의 환불 알림 — 지금 기간은 그대로 유지")
    void refundOfEarlierPeriodKeepsCurrent() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-50", PLUS, later, Map.of()))).hasStatusOk();
        LocalDateTime next = later.plusMonths(1);
        notify("n-50", "DID_RENEW", transaction("tx-50", next, Map.of()));

        notify("n-51", "REFUND", transaction("tx-50", later, Map.of("revoked", true)));   // 이전 기간 거래

        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(subscription(user).getCurrentPeriodEnd()).isEqualTo(next);
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.ACTIVE));
        // 지금 기간의 환불은 그대로 반영
        notify("n-52", "REFUND", transaction("tx-50", next, Map.of("revoked", true)));
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
    }

    @Test
    @DisplayName("첫 웹 결제 — 출처 검사 뒤 스토어로 등록됐으면 주문을 만들지 않고 SUBS-009, 주문을 만든 뒤 등록됐으면 청구 성공해도 스토어 구독을 웹으로 덮지 않는다")
    void initialWebChargeVersusStore() {
        // 1) 주문 만들기 전에 스토어 등록
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-60", PLUS, later, Map.of()))).hasStatusOk();
        assertThatThrownBy(() -> paymentTransactionService.createInitialOrder(user.getId(), PlanTier.PRO, 9900, "init-60",
                PgProvider.MOCK, BillingKeyResult.success("bk-60", "1234-****")))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(SubscriptionErrorCode.SUBSCRIBED_ELSEWHERE);
                    assertThat(e.getData()).isEqualTo(Map.of("source", SubscriptionSource.APP_STORE));
                });
        assertThat(paymentOrderRepository.findByIdempotencyKey("init-60")).isEmpty();

        // 2) 주문을 만든 뒤(청구 중) 스토어 등록 — 주문은 지워지지 않고, 청구 성공은 기록만 하고 스토어 구독 유지
        User other = save("notify-init-" + System.nanoTime() + "@harucut.com");
        PaymentTransactionService.CreatedOrder created = paymentTransactionService.createInitialOrder(other.getId(), PlanTier.PRO, 9900,
                "init-61", PgProvider.MOCK, BillingKeyResult.success("bk-61", "1234-****"));
        assertThat(paymentOrderRepository.findById(created.orderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.IN_PROGRESS);
        assertThat(purchase(other, "APP_STORE", PLUS, proof("tx-61", PLUS, later, Map.of()))).hasStatusOk();
        assertThat(paymentOrderRepository.findById(created.orderId())).isPresent();

        PaymentTransactionService.ChargeApplyResult applied = paymentTransactionService.applyInitialChargeResult(other.getId(),
                created.orderId(), PaymentResult.success("pg-61", LocalDateTime.now()), LocalDateTime.now());

        assertThat(applied.supersededBy()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(paymentOrderRepository.findById(created.orderId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(subscription(other).getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(subscription(other).getPlanTier()).isEqualTo(PlanTier.PLUS);
    }

    @Test
    @DisplayName("앱이 등록하기 전에 온 환불 — 주인 없는 행으로 남고, 그보다 먼저 서명된 원래 증빙으로 등록하면 SUBS-007·복원은 건너뜀, 더 나중의 새 거래만 열린다")
    void refundBeforeRegistration() {
        String original = proof("tx-70", PLUS, later, Map.of());   // 환불 전에 서명된 원래 증빙
        notify("n-70", "REFUND", transaction("tx-70", later, Map.of("revoked", true)));
        assertThat(purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, com.harucut.subscription.store.entity.StorePurchase.hash("tx-70")))
                .hasValueSatisfying(row -> {
                    assertThat(row.getUserId()).isNull();
                    assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.REVOKED);
                });

        assertThat(purchase(user, "APP_STORE", PLUS, original)).hasStatus(400).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-007"));
        assertThat(restore(user, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", original)))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("BASIC"));

        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-70", PLUS, later.plusMonths(1), Map.of()))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("PLUS"));
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.ACTIVE));
    }

    @Test
    @DisplayName("자동갱신 끔(나중 서명) 뒤에 늦게 온 옛 갱신 알림(먼저 서명, 같은 기한)은 갱신 설정을 되돌리지 못한다")
    void staleRenewalCannotReenableAutoRenew() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-71", PLUS, later, Map.of()))).hasStatusOk();
        String older = LocalDateTime.now().toString();
        notify("n-71", "DID_CHANGE_RENEWAL_STATUS", transaction("tx-71", later, Map.of("autoRenew", false)));

        notify("n-72", "DID_RENEW", transaction("tx-71", later, Map.of("autoRenew", true, "signedAt", older)));

        assertThat(subscription(user).getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(subscription(user).isAutoRenew()).isFalse();
    }

    @Test
    @DisplayName("다음 기간 갱신(먼저 서명)이 늦고 이전 기간 환불(나중 서명)이 먼저 와도 — 기간 먼저: 늦게 끝나는 거래는 서명 시각과 상관없이 새 기간으로 반영")
    void laterPeriodWinsRegardlessOfSignedOrder() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-80", PLUS, later, Map.of()))).hasStatusOk();
        LocalDateTime next = later.plusMonths(1);
        String renewalSigned = LocalDateTime.now().toString();   // 다음 기간 갱신 — 먼저 서명됐지만 늦게 도착한다

        notify("n-80", "REFUND", transaction("tx-80", later, Map.of("revoked", true)));            // 이전(지금 저장된) 기간 환불, 나중 서명
        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.BASIC);
        notify("n-81", "DID_RENEW", transaction("tx-80", next, Map.of("signedAt", renewalSigned)));

        assertThat(subscription(user).getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(subscription(user).getCurrentPeriodEnd()).isEqualTo(next);
        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.ACTIVE));
    }

    @Test
    @DisplayName("탈퇴로 구독 행이 없는 주인의 구매 알림 — 구매 상태와 수신 기록만 남기고 200(재전송도 같은 실패를 되풀이하지 않음)")
    void notificationForDeletedOwner() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-81", PLUS, later, Map.of()))).hasStatusOk();
        jdbcTemplate.update("delete from user_subscription where user_id = ?", user.getId());

        notify("n-82", "DID_CHANGE_RENEWAL_STATUS", transaction("tx-81", later, Map.of("autoRenew", false)));
        notify("n-82", "DID_CHANGE_RENEWAL_STATUS", transaction("tx-81", later, Map.of("autoRenew", false)));   // 재전송

        assertThat(purchaseRepository.findAllByUserIdAndPlatform(user.getId(), StorePlatform.APP_STORE)).singleElement()
                .satisfies(row -> {
                    assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.CANCELED);
                    assertThat(row.isAutoRenew()).isFalse();
                });
    }

    private Map<String, Object> transaction(String storeKey, LocalDateTime expiresAt, Map<String, Object> extra) {
        return transaction(storeKey, expiresAt, extra, PLUS);
    }

    private void notify(String id, String type, Map<String, Object> transaction) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notificationId", id);
        payload.put("type", type);
        payload.put("transaction", transaction);
        if (transaction.containsKey("autoRenew")) {
            payload.put("autoRenew", transaction.get("autoRenew"));
        }
        String body = objectMapper.writeValueAsString(Map.of("signedPayload", "mock:" + objectMapper.writeValueAsString(payload)));
        assertThat(postWebhook("/api/payments/webhooks/app-store", body)).hasStatusOk();
    }

    private String rtdn(String purchaseToken) {
        return rtdnData(Map.of("packageName", "com.harucut.app",
                "subscriptionNotification", Map.of("notificationType", 2, "purchaseToken", purchaseToken, "subscriptionId", PLUS)));
    }

    // Pub/Sub 푸시 봉투 — message.data 가 base64 로 싼 RTDN JSON
    private String rtdnData(Map<String, Object> data) {
        return objectMapper.writeValueAsString(Map.of("message", Map.of("data",
                Base64.getEncoder().encodeToString(objectMapper.writeValueAsString(data).getBytes()), "messageId", "m-1")));
    }

    // 구글 구매 토큰 — storeKey·signedAt 이 없는 목 증빙(토큰 문자열이 열쇠, 서명 시각은 조회한 지금)
    private String playToken(String productId, LocalDateTime expiresAt) {
        return "mock:" + objectMapper.writeValueAsString(Map.of("productId", productId, "expiresAt", expiresAt.toString()));
    }

    private StorePurchase playPurchase(String token) {
        return purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.PLAY_STORE, StorePurchase.hash(token)).orElseThrow();
    }

    private StorePurchase unowned(String storeKey) {
        return purchaseRepository.findByPlatformAndStoreKeyHash(StorePlatform.APP_STORE, StorePurchase.hash(storeKey)).orElseThrow();
    }

    private MvcTestResult postWebhook(String uri, String body) {
        return mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(body).exchange();
    }

    private UserSubscription subscription(User who) {
        return subscriptionRepository.findByUserId(who.getId()).orElseThrow();
    }

    private User save(String email) {
        User saved = userRepository.save(User.localUser(email, "e", "알림"));
        subscriptionRepository.save(UserSubscription.createBasic(saved.getId()));
        users.add(saved.getId());
        return saved;
    }
}
