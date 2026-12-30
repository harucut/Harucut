package com.harucut.payment.service;

import com.harucut.payment.entity.BillingKey;
import com.harucut.payment.entity.Payment;
import com.harucut.payment.entity.PaymentOrder;
import com.harucut.payment.enums.BillingKeyStatus;
import com.harucut.payment.enums.OrderStatus;
import com.harucut.payment.enums.OrderType;
import com.harucut.payment.enums.PaymentStatus;
import com.harucut.payment.exception.PaymentErrorCode;
import com.harucut.payment.gateway.PgProvider;
import com.harucut.payment.gateway.dto.BillingKeyResult;
import com.harucut.payment.gateway.dto.PaymentResult;
import com.harucut.payment.repository.BillingKeyRepository;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.repository.PaymentRepository;
import com.harucut.payment.service.PaymentTransactionService.ChargeApplyResult;
import com.harucut.payment.service.PaymentTransactionService.CreatedOrder;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.exception.SubscriptionErrorCode;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.support.FixedClockConfig;
import com.harucut.support.PaymentFixtures;
import com.harucut.support.SubscriptionFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/*
 * 통합 시험(PaymentSubscribeFlowTest)이 만들지 못하는 길 — 구독 행이 없는 계정, PG 가 승인 시각을 주지 않은 응답,
 * 주문 생성·청구 사이에 스토어로 구독한 경우.
 */
@DisplayName("PaymentTransactionService — 단위")
class PaymentTransactionServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long ORDER_ID = 10L;
    private static final LocalDateTime NOW = FixedClockConfig.FIXED_NOW;

    private final BillingKeyRepository billingKeyRepository = mock(BillingKeyRepository.class);
    private final PaymentOrderRepository paymentOrderRepository = mock(PaymentOrderRepository.class);
    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final UserSubscriptionRepository userSubscriptionRepository = mock(UserSubscriptionRepository.class);
    private final PaymentTransactionService service = new PaymentTransactionService(billingKeyRepository, paymentOrderRepository,
            paymentRepository, userSubscriptionRepository, FixedClockConfig.at(NOW));

    @Test
    @DisplayName("주문 만들기: 옛 활성 빌링키를 해제하고 새 키를 넣는다, 주문은 처음부터 「청구 중」으로 저장한다")
    void createInitialOrder() {
        BillingKey old = PaymentFixtures.billingKey(USER_ID, "bk-old");
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.of(UserSubscription.createBasic(USER_ID)));
        given(billingKeyRepository.findAllByUserIdAndStatus(USER_ID, BillingKeyStatus.ACTIVE)).willReturn(List.of(old));

        CreatedOrder created = service.createInitialOrder(USER_ID, PlanTier.PLUS, 3900, "idem-1", PgProvider.MOCK,
                BillingKeyResult.success("bk-new", "**** 1234"));

        assertThat(old.getStatus()).isEqualTo(BillingKeyStatus.DELETED);
        ArgumentCaptor<BillingKey> key = ArgumentCaptor.forClass(BillingKey.class);
        then(billingKeyRepository).should().save(key.capture());
        assertThat(key.getValue().getBillingKeyValue()).isEqualTo("bk-new");
        assertThat(key.getValue().getUserId()).isEqualTo(USER_ID);
        ArgumentCaptor<PaymentOrder> order = ArgumentCaptor.forClass(PaymentOrder.class);
        then(paymentOrderRepository).should().save(order.capture());
        assertThat(order.getValue().getStatus()).isEqualTo(OrderStatus.IN_PROGRESS);
        assertThat(order.getValue().getAmount()).isEqualTo(3900);
        assertThat(order.getValue().getTargetTier()).isEqualTo(PlanTier.PLUS);
        assertThat(created.orderPublicId()).isEqualTo(order.getValue().getPublicId());
        assertThat(created.billingKeyValue()).isEqualTo("bk-new");
    }

    @Test
    @DisplayName("주문 만들기: 그사이 스토어로 구독했으면 SUBS-009 — 빌링키도 주문도 만들지 않는다. 구독 행이 없는 계정은 기본 행을 만들어 줄을 세우고 진행한다")
    void createInitialOrderWhenSubscribedByStore() {
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.of(store()));

        assertCode(() -> service.createInitialOrder(USER_ID, PlanTier.PLUS, 3900, "idem-1", PgProvider.MOCK,
                BillingKeyResult.success("bk-new", "**** 1234")), SubscriptionErrorCode.SUBSCRIBED_ELSEWHERE);
        then(billingKeyRepository).shouldHaveNoInteractions();
        then(paymentOrderRepository).shouldHaveNoInteractions();

        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.empty());
        given(userSubscriptionRepository.saveAndFlush(any(UserSubscription.class))).willAnswer(invocation -> invocation.getArgument(0));
        given(billingKeyRepository.findAllByUserIdAndStatus(USER_ID, BillingKeyStatus.ACTIVE)).willReturn(List.of());
        service.createInitialOrder(USER_ID, PlanTier.PLUS, 3900, "idem-1", PgProvider.MOCK, BillingKeyResult.success("bk-new", "**** 1234"));
        then(paymentOrderRepository).should().save(any(PaymentOrder.class));
    }

    @Test
    @DisplayName("주문 만들기: 다른 멱등키의 첫 결제가 그사이 끝났으면 PAY-003, 아직 청구 중이면 PAY-006 — 빌링키도 주문도 만들지 않는다")
    void createInitialOrderSerializesDifferentKeys() {
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(
                Optional.of(SubscriptionFixtures.paid(USER_ID, PlanTier.PLUS, NOW, NOW.plusMonths(1))),
                Optional.of(UserSubscription.createBasic(USER_ID)));
        given(paymentOrderRepository.existsByUserIdAndOrderTypeAndStatusIn(USER_ID, OrderType.INITIAL,
                List.of(OrderStatus.CREATED, OrderStatus.IN_PROGRESS))).willReturn(true);

        for (PaymentErrorCode expected : List.of(PaymentErrorCode.ALREADY_SUBSCRIBED, PaymentErrorCode.DUPLICATE_PAYMENT)) {
            assertCode(() -> service.createInitialOrder(USER_ID, PlanTier.PLUS, 3900, "idem-2", PgProvider.MOCK,
                    BillingKeyResult.success("bk-new", "**** 1234")), expected);
        }
        then(billingKeyRepository).shouldHaveNoInteractions();
        then(paymentOrderRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("결과 반영 성공: 구독 행이 없으면 만들어서 한 달 활성화한다 — PG 가 승인 시각을 주지 않으면 반영 시각을 쓴다")
    void appliesSuccessWithoutSubscriptionRow() {
        PaymentOrder order = PaymentOrder.createInitial(USER_ID, PlanTier.PRO, 9900, "idem-1");
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.empty());
        given(paymentOrderRepository.lockById(ORDER_ID)).willReturn(Optional.of(order));
        given(userSubscriptionRepository.save(any(UserSubscription.class))).willAnswer(invocation -> invocation.getArgument(0));

        ChargeApplyResult applied = service.applyInitialChargeResult(USER_ID, ORDER_ID, PaymentResult.success("tx-1", null), NOW);

        assertThat(applied.success()).isTrue();
        assertThat(applied.supersededBy()).isNull();
        assertThat(applied.subscription().getUserId()).isEqualTo(USER_ID);
        assertThat(applied.subscription().getPlanTier()).isEqualTo(PlanTier.PRO);
        assertThat(applied.subscription().getSource()).isEqualTo(SubscriptionSource.WEB);
        assertThat(applied.subscription().getCurrentPeriodStart()).isEqualTo(NOW);
        assertThat(applied.subscription().getCurrentPeriodEnd()).isEqualTo(NOW.plusMonths(1));
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        Payment payment = savedPayment();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(payment.getApprovedAt()).isEqualTo(NOW);
        assertThat(payment.getPgTransactionId()).isEqualTo("tx-1");
        assertThat(payment.getAmount()).isEqualTo(9900);
    }

    @Test
    @DisplayName("결과 반영 성공: 있는 구독 행을 활성화하고(새로 만들지 않는다) PG 가 준 승인 시각을 남긴다")
    void appliesSuccessOnExistingRow() {
        PaymentOrder order = PaymentOrder.createInitial(USER_ID, PlanTier.PLUS, 3900, "idem-1");
        UserSubscription basic = UserSubscription.createBasic(USER_ID);
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.of(basic));
        given(paymentOrderRepository.lockById(ORDER_ID)).willReturn(Optional.of(order));

        ChargeApplyResult applied = service.applyInitialChargeResult(USER_ID, ORDER_ID, PaymentResult.success("tx-1", NOW.minusSeconds(3)), NOW);

        assertThat(applied.subscription()).isSameAs(basic);
        assertThat(basic.getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(basic.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(savedPayment().getApprovedAt()).isEqualTo(NOW.minusSeconds(3));
        then(userSubscriptionRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("결과 반영: 청구하는 사이 스토어로 구독했으면 결제는 APPROVED·주문은 PAID 로 남기고 구독은 스토어 그대로 — supersededBy 로 알린다")
    void supersededByStore() {
        PaymentOrder order = PaymentOrder.createInitial(USER_ID, PlanTier.PRO, 9900, "idem-1");
        UserSubscription store = store();
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.of(store));
        given(paymentOrderRepository.lockById(ORDER_ID)).willReturn(Optional.of(order));

        ChargeApplyResult applied = service.applyInitialChargeResult(USER_ID, ORDER_ID, PaymentResult.success("tx-1", NOW), NOW);

        assertThat(applied.success()).isTrue();
        assertThat(applied.supersededBy()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(store.getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(store.getSource()).isEqualTo(SubscriptionSource.APP_STORE);
        assertThat(store.getCurrentPeriodEnd()).isEqualTo(NOW.plusDays(20));
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(savedPayment().getStatus()).isEqualTo(PaymentStatus.APPROVED);
    }

    @Test
    @DisplayName("결과 반영 실패: 결제 FAILED(코드·문구)·주문 FAILED 를 남기고 구독은 건드리지 않는다")
    void appliesFailure() {
        PaymentOrder order = PaymentOrder.createInitial(USER_ID, PlanTier.PLUS, 3900, "idem-1");
        UserSubscription basic = UserSubscription.createBasic(USER_ID);
        given(userSubscriptionRepository.lockByUserId(USER_ID)).willReturn(Optional.of(basic));
        given(paymentOrderRepository.lockById(ORDER_ID)).willReturn(Optional.of(order));

        ChargeApplyResult applied = service.applyInitialChargeResult(USER_ID, ORDER_ID, PaymentResult.failure("DECLINED", "거절"), NOW);

        assertThat(applied.success()).isFalse();
        assertThat(applied.subscription()).isNull();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.FAILED);
        Payment payment = savedPayment();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureCode()).isEqualTo("DECLINED");
        assertThat(payment.getFailureMessage()).isEqualTo("거절");
        assertThat(basic.getPlanTier()).isEqualTo(PlanTier.BASIC);
    }

    private static UserSubscription store() {
        return SubscriptionFixtures.store(USER_ID, SubscriptionSource.APP_STORE, PlanTier.PLUS, SubscriptionStatus.ACTIVE,
                NOW.minusDays(10), NOW.plusDays(20), true);
    }

    private Payment savedPayment() {
        ArgumentCaptor<Payment> captor = ArgumentCaptor.forClass(Payment.class);
        then(paymentRepository).should().save(captor.capture());
        return captor.getValue();
    }
}
