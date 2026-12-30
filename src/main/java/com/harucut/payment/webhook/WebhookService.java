package com.harucut.payment.webhook;

import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.entitlement.repository.ContractRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * 검증을 통과한 웹훅의 처리 (ADR-0008 §8). 같은 webhook-id 는 한 번만(수신 기록 유니크).
 *
 * <p>PortOne 결제 이벤트({@code Transaction.*})는 본문의 값이 아니라 PortOne API 로 다시 조회한 결제를 기준으로,
 * 그 paymentId 를 증빙으로 단 계약과 금액·통화·상점·상태(PAID)를 대조한다. 맞으면 계약에 결제 확인 시각을 남긴다.
 * 개인 구독 결제 흐름은 바꾸지 않는다. <b>실연동 미확인</b> — 실제 웹훅 본문·결제 응답 모양은 키를 받은 뒤 확인한다.
 */
@Slf4j
@Service
public class WebhookService {

    private final WebhookReceiptRepository receiptRepository;
    private final ContractRepository contractRepository;
    private final ContractPaymentVerifier paymentVerifier;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public WebhookService(WebhookReceiptRepository receiptRepository, ContractRepository contractRepository,
                          ContractPaymentVerifier paymentVerifier, ObjectMapper objectMapper, Clock clock,
                          PlatformTransactionManager transactionManager) {
        this.receiptRepository = receiptRepository;
        this.contractRepository = contractRepository;
        this.paymentVerifier = paymentVerifier;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * PortOne 조회(네트워크)를 끝낸 뒤에 트랜잭션을 연다 — 조회가 늦어도 DB 커넥션과 수신 기록 행을 쥐고 있지 않게.
     * 수신 기록과 계약 확인은 한 트랜잭션이다. 조회가 실패하면 예외로 끝나고 기록도 남지 않아 PG 의 재전송이 다시 처리한다.
     *
     * @return 처리했으면 true, 이미 처리한 webhook-id 면 false
     */
    public boolean handle(String provider, String webhookId, String rawBody) {
        // 이미 받은 것이면 조회하지 않는다. 정확히 동시에 온 둘은 아래 recordOnce 가 가른다
        if (webhookId != null && receiptRepository.existsByProviderAndWebhookId(provider, webhookId)) {
            return false;
        }
        JsonNode body = parse(rawBody);
        String type = body == null ? null : body.path("type").asString(null);
        String paymentId = "portone".equals(provider) && type != null && type.startsWith("Transaction.")
                ? body.path("data").path("paymentId").asString(null) : null;
        Contract contract = paymentId == null ? null : linkedContract(paymentId);
        PortOnePaymentClient.PortOnePayment payment = contract == null ? null : paymentVerifier.fetch(contract).orElse(null);

        return Boolean.TRUE.equals(transactions.execute(status -> {
            // INSERT IGNORE — 같은 웹훅이 동시에 두 번 와도 예외(→ 트랜잭션 롤백 전용 → 500) 없이 한쪽만 1 을 받는다
            if (webhookId != null && receiptRepository.recordOnce(LocalDateTime.now(clock), provider, webhookId,
                    type == null ? null : type.substring(0, Math.min(60, type.length()))) != 1) {
                return false;
            }
            if (paymentId == null) {
                log.info("[payment] 웹훅 수신 provider={} type={} bodyLength={}", provider, type, rawBody.length());
            } else if (payment != null) {
                paymentVerifier.apply(contract, payment);
            }
            return true;
        }));
    }

    // 그 paymentId 를 증빙으로 단 계약. 계약이 아직 없으면 관리자가 증빙 등록 뒤 다시 확인한다
    private Contract linkedContract(String paymentId) {
        Contract contract = contractRepository.findByEvidenceKindAndEvidenceReference(EvidenceKind.PORTONE, paymentId).orElse(null);
        if (contract == null) {
            log.info("[payment] PortOne {} — 연결된 계약 없음(개인 결제이거나 아직 증빙 미등록)", paymentId);
        }
        return contract;
    }

    private JsonNode parse(String rawBody) {
        try {
            return objectMapper.readTree(rawBody);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
