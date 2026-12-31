package com.harucut.entitlement.service;

import com.harucut.common.mail.MailService;
import com.harucut.config.RateLimiter;
import com.harucut.entitlement.dto.EntitlementDtos;
import com.harucut.entitlement.entity.Inquiry;
import com.harucut.entitlement.enums.OrganizerType;
import com.harucut.entitlement.repository.InquiryRepository;
import com.harucut.participant.enums.ParticipantChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.mail.MailSendException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

/*
 * 접수(InquiryService) → 커밋 → 메일까지. DB 없이 트랜잭션 경계와 이벤트만 진짜로 쓴다.
 * 컨텍스트가 닫힐 때 InquiryNotifier 가 남은 발송을 끝내므로, 닫힌 뒤에 보면 비동기 결과를 기다릴 필요가 없다.
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("InquiryNotifier")
class InquiryNotifierTest {

    private static final String OPERATOR = "ops@example.com";

    private final InquiryRepository repository = mock(InquiryRepository.class);
    private final MailService mailService = mock(MailService.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);
    private final AtomicReference<Inquiry> saved = new AtomicReference<>();

    @EnableTransactionManagement
    @Import({InquiryService.class, InquiryNotifier.class})
    static class Config {
    }

    @BeforeEach
    void setUp() {
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        given(repository.save(any())).willAnswer(invocation -> {
            saved.set(invocation.getArgument(0));
            return saved.get();
        });
        given(repository.findByPublicId(anyString())).willAnswer(invocation -> Optional.ofNullable(saved.get()));
    }

    @Test
    @DisplayName("커밋 뒤 전용 스레드에서 한 통 보낸다 — 제목에는 문의 번호만 있고 문의자가 쓴 값은 없다")
    void sendsAfterCommit() {
        AtomicReference<String> thread = new AtomicReference<>();
        willAnswer(invocation -> {
            thread.set(Thread.currentThread().getName());
            return null;
        }).given(mailService).sendText(any(), any(), any());

        run(OPERATOR, service -> service.create(request("김신부", "부스 문의합니다"), "1.2.3.4"));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        then(mailService).should().sendText(eq(OPERATOR), eq("[하루컷] 새 행사 문의 " + saved.get().getPublicId()), body.capture());
        assertThat(body.getValue()).contains("구분: 개인", "이름: 김신부", "이메일: bride@example.com", "전화: 010-1234-5678",
                "촬영 방식: 부스, 손님 휴대폰", "예정일: 2027-05-01", "예상 인원: 150", "> 부스 문의합니다");
        assertThat(thread).hasValue("inquiry-mail");
    }

    @Test
    @DisplayName("줄바꿈으로 다른 칸을 꾸미지 못한다 — 한 줄 칸은 한 줄로, 문의 내용은 줄마다 인용 표시")
    void cannotForgeFields() {
        run(OPERATOR, service -> service.create(request("김\r\n이메일: fake@example.com", "안녕\n이메일: fake@example.com"), "1.2.3.4"));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        then(mailService).should().sendText(any(), any(), body.capture());
        assertThat(body.getValue().lines().filter(line -> line.startsWith("이메일:"))).containsExactly("이메일: bride@example.com");
    }

    @Test
    @DisplayName("받을 주소가 비어 있으면 보내지 않고 접수는 된다")
    void disabledWhenBlank() {
        run(" ", service -> assertThat(service.create(request("김신부", "문의"), "1.2.3.4").inquiryId()).isNotBlank());

        then(mailService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("접수가 롤백되면 보내지 않는다")
    void notSentOnRollback() {
        contextRunner(OPERATOR).run(context -> new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                .executeWithoutResult(status -> {
                    context.getBean(InquiryService.class).create(request("김신부", "문의"), "1.2.3.4");
                    status.setRollbackOnly();
                }));

        assertThat(saved.get()).isNotNull();
        then(mailService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("메일이 실패해도 접수는 성공하고, 로그에는 문의 번호만 남는다 — 연락처·받는 주소는 남지 않는다")
    void mailFailureDoesNotFailInquiry(CapturedOutput output) {
        willThrow(new MailSendException("550 rejected " + OPERATOR + " bride@example.com"))
                .given(mailService).sendText(any(), any(), any());

        run(OPERATOR, service -> assertThat(service.create(request("김신부", "문의"), "1.2.3.4").inquiryId()).isNotBlank());

        assertThat(output).contains("메일 발송 실패", saved.get().getPublicId(), "MailSendException")
                .doesNotContain("bride@example.com", OPERATOR, "010-1234-5678", "김신부");
    }

    @Test
    @DisplayName("하루 상한을 넘으면 보내지 않고 접수는 된다 — 회원 인증 메일의 몫과 다른 칸에 센다")
    void dailyLimit() {
        given(rateLimiter.tryAcquire(eq("mail-inquiry-daily"), eq("all"), eq(50), any())).willReturn(false);

        run(OPERATOR, service -> assertThat(service.create(request("김신부", "문의"), "1.2.3.4").inquiryId()).isNotBlank());

        then(mailService).shouldHaveNoInteractions();
    }

    private void run(String notifyEmail, java.util.function.Consumer<InquiryService> action) {
        contextRunner(notifyEmail).run(context -> action.accept(context.getBean(InquiryService.class)));
    }

    private ApplicationContextRunner contextRunner(String notifyEmail) {
        return new ApplicationContextRunner().withUserConfiguration(Config.class)
                .withPropertyValues("inquiry.notify-email=" + notifyEmail)
                .withBean(InquiryRepository.class, () -> repository)
                .withBean(MailService.class, () -> mailService)
                .withBean(RateLimiter.class, () -> rateLimiter)
                .withBean(Clock.class, Clock::systemDefaultZone)
                .withBean(PlatformTransactionManager.class, NoDbTransactionManager::new);
    }

    private static EntitlementDtos.InquiryRequest request(String name, String message) {
        return new EntitlementDtos.InquiryRequest(name, "bride@example.com", "010-1234-5678", OrganizerType.PERSONAL,
                Set.of(ParticipantChannel.BOOTH, ParticipantChannel.BYOD), LocalDate.of(2027, 5, 1), 150, message);
    }

    static class NoDbTransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Boolean> active = ThreadLocal.withInitial(() -> false);

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return active.get();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            active.set(true);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }

        @Override
        protected void doSetRollbackOnly(DefaultTransactionStatus status) {
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            active.set(false);
        }
    }
}
