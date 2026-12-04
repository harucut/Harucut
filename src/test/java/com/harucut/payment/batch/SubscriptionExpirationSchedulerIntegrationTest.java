package com.harucut.payment.batch;

import com.harucut.payment.entity.BillingKey;
import com.harucut.payment.enums.BillingKeyStatus;
import com.harucut.payment.gateway.PgProvider;
import com.harucut.payment.repository.BillingKeyRepository;
import com.harucut.payment.repository.PaymentOrderRepository;
import com.harucut.payment.repository.PaymentRepository;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.enums.SubscriptionSource;
import com.harucut.subscription.enums.SubscriptionStatus;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;

/*
 * 만료 통합 검증 — 외부 의존이 없어 실제 빈으로 돈다. 실패 주입만 빌링키 저장소 스파이로 한다.
 * 유예 일수는 test 프로파일에 별도 설정이 없으므로 기본값 3일이 기준이다.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("구독 만료 — 통합")
class SubscriptionExpirationSchedulerIntegrationTest {

    @Autowired
    private SubscriptionExpirationScheduler scheduler;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserSubscriptionRepository userSubscriptionRepository;

    @Autowired
    private PaymentOrderRepository paymentOrderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @MockitoSpyBean
    private BillingKeyRepository billingKeyRepository;

    // H2가 컨텍스트 간에 공유된다 — 다른 클래스가 남긴 만료 도래 구독이 대상에 끼어들면
    // 행 수 검증이 흔들리므로 결제·구독 테이블을 비우고 시작한다 (갱신 테스트와 동일)
    @BeforeEach
    void cleanSlate() {
        paymentRepository.deleteAll();
        paymentOrderRepository.deleteAll();
        billingKeyRepository.deleteAll();
        userSubscriptionRepository.deleteAll();
    }

    @Test
    @DisplayName("CANCELED는 기간 종료 즉시, PAST_DUE는 3일 유예 뒤에만 강등된다 — ACTIVE는 안 본다")
    void expiresOnlyEligibleStatuses() {
        LocalDate runDate = LocalDate.of(2032, 1, 10);
        LocalDateTime base = runDate.atStartOfDay();
        User canceledDue = saveUser("expire-canceled-due@harucut.com");
        saveCanceled(canceledDue, base);   // 경계: periodEnd == 기준시각도 대상 (<=)
        saveBillingKey(canceledDue, "bk-canceled");
        User canceledFuture = saveUser("expire-canceled-future@harucut.com");
        saveCanceled(canceledFuture, base.plusDays(5));
        User pastDueInGrace = saveUser("expire-pastdue-grace@harucut.com");
        savePastDue(pastDueInGrace, base.minusDays(2));    // 2일째 — 아직 유예
        User pastDueExpired = saveUser("expire-pastdue-done@harucut.com");
        savePastDue(pastDueExpired, base.minusDays(3));    // 3일째 경계 — 유예 끝
        User activeDue = saveUser("expire-active-due@harucut.com");
        saveActive(activeDue, base.minusDays(1));

        assertThat(scheduler.run(runDate)).isEqualTo(2);

        // 강등된 둘: BASIC/EXPIRED/주기 null
        for (User expired : new User[]{canceledDue, pastDueExpired}) {
            UserSubscription subscription = userSubscriptionRepository.findByUserId(expired.getId()).orElseThrow();
            assertThat(subscription.getPlanTier()).isEqualTo(PlanTier.BASIC);
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
            assertThat(subscription.getCurrentPeriodEnd()).isNull();
        }
        // 만료와 함께 카드도 해제된다
        assertThat(billingKeyRepository.findAllByUserIdAndStatus(canceledDue.getId(), BillingKeyStatus.ACTIVE))
                .isEmpty();
        // 안 건드린 셋: 기간 미도래 CANCELED, 유예 중 PAST_DUE, 그리고 ACTIVE(갱신의 몫)
        assertThat(userSubscriptionRepository.findByUserId(canceledFuture.getId()).orElseThrow()
                .getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(userSubscriptionRepository.findByUserId(pastDueInGrace.getId()).orElseThrow()
                .getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
        assertThat(userSubscriptionRepository.findByUserId(activeDue.getId()).orElseThrow()
                .getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    @DisplayName("스토어 구독: 자동갱신을 끈 것은 기한에 바로, 갱신 중(ACTIVE·PAST_DUE)인데 알림이 없으면 유예(3일) 뒤에 강등 — 출처도 지운다")
    void storeSubscriptions() {
        LocalDate runDate = LocalDate.of(2033, 8, 8);
        LocalDateTime base = runDate.atStartOfDay();
        User canceled = saveUser("expire-store-canceled@harucut.com");
        saveStore(canceled, SubscriptionStatus.CANCELED, base);
        User inGrace = saveUser("expire-store-grace@harucut.com");
        saveStore(inGrace, SubscriptionStatus.ACTIVE, base.minusDays(2));
        User lost = saveUser("expire-store-lost@harucut.com");
        saveStore(lost, SubscriptionStatus.ACTIVE, base.minusDays(3));
        User retrying = saveUser("expire-store-retry@harucut.com");
        saveStore(retrying, SubscriptionStatus.PAST_DUE, base.minusDays(3));

        scheduler.run(runDate);

        for (User expired : new User[]{canceled, lost, retrying}) {
            UserSubscription subscription = userSubscriptionRepository.findByUserId(expired.getId()).orElseThrow();
            assertThat(subscription.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
            assertThat(subscription.getSource()).isNull();
        }
        assertThat(userSubscriptionRepository.findByUserId(inGrace.getId()).orElseThrow().getSubscriptionStatus())
                .isEqualTo(SubscriptionStatus.ACTIVE);
    }

    /*
     * 실패 주입: 한 사용자의 빌링키 조회가 터진다 — 강등(expireToFree) 뒤에 터지므로
     * 터진 건이 트랜잭션 롤백으로 원상태(CANCELED)인 것이 증명되고, 나머지는 처리된다.
     */
    @Test
    @DisplayName("1건이 터져도 나머지는 강등된다 — 터진 건은 제 트랜잭션만 롤백된다")
    void oneFailureDoesNotStopTheRest() {
        LocalDate runDate = LocalDate.of(2032, 3, 10);
        LocalDateTime base = runDate.atStartOfDay();
        User broken = saveUser("expire-broken@harucut.com");
        saveCanceled(broken, base);
        doThrow(new IllegalStateException("주입한 실패")).when(billingKeyRepository)
                .findAllByUserIdAndStatus(broken.getId(), BillingKeyStatus.ACTIVE);
        User healthy = saveUser("expire-healthy@harucut.com");
        saveCanceled(healthy, base);

        assertThat(scheduler.run(runDate)).isEqualTo(1);

        UserSubscription untouched = userSubscriptionRepository.findByUserId(broken.getId()).orElseThrow();
        assertThat(untouched.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
        assertThat(untouched.getPlanTier()).isEqualTo(PlanTier.PLUS);
        assertThat(userSubscriptionRepository.findByUserId(healthy.getId()).orElseThrow()
                .getSubscriptionStatus()).isEqualTo(SubscriptionStatus.EXPIRED);
    }

    // ── helpers ──────────────────────────────

    private User saveUser(String email) {
        return userRepository.save(UserFixtures.localUser(email, "encoded"));
    }

    private void saveBillingKey(User user, String billingKeyValue) {
        billingKeyRepository.save(BillingKey.issue(user.getId(), PgProvider.MOCK, billingKeyValue, "1234-****"));
    }

    private UserSubscription buildCanceled(User user, LocalDateTime periodEnd) {
        UserSubscription subscription = UserSubscription.createBasic(user.getId());
        subscription.activatePaid(PlanTier.PLUS, periodEnd.minusMonths(1), periodEnd);
        subscription.cancelAutoRenew();
        return subscription;
    }

    private void saveCanceled(User user, LocalDateTime periodEnd) {
        userSubscriptionRepository.save(buildCanceled(user, periodEnd));
    }

    private void savePastDue(User user, LocalDateTime periodEnd) {
        UserSubscription subscription = UserSubscription.createBasic(user.getId());
        subscription.activatePaid(PlanTier.PLUS, periodEnd.minusMonths(1), periodEnd);
        subscription.markPastDue();
        userSubscriptionRepository.save(subscription);
    }

    private void saveStore(User user, SubscriptionStatus status, LocalDateTime periodEnd) {
        UserSubscription subscription = UserSubscription.createBasic(user.getId());
        subscription.activateStore(SubscriptionSource.PLAY_STORE, PlanTier.PLUS, status, periodEnd.minusMonths(1), periodEnd,
                status != SubscriptionStatus.CANCELED);
        userSubscriptionRepository.save(subscription);
    }

    private void saveActive(User user, LocalDateTime periodEnd) {
        UserSubscription subscription = UserSubscription.createBasic(user.getId());
        subscription.activatePaid(PlanTier.PLUS, periodEnd.minusMonths(1), periodEnd);
        userSubscriptionRepository.save(subscription);
    }
}
