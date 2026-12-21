package com.harucut.payment.gateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DisabledPaymentGateway")
class DisabledPaymentGatewayTest {

    @Test
    @DisplayName("닫아 둔 게이트웨이는 발급·청구를 전부 실패로 돌린다")
    void rejectsIssueAndCharge() {
        DisabledPaymentGateway gateway = new DisabledPaymentGateway();

        assertThat(gateway.issueBillingKey(null).success()).isFalse();
        assertThat(gateway.charge(null).success()).isFalse();
    }
}
