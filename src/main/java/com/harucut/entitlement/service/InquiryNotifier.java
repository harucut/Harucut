package com.harucut.entitlement.service;

import com.harucut.common.mail.MailService;
import com.harucut.common.utils.BoundedExecutors;
import com.harucut.config.RateLimiter;
import com.harucut.entitlement.entity.Inquiry;
import com.harucut.entitlement.enums.OrganizerType;
import com.harucut.entitlement.repository.InquiryRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 새 문의를 운영자 메일로 알린다. 받을 주소(inquiry.notify-email)가 비어 있으면 아무것도 하지 않는다.
 *
 * <p>커밋된 문의만 전용 스레드에서 보낸다. 최대 한 번이고 다시 보내지 않는다 — 놓쳐도 문의는 관리자 화면에 남는다.
 * 문의자가 쓴 값은 메일 헤더에 넣지 않고 본문도 평문이다. 로그에는 문의 id 만 남긴다.
 */
@Slf4j
@Component
public class InquiryNotifier {

    private static final int QUEUE_CAPACITY = 100;
    // 로그인 없이 부를 수 있는 경로라 따로 센다 — 회원 인증 메일의 하루 몫(mail.daily-limit 400)을 쓰지 않고, 합쳐도 Gmail 한도(500) 아래다
    private static final int DAILY_LIMIT = 50;

    private final InquiryRepository inquiryRepository;
    private final MailService mailService;
    private final RateLimiter rateLimiter;
    private final String notifyEmail;
    private final ExecutorService executor = BoundedExecutors.dropping(1, QUEUE_CAPACITY,
            runnable -> new Thread(runnable, "inquiry-mail"),
            () -> log.warn("[문의 알림] 대기열이 가득 차거나 종료 중이라 메일을 건너뛴다"));

    public InquiryNotifier(InquiryRepository inquiryRepository, MailService mailService, RateLimiter rateLimiter,
                           @Value("${inquiry.notify-email}") String notifyEmail) {
        this.inquiryRepository = inquiryRepository;
        this.mailService = mailService;
        this.rateLimiter = rateLimiter;
        this.notifyEmail = notifyEmail.strip();
    }

    @TransactionalEventListener
    public void on(InquiryReceivedEvent event) {
        if (!notifyEmail.isEmpty()) {
            executor.execute(() -> send(event.inquiryPublicId()));
        }
    }

    private void send(String inquiryPublicId) {
        try {
            if (!rateLimiter.tryAcquire("mail-inquiry-daily", "all", DAILY_LIMIT, Duration.ofDays(1))) {
                log.warn("[문의 알림] 하루 {}통을 넘어 메일을 건너뛴다 inquiryId={}", DAILY_LIMIT, inquiryPublicId);
                return;
            }
            inquiryRepository.findByPublicId(inquiryPublicId).ifPresent(inquiry ->
                    mailService.sendText(notifyEmail, "[하루컷] 새 행사 문의 " + inquiryPublicId, body(inquiry)));
        } catch (RuntimeException e) {
            // 예외 메시지에는 메일 주소가 들어갈 수 있어 종류만 남긴다
            log.warn("[문의 알림] 메일 발송 실패 inquiryId={} error={} cause={}", inquiryPublicId,
                    e.getClass().getSimpleName(), NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName());
        }
    }

    private static String body(Inquiry inquiry) {
        return """
                새 행사 문의가 들어왔습니다. 처리 상태는 관리자 화면에서 바꿉니다.

                문의 번호: %s
                구분: %s
                이름: %s
                이메일: %s
                전화: %s
                촬영 방식: %s
                예정일: %s
                예상 인원: %s

                문의 내용(문의자가 쓴 글 그대로입니다. 링크는 확인하고 여세요):
                %s
                """.formatted(inquiry.getPublicId(),
                inquiry.getOrganizerType() == OrganizerType.BUSINESS ? "기업" : "개인",
                oneLine(inquiry.getContactName()), oneLine(inquiry.getEmail()), oneLine(inquiry.getPhone()),
                inquiry.getChannels().replace("BYOD", "손님 휴대폰").replace("BOOTH", "부스").replace(",", ", "),
                orDash(inquiry.getExpectedDate()), orDash(inquiry.getExpectedCount()),
                quoted(inquiry.getMessage()));
    }

    // 한 줄 칸에 줄바꿈을 넣어 다른 칸을 꾸며 내지 못하게 한다
    private static String oneLine(String value) {
        return value == null ? "-" : value.replaceAll("[\\p{Cntrl}\\u0085\\u2028\\u2029]+", " ");
    }

    private static String quoted(String message) {
        return message.lines().map(line -> "> " + line).collect(Collectors.joining("\n"));
    }

    private static Object orDash(Object value) {
        return value == null ? "-" : value;
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            executor.shutdownNow();
        }
    }
}
