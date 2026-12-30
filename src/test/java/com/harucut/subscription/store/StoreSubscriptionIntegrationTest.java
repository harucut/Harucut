package com.harucut.subscription.store;

import com.harucut.subscription.enums.SubscriptionStatus;
import org.springframework.test.util.ReflectionTestUtils;
import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.payment.entity.PaymentOrder;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.subscription.store.repository.StorePurchaseRepository;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * 스토어 구독 (ADR-0011 §2) — 목 검증기(증빙 = "mock:" + JSON)로 구매·복원·알림을 실제 보안 체인·컨트롤러·JPA 로 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@DisplayName("스토어 구독 — 통합")
class StoreSubscriptionIntegrationTest extends StoreIntegrationTestSupport {

    @Autowired private UserRepository userRepository;
    @Autowired private UserSubscriptionRepository subscriptionRepository;
    @Autowired private StorePurchaseRepository purchaseRepository;
    @Autowired private PaymentOrderRepository paymentOrderRepository;

    private User user;
    private User other;
    private final LocalDateTime later = LocalDateTime.now().plusDays(30);

    @BeforeEach
    void users() {
        user = save("store@harucut.com");
        other = save("other@harucut.com");
    }

    @Test
    @DisplayName("구매 등록: 앱스토어 PLUS 로 구독 — source·기한·자동갱신·계정 표시, 같은 구매를 다시 보내도 같은 결과(한 행)")
    void purchase() {
        String proof = proof("tx-1", PLUS, later, Map.of("accountToken", StoreAccountTokens.of(user.getPublicId())));

        MvcTestResult result = purchase(user, "APP_STORE", PLUS, proof);

        assertThat(result).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("PLUS"))
                .hasPathSatisfying("$.data.status", v -> assertThat(v).isEqualTo("ACTIVE"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("APP_STORE"))
                .hasPathSatisfying("$.data.autoRenew", v -> assertThat(v).isEqualTo(true))
                .hasPathSatisfying("$.data.storeAccountToken", v -> assertThat(v).isEqualTo(StoreAccountTokens.of(user.getPublicId())));
        assertThat(purchase(user, "APP_STORE", PLUS, proof)).hasStatusOk();
        assertThat(purchaseRepository.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getUserId()).isEqualTo(user.getId());
            assertThat(row.getStatus()).isEqualTo(StorePurchaseStatus.ACTIVE);
        });
        // 스토어 구독은 해지 API 로 끊을 수 없다 — 어디서 관리하는지 data.source
        assertThat(call(user, "/api/auth/subscriptions/cancel", "")).hasStatus(409).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-009"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("APP_STORE"));
    }

    @Test
    @DisplayName("거절: 다른 계정에 묶인 구매·다른 계정 표시 SUBS-008, 웹 구독 중 SUBS-009(data.source=WEB), 모르는 상품 SUBS-010, 만료·위조·상품 불일치 SUBS-007")
    void rejections() {
        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-2", PLUS, later, Map.of()))).hasStatusOk();
        assertCode(purchase(other, "APP_STORE", PLUS, proof("tx-2", PLUS, later, Map.of())), 409, "SUBS-008");
        assertCode(purchase(other, "APP_STORE", PLUS, proof("tx-3", PLUS, later, Map.of("accountToken", StoreAccountTokens.of(user.getPublicId())))),
                409, "SUBS-008");

        User web = save("web@harucut.com");
        UserSubscription subscription = subscriptionRepository.findByUserId(web.getId()).orElseThrow();
        subscription.activatePaid(PlanTier.PRO, LocalDateTime.now().minusDays(1), later);
        assertThat(purchase(web, "PLAY_STORE", PLUS, proof("token-1", PLUS, later, Map.of()))).hasStatus(409).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-009"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("WEB"));

        assertCode(purchase(other, "APP_STORE", "harucut.unknown", proof("tx-4", "harucut.unknown", later, Map.of())), 400, "SUBS-010");
        assertCode(purchase(other, "APP_STORE", PLUS, proof("tx-5", PLUS, LocalDateTime.now().minusDays(1), Map.of())), 400, "SUBS-007");
        assertCode(purchase(other, "APP_STORE", PLUS, "forged"), 400, "SUBS-007");
        assertCode(purchase(other, "APP_STORE", PRO, proof("tx-6", PLUS, later, Map.of())), 400, "SUBS-007");
        // 거절된 요청은 흔적이 없다
        assertThat(subscriptionRepository.findByUserId(other.getId()).orElseThrow().getPlanTier()).isEqualTo(PlanTier.BASIC);
    }

    @Test
    @DisplayName("스토어로 구독 중이면 웹 결제는 SUBS-009(data.source)")
    void sourceRules() {
        assertThat(purchase(user, "PLAY_STORE", PLUS, proof("token-2", PLUS, later, Map.of()))).hasStatusOk();
        assertThat(call(user, "/api/auth/payments/subscribe",
                "{\"planTier\":\"PRO\",\"authKey\":\"auth\",\"idempotencyKey\":\"k-store\"}")).hasStatus(409).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-009"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("PLAY_STORE"));
    }

    @Test
    @DisplayName("복원: 유효한 것 중 가장 늦게 끝나는 것으로, 없으면 그대로(200), 유효한 것이 모두 남의 것이면 SUBS-008")
    void restore() {
        assertThat(restore(user, "APP_STORE", List.of(
                Map.of("productId", PLUS, "proof", proof("tx-8", PLUS, later, Map.of())),
                Map.of("productId", PRO, "proof", proof("tx-9", PRO, later.plusDays(5), Map.of())),
                Map.of("productId", PLUS, "proof", proof("tx-10", PLUS, LocalDateTime.now().minusDays(3), Map.of())),
                Map.of("productId", PLUS, "proof", "forged")))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("PRO"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("APP_STORE"));
        assertThat(purchaseRepository.findAll()).hasSize(2);   // 만료·위조는 묶지 않는다

        assertThat(restore(other, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", proof("tx-11", PLUS,
                LocalDateTime.now().minusDays(1), Map.of()))))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("BASIC"));
        assertCode(restore(other, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", proof("tx-8", PLUS, later, Map.of())))),
                409, "SUBS-008");
    }

    @Test
    @DisplayName("웹 기간이 끝나 갱신 주문(CREATED)이 준비된 뒤 스토어로 등록하면 그 주문을 지운다 — 청구 단계가 집지 못한다")
    void storeSwitchDropsPendingWebRenewal() {
        UserSubscription subscription = subscriptionRepository.findByUserId(user.getId()).orElseThrow();
        subscription.activatePaid(PlanTier.PLUS, LocalDateTime.now().minusMonths(1), LocalDateTime.now().minusHours(1));
        PaymentOrder pending = paymentOrderRepository.save(PaymentOrder.createRenewal(user.getId(), PlanTier.PLUS, 3900, "renewal:switch:1"));
        PaymentOrder paid = PaymentOrder.createRenewal(user.getId(), PlanTier.PLUS, 3900, "renewal:switch:0");
        paid.markPaid();
        paymentOrderRepository.save(paid);

        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-40", PLUS, later, Map.of()))).hasStatusOk();

        assertThat(paymentOrderRepository.findById(pending.getId())).isEmpty();
        assertThat(paymentOrderRepository.findById(paid.getId())).isPresent();   // 끝난 주문은 그대로
    }

    private User save(String email) {
        User saved = userRepository.save(User.localUser(email, "e", email));
        subscriptionRepository.save(UserSubscription.createBasic(saved.getId()));
        return saved;
    }

    @Test
    @DisplayName("환불된 증빙은 SUBS-007 로 등록되지 않고, 결제 재시도 중인 구매는 PAST_DUE 구독으로 등록된다(등급은 유지)")
    void revokedAndBillingRetryProofs() {
        assertCode(purchase(user, "APP_STORE", PLUS, proof("tx-50", PLUS, later, Map.of("revoked", true))), 400, "SUBS-007");
        assertThat(purchaseRepository.findAll()).isEmpty();

        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-51", PLUS, later, Map.of("billingRetry", true)))).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("PLUS"))
                .hasPathSatisfying("$.data.status", v -> assertThat(v).isEqualTo("PAST_DUE"));
        assertThat(subscriptionRepository.findByUserId(user.getId()).orElseThrow().getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
    }

    @Test
    @DisplayName("복원: 설정에 없는 상품의 구매는 건너뛴다 — 묶지 않고 지금 구독 그대로 200")
    void restoreSkipsUnknownProduct() {
        assertThat(restore(user, "APP_STORE", List.of(
                Map.of("productId", "harucut.unknown", "proof", proof("tx-52", "harucut.unknown", later, Map.of())))))
                .hasStatusOk().bodyJson()
                .hasPathSatisfying("$.data.planTier", v -> assertThat(v).isEqualTo("BASIC"));
        assertThat(purchaseRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("구독 행이 없는 계정은 등록·복원 모두 404 SUBS-004 — 구매를 묶지 않는다")
    void noSubscriptionRow() {
        User bare = userRepository.save(User.localUser("bare@harucut.com", "e", "bare"));

        assertCode(purchase(bare, "APP_STORE", PLUS, proof("tx-53", PLUS, later, Map.of())), 404, "SUBS-004");
        assertCode(restore(bare, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", proof("tx-53", PLUS, later, Map.of())))), 404, "SUBS-004");
        assertThat(purchaseRepository.findAll()).isEmpty();
    }

    // 출처 열이 생기기 전(V24 이전)의 유료 행 — 운영 데이터에 남아 있는지는 확인하지 못했다. 지금 판정을 고정해 둔다
    @Test
    @DisplayName("출처가 비어 있는 옛 유료 구독은 웹 결제로 본다 — 스토어 등록·복원은 SUBS-009(data.source=WEB)")
    void legacyPaidRowWithoutSourceCountsAsWeb() {
        UserSubscription legacy = subscriptionRepository.findByUserId(user.getId()).orElseThrow();
        legacy.activatePaid(PlanTier.PLUS, LocalDateTime.now().minusDays(1), later);
        ReflectionTestUtils.setField(legacy, "source", null);
        subscriptionRepository.saveAndFlush(legacy);

        assertThat(purchase(user, "APP_STORE", PLUS, proof("tx-54", PLUS, later, Map.of()))).hasStatus(409).bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("SUBS-009"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("WEB"));
        assertCode(restore(user, "APP_STORE", List.of(Map.of("productId", PLUS, "proof", proof("tx-54", PLUS, later, Map.of())))), 409, "SUBS-009");
        assertThat(purchaseRepository.findAll()).isEmpty();
    }
}
