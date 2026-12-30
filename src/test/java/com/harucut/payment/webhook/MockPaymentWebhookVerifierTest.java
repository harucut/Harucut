package com.harucut.payment.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MockPaymentWebhookVerifier")
class MockPaymentWebhookVerifierTest {

    private final MockPaymentWebhookVerifier verifier = new MockPaymentWebhookVerifier();

    @Test
    @DisplayName("서명이 무엇이든 통과한다")
    void verifiesAnySignature() {
        assertThat(verifier.verify("{}", Map.of("webhook-signature", "v1,anything"))).isTrue();
    }

    @Test
    @DisplayName("서명이 없어도 통과한다")
    void verifiesMissingSignature() {
        assertThat(verifier.verify("{}", Map.of())).isTrue();
    }

    @Test
    @DisplayName("제공자 이름은 mock — 기동 가드(MockGatewayGuard)의 설정 값과 같은 이름이다")
    void providerName() {
        assertThat(verifier.provider()).isEqualTo("mock");
    }
}
