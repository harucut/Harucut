package com.harucut.support.mysql;

import com.harucut.common.exception.BusinessException;
import com.harucut.payment.dto.SubscribeRequest;
import com.harucut.payment.enums.OrderStatus;
import com.harucut.payment.exception.PaymentErrorCode;
import com.harucut.payment.gateway.PaymentGateway;
import com.harucut.payment.gateway.PgProvider;
import com.harucut.payment.gateway.dto.BillingKeyResult;
import com.harucut.payment.gateway.dto.PaymentResult;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.service.PaymentService;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.mysql.MySQLContainer;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mockingDetails;

/*
 * 구독 행이 없는 회원의 첫 결제 — 없는 행의 잠금 읽기는 빈 구간에 gap lock 만 함께 잡아, 두 insert 가 서로를 기다리다 교착된다.
 * 둘 다 잠금 읽기를 지난 순간에 맞춰 출발시켜 늘 교착이 나게 한다.
 */
@MysqlTest
@DisplayName("구독 행이 없을 때의 첫 결제 경쟁 — 실제 MySQL")
class FirstPaymentRaceMysqlTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = MysqlContainers.mysql();

    @Autowired private PaymentService paymentService;
    @Autowired private UserRepository userRepository;
    @Autowired private PaymentOrderRepository orderRepository;
    @MockitoSpyBean private UserSubscriptionRepository subscriptionRepository;
    @MockitoBean private PaymentGateway gateway;

    private final AtomicInteger charges = new AtomicInteger();
    private final CountDownLatch loserDone = new CountDownLatch(1);

    @BeforeEach
    void bothReadBeforeInserting() {
        AtomicInteger reads = new AtomicInteger();
        // 리포지터리는 프록시라 callRealMethod 가 안 된다 — 스파이의 기본 동작(진짜 빈에 넘기기)을 부른다
        Answer<?> real = mockingDetails(subscriptionRepository).getMockCreationSettings().getDefaultAnswer();
        CyclicBarrier bothRead = new CyclicBarrier(2);
        willAnswer(invocation -> {
            Object locked = real.answer(invocation);
            if (reads.incrementAndGet() <= 2) {
                bothRead.await(10, TimeUnit.SECONDS);
            }
            return locked;
        }).given(subscriptionRepository).lockByUserId(anyLong());
        given(gateway.provider()).willReturn(PgProvider.MOCK);
        given(gateway.issueBillingKey(any())).willAnswer(invocation -> BillingKeyResult.success("bk-" + System.nanoTime(), "**** 1234"));
    }

    @Test
    @DisplayName("같은 회원이 다른 멱등키로 동시에 → 한 번만 청구하고 진 쪽은 500 이 아니라 PAY-006")
    void sameUserChargesOnce() throws Exception {
        given(gateway.charge(any())).willAnswer(invocation -> {
            loserDone.await(10, TimeUnit.SECONDS);
            return PaymentResult.success("tx-" + charges.incrementAndGet(), LocalDateTime.now());
        });
        User user = user("first-same@race.test");

        List<String> results = concurrently(() -> subscribe(user, "first-a"), () -> subscribe(user, "first-b"));

        assertThat(results).containsExactlyInAnyOrder("PLUS", PaymentErrorCode.DUPLICATE_PAYMENT.getCode());
        assertThat(charges).hasValue(1);
        assertThat(orderRepository.findAll().stream().filter(order -> order.getUserId().equals(user.getId())))
                .singleElement().satisfies(order -> assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID));
    }

    @Test
    @DisplayName("이웃한 다른 두 회원이 동시에 → 같은 빈 구간에서 교착돼도 둘 다 결제된다")
    void neighboursBothPay() throws Exception {
        given(gateway.charge(any())).willAnswer(invocation -> PaymentResult.success("tx-n-" + charges.incrementAndGet(), LocalDateTime.now()));
        User one = user("first-one@race.test");
        User two = user("first-two@race.test");

        assertThat(concurrently(() -> subscribe(one, "first-one"), () -> subscribe(two, "first-two"))).containsExactly("PLUS", "PLUS");
        assertThat(charges).hasValue(2);
    }

    private String subscribe(User user, String key) {
        try {
            return paymentService.subscribe(user.getPublicId(), new SubscribeRequest(PlanTier.PLUS, "auth", key)).planTier().name();
        } catch (BusinessException e) {
            loserDone.countDown();
            return e.getErrorCode().getCode();
        } catch (RuntimeException e) {
            loserDone.countDown();
            return e.getClass().getSimpleName();
        }
    }

    private static List<String> concurrently(java.util.function.Supplier<String> first, java.util.function.Supplier<String> second) {
        return Stream.of(first, second).map(CompletableFuture::supplyAsync).toList().stream().map(CompletableFuture::join).toList();
    }

    private User user(String email) {
        return userRepository.save(User.localUser(email, "e", "첫 결제"));
    }
}
