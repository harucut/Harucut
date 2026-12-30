package com.harucut.payment;

import com.harucut.common.exception.BusinessException;
import com.harucut.payment.batch.SubscriptionRenewalScheduler;
import com.harucut.payment.dto.SubscribeRequest;
import com.harucut.payment.enums.OrderStatus;
import com.harucut.payment.exception.PaymentErrorCode;
import com.harucut.payment.gateway.PaymentGateway;
import com.harucut.payment.gateway.PgProvider;
import com.harucut.payment.gateway.dto.BillingChargeCommand;
import com.harucut.payment.gateway.dto.BillingKeyResult;
import com.harucut.payment.gateway.dto.PaymentResult;
import com.harucut.payment.repository.BillingKeyRepository;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.service.PaymentService;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.subscription.service.SubscriptionService;
import com.harucut.support.CommitsRows;
import com.harucut.support.PaymentFixtures;
import com.harucut.support.SubscriptionFixtures;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

/*
 * 청구와 본인 요청이 겹칠 때 돈을 잘못 받지 않는가 — 실제로 커밋하며 본다(시험 트랜잭션 없음).
 */
@CommitsRows
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("결제 경합 — 해지한 구독의 청구, 첫 결제 두 번")
class PaymentRaceIntegrationTest {

    @Autowired private SubscriptionRenewalScheduler scheduler;
    @Autowired private SubscriptionService subscriptionService;
    @Autowired private PaymentService paymentService;
    @Autowired private UserRepository userRepository;
    @Autowired private UserSubscriptionRepository subscriptionRepository;
    @Autowired private PaymentOrderRepository orderRepository;
    @Autowired private BillingKeyRepository billingKeyRepository;
    @MockitoBean private PaymentGateway gateway;

    @AfterEach
    void clean() {   // 갱신 배치는 전체 구독을 훑는다 — 앞 시험의 구독이 다음 시험에 섞이지 않게
        subscriptionRepository.deleteAll();
    }

    @Test
    @DisplayName("갱신 배치가 앞사람을 청구하는 동안 해지한 구독은 청구하지 않는다")
    void canceledWhileBatchRuns() {
        LocalDate day = LocalDate.of(2031, 1, 10);
        User first = subscriber("renew-a", day);
        User second = subscriber("renew-b", day);
        List<String> charged = new ArrayList<>();
        given(gateway.charge(any(BillingChargeCommand.class))).willAnswer(invocation -> {
            charged.add(invocation.<BillingChargeCommand>getArgument(0).billingKeyValue());
            subscriptionService.cancelAutoRenew(second.getPublicId());   // 앞사람을 청구하는 동안
            return PaymentResult.success("tx-1", day.atTime(2, 0));
        });

        scheduler.run(day);

        assertThat(charged).containsExactly("bk-renew-a");
        assertThat(subscription(first).getCurrentPeriodEnd()).isAfter(day.atStartOfDay());
        assertThat(subscription(second).getSubscriptionStatus()).isNotEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(orderRepository.findAll()).noneMatch(order -> order.getUserId().equals(second.getId()));
    }

    @Test
    @DisplayName("청구하는 바로 그 사이 해지했으면 낸 만큼 기간만 늘고 해지는 남는다 — 다음 달에 다시 청구하지 않는다")
    void canceledWhileBeingCharged() {
        LocalDate day = LocalDate.of(2032, 1, 10);
        User user = subscriber("renew-c", day);
        AtomicInteger charges = new AtomicInteger();
        given(gateway.charge(any(BillingChargeCommand.class))).willAnswer(invocation -> {
            subscriptionService.cancelAutoRenew(user.getPublicId());
            return PaymentResult.success("tx-c-" + charges.incrementAndGet(), day.atTime(2, 0));
        });

        scheduler.run(day);

        assertThat(subscription(user).getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(subscription(user).isAutoRenew()).isFalse();
        assertThat(subscription(user).getCurrentPeriodEnd()).isAfter(day.atStartOfDay());

        scheduler.run(day.plusMonths(1));
        assertThat(charges).hasValue(1);
    }

    @Test
    @DisplayName("탭 두 개에서 다른 멱등키로 동시에 첫 결제 — 한 번만 청구하고 다른 쪽은 PAY-006, 끝난 뒤의 세 번째는 PAY-003")
    void twoTabsChargeOnce() throws Exception {
        User user = userRepository.save(UserFixtures.localUser("two-tabs@race.test", "e"));
        subscriptionRepository.save(UserSubscription.createBasic(user.getId()));
        AtomicInteger keys = new AtomicInteger();
        AtomicInteger charges = new AtomicInteger();
        CountDownLatch charging = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        given(gateway.provider()).willReturn(PgProvider.MOCK);
        given(gateway.issueBillingKey(any())).willAnswer(invocation -> BillingKeyResult.success("bk-tab-" + keys.incrementAndGet(), "**** 1234"));
        given(gateway.charge(any(BillingChargeCommand.class))).willAnswer(invocation -> {
            charging.countDown();
            secondDone.await(10, TimeUnit.SECONDS);
            return PaymentResult.success("tx-tab-" + charges.incrementAndGet(), LocalDateTime.now());
        });

        CompletableFuture<String> firstTab = CompletableFuture.supplyAsync(() -> subscribe(user, "tab-1"));
        assertThat(charging.await(10, TimeUnit.SECONDS)).isTrue();
        String secondTab = subscribe(user, "tab-2");
        secondDone.countDown();

        assertThat(secondTab).isEqualTo(PaymentErrorCode.DUPLICATE_PAYMENT.getCode());
        assertThat(firstTab.get(20, TimeUnit.SECONDS)).isEqualTo("PLUS");
        assertThat(subscribe(user, "tab-3")).isEqualTo(PaymentErrorCode.ALREADY_SUBSCRIBED.getCode());
        assertThat(charges).hasValue(1);
        assertThat(orderRepository.findAll().stream().filter(order -> order.getUserId().equals(user.getId())))
                .singleElement().satisfies(order -> assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID));
    }

    private String subscribe(User user, String key) {
        try {
            return paymentService.subscribe(user.getPublicId(), new SubscribeRequest(PlanTier.PLUS, "auth", key)).planTier().name();
        } catch (BusinessException e) {
            return e.getErrorCode().getCode();
        }
    }

    private User subscriber(String name, LocalDate endsOn) {
        User user = userRepository.save(UserFixtures.localUser(name + "@race.test", "e"));
        subscriptionRepository.save(SubscriptionFixtures.paid(user.getId(), PlanTier.PLUS,
                endsOn.minusMonths(1).atStartOfDay(), endsOn.atStartOfDay()));
        billingKeyRepository.save(PaymentFixtures.billingKey(user.getId(), "bk-" + name));
        return user;
    }

    private UserSubscription subscription(User user) {
        return subscriptionRepository.findByUserId(user.getId()).orElseThrow();
    }
}
