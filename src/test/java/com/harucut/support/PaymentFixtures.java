package com.harucut.support;

import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.payment.config.PaymentProperties;
import com.harucut.payment.entity.BillingKey;
import com.harucut.payment.gateway.PgProvider;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

// 결제 설정·빌링키·PortOne 계약 준비. 설정 record 에 필드가 늘면 여기만 고친다
public final class PaymentFixtures {

    private PaymentFixtures() {
    }

    /** 목 게이트웨이 설정 — PortOne 키 없음, 유예 3일 */
    public static PaymentProperties mockProperties(boolean failCharge, boolean allowedOutsideLocal, String webhookProvider) {
        return new PaymentProperties(new PaymentProperties.Gateway("mock"), new PaymentProperties.Mock(failCharge, allowedOutsideLocal), 3,
                new PaymentProperties.Webhook(webhookProvider, 300),
                new PaymentProperties.PortOne(null, null, null, "https://api.portone.io"));
    }

    /** PortOne 웹훅·API 설정 — 게이트웨이는 목 그대로, 허용 시각차 300초 */
    public static PaymentProperties portOneProperties(String webhookSecret, String apiSecret, String storeId) {
        return new PaymentProperties(new PaymentProperties.Gateway("mock"), new PaymentProperties.Mock(false, false), 3,
                new PaymentProperties.Webhook("portone", 300),
                new PaymentProperties.PortOne(webhookSecret, apiSecret, storeId, "https://api.portone.io"));
    }

    /** 카드 표시가 1234-**** 인 목 빌링키 */
    public static BillingKey billingKey(Long userId, String billingKeyValue) {
        return BillingKey.issue(userId, PgProvider.MOCK, billingKeyValue, "1234-****");
    }

    /** PortOne 결제(pay-1, 1,000,000 KRW)를 증빙으로 건 공간 범위 계약 — DRAFT */
    public static Contract portOneContract() {
        return new Contract(1L, "웨딩홀", EntitlementScope.WORKSPACE, List.of(), 1_000_000L, "KRW",
                LocalDateTime.now(), LocalDateTime.now().plusDays(30), EvidenceKind.PORTONE, "pay-1",
                new Contract.Terms(100, null, null, null, Set.of()), 1L);
    }
}
