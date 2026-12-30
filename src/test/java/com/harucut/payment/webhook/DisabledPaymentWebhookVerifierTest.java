package com.harucut.payment.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DisabledPaymentWebhookVerifier")
class DisabledPaymentWebhookVerifierTest {

    @Test
    @DisplayName("닫아 둔 웹훅 검증기는 어떤 본문도 통과시키지 않는다")
    void rejectsEverything() {
        assertThat(new DisabledPaymentWebhookVerifier().verify("{}", Map.of())).isFalse();
    }

    @Test
    @DisplayName("제공자 이름은 disabled")
    void providerName() {
        assertThat(new DisabledPaymentWebhookVerifier().provider()).isEqualTo("disabled");
    }
}
