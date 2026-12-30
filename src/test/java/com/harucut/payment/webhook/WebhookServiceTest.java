package com.harucut.payment.webhook;

import com.harucut.support.PaymentFixtures;
import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.entitlement.repository.ContractRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("WebhookService — 중복·결제 대조 연결")
class WebhookServiceTest {

    private static final String PAID = "{\"type\":\"Transaction.Paid\",\"data\":{\"paymentId\":\"pay-1\",\"storeId\":\"store-1\"}}";

    private static final PortOnePaymentClient.PortOnePayment PAYMENT =
            new PortOnePaymentClient.PortOnePayment("pay-1", "PAID", "store-1", 1_000_000L, "KRW");

    @Mock private WebhookReceiptRepository receiptRepository;
    @Mock private ContractRepository contractRepository;
    @Mock private ContractPaymentVerifier paymentVerifier;
    @Mock private PlatformTransactionManager transactionManager;

    private WebhookService service;
    private Contract contract;

    @BeforeEach
    void setUp() {
        service = new WebhookService(receiptRepository, contractRepository, paymentVerifier, JsonMapper.builder().build(), Clock.systemUTC(),
                transactionManager);
        given(receiptRepository.recordOnce(any(), anyString(), anyString(), any())).willReturn(1);
        contract = PaymentFixtures.portOneContract();
    }

    @Test
    @DisplayName("이미 기록된 webhook-id 면 아무것도 하지 않는다 — PortOne 도 부르지 않는다")
    void duplicateIgnored() {
        given(receiptRepository.existsByProviderAndWebhookId("portone", "msg_1")).willReturn(true);

        assertThat(service.handle("portone", "msg_1", PAID)).isFalse();
        then(contractRepository).shouldHaveNoInteractions();
        then(paymentVerifier).shouldHaveNoInteractions();
        then(transactionManager).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("정확히 동시에 온 같은 webhook-id — 기록에 진 쪽(INSERT IGNORE 0행)은 계약을 바꾸지 않는다")
    void simultaneousDuplicateIgnored() {
        given(contractRepository.findByEvidenceKindAndEvidenceReference(EvidenceKind.PORTONE, "pay-1")).willReturn(Optional.of(contract));
        given(paymentVerifier.fetch(contract)).willReturn(Optional.of(PAYMENT));
        given(receiptRepository.recordOnce(any(), eq("portone"), eq("msg_1"), eq("Transaction.Paid"))).willReturn(0);

        assertThat(service.handle("portone", "msg_1", PAID)).isFalse();
        then(paymentVerifier).should(never()).apply(any(), any());
    }

    @Test
    @DisplayName("PortOne 조회는 트랜잭션을 열기 전에 끝난다 — 조회가 실패하면 수신 기록도 남기지 않아 재전송이 다시 처리한다")
    void fetchesBeforeTransaction() {
        given(contractRepository.findByEvidenceKindAndEvidenceReference(EvidenceKind.PORTONE, "pay-1")).willReturn(Optional.of(contract));
        given(paymentVerifier.fetch(contract)).willThrow(new IllegalStateException("portone timeout")).willReturn(Optional.of(PAYMENT));

        assertThatThrownBy(() -> service.handle("portone", "msg_1", PAID)).hasMessage("portone timeout");
        then(transactionManager).shouldHaveNoInteractions();
        then(receiptRepository).should(never()).recordOnce(any(), any(), any(), any());

        assertThat(service.handle("portone", "msg_1", PAID)).isTrue();
        InOrder order = inOrder(paymentVerifier, transactionManager, receiptRepository);
        order.verify(paymentVerifier).fetch(contract);
        order.verify(transactionManager).getTransaction(any());
        order.verify(receiptRepository).recordOnce(any(), eq("portone"), eq("msg_1"), eq("Transaction.Paid"));
        order.verify(paymentVerifier).apply(contract, PAYMENT);
    }

    @Test
    @DisplayName("결제 이벤트는 그 paymentId 를 증빙으로 단 계약을 대조기에 넘긴다")
    void verifiesLinkedContract() {
        given(contractRepository.findByEvidenceKindAndEvidenceReference(EvidenceKind.PORTONE, "pay-1")).willReturn(Optional.of(contract));
        given(paymentVerifier.fetch(contract)).willReturn(Optional.of(PAYMENT));

        assertThat(service.handle("portone", "msg_1", PAID)).isTrue();
        then(paymentVerifier).should().apply(contract, PAYMENT);
    }

    @Test
    @DisplayName("계약에 연결되지 않은 결제·결제 이벤트가 아닌 것·webhook-id 없는 mock 은 대조하지 않는다")
    void unlinkedOrOtherEvents() {
        given(contractRepository.findByEvidenceKindAndEvidenceReference(any(), anyString())).willReturn(Optional.empty());
        assertThat(service.handle("portone", "msg_1", PAID)).isTrue();
        assertThat(service.handle("portone", "msg_2", "{\"type\":\"BillingKey.Issued\"}")).isTrue();
        assertThat(service.handle("mock", null, "not json")).isTrue();
        then(paymentVerifier).shouldHaveNoInteractions();
        then(receiptRepository).should().recordOnce(any(), eq("portone"), eq("msg_2"), eq("BillingKey.Issued"));
        then(receiptRepository).should(never()).recordOnce(any(), eq("mock"), isNull(), any());
    }

    @Test
    @DisplayName("수신 기록의 이벤트 종류는 60자까지만 남긴다, JSON 이 아닌 본문은 종류 없이(null) 기록한다")
    void recordsTruncatedOrMissingType() {
        String longType = "Transaction." + "A".repeat(60);
        assertThat(service.handle("portone", "msg_1", "{\"type\":\"" + longType + "\"}")).isTrue();
        then(receiptRepository).should().recordOnce(any(), eq("portone"), eq("msg_1"), eq(longType.substring(0, 60)));

        assertThat(service.handle("portone", "msg_2", "not json")).isTrue();
        then(receiptRepository).should().recordOnce(any(), eq("portone"), eq("msg_2"), isNull());
        then(contractRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("대조는 portone 의 Transaction.* 이벤트에 paymentId 가 있을 때만 — 다른 제공자의 같은 본문·paymentId 없는 이벤트는 계약을 찾지 않는다")
    void verifiesOnlyPortOneTransactionsWithPaymentId() {
        assertThat(service.handle("mock", "msg_1", PAID)).isTrue();
        assertThat(service.handle("portone", "msg_2", "{\"type\":\"Transaction.Paid\",\"data\":{}}")).isTrue();
        assertThat(service.handle("portone", "msg_3", "{\"data\":{\"paymentId\":\"pay-1\"}}")).isTrue();

        then(contractRepository).shouldHaveNoInteractions();
        then(paymentVerifier).shouldHaveNoInteractions();
        then(receiptRepository).should().recordOnce(any(), eq("mock"), eq("msg_1"), eq("Transaction.Paid"));
    }
}
