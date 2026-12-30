package com.harucut.payment.webhook;

import com.harucut.config.JpaAuditingConfig;
import com.harucut.support.FixedClockConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.json.AutoConfigureJson;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

// INSERT IGNORE 는 MySQL 문법이다 — 슬라이스 기본 내장 DB 대신 시험 프로파일의 MySQL 모드 H2 를 그대로 쓴다
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@AutoConfigureJson
@Import({JpaAuditingConfig.class, FixedClockConfig.class})
@ActiveProfiles("test")
@DisplayName("WebhookReceiptRepository — 한 번만 기록")
class WebhookReceiptRepositoryTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 7, 22, 10, 0);

    @Autowired
    private WebhookReceiptRepository receiptRepository;

    @Test
    @DisplayName("처음이면 1, 같은 (제공자, webhook-id) 면 예외 없이 0 — 제공자가 다르면 같은 id 도 따로 센다. 이벤트 종류는 없어도 된다")
    void recordOnce() {
        assertThat(receiptRepository.recordOnce(NOW, "portone", "msg_1", "Transaction.Paid")).isEqualTo(1);
        assertThat(receiptRepository.recordOnce(NOW.plusMinutes(1), "portone", "msg_1", "Transaction.Cancelled")).isZero();
        assertThat(receiptRepository.recordOnce(NOW, "APP_STORE", "msg_1", null)).isEqualTo(1);
        assertThat(receiptRepository.recordOnce(NOW, "portone", "msg_2", null)).isEqualTo(1);

        assertThat(receiptRepository.findAll()).hasSize(3)
                .filteredOn(receipt -> receipt.getProvider().equals("portone") && receipt.getWebhookId().equals("msg_1"))
                .singleElement().satisfies(receipt -> {
                    assertThat(receipt.getEventType()).isEqualTo("Transaction.Paid");   // 먼저 온 것이 남는다
                    assertThat(receipt.getCreatedAt()).isEqualTo(NOW);
                });
    }

    @Test
    @DisplayName("엔티티로 넣은 행도 같은 유니크로 막힌다 — recordOnce 는 그 행을 이미 받은 것으로 본다")
    void entityRowCountsAsRecorded() {
        WebhookReceipt saved = receiptRepository.saveAndFlush(new WebhookReceipt(NOW, "portone", "msg_1", "Transaction.Paid"));

        assertThat(saved.getId()).isNotNull();
        assertThat(receiptRepository.recordOnce(NOW, "portone", "msg_1", "Transaction.Paid")).isZero();
        assertThat(receiptRepository.count()).isEqualTo(1);
    }
}
