package com.harucut.subscription.store;

import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.store.config.StoreMockGuard;
import com.harucut.subscription.store.config.StoreProperties;
import com.harucut.subscription.store.verifier.AppStoreNotification;
import com.harucut.subscription.store.verifier.MockStoreVerifier;
import com.harucut.subscription.store.verifier.StoreVerificationException;
import com.harucut.subscription.store.verifier.UnavailablePlayStoreVerifier;
import com.harucut.subscription.store.verifier.VerifiedPurchase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("스토어 검증기·설정 — 단위")
class StoreVerifierUnitsTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 7, 22, 10, 0);
    private final MockStoreVerifier mock = new MockStoreVerifier(JsonMapper.builder().build(), Clock.systemDefaultZone());

    @Test
    @DisplayName("목 검증기 기동 가드 — mock 이면 허용 표시가 있어야 뜨고, real 이면 허용 표시와 상관없이 뜬다")
    void storeMockGuard() {
        assertThatThrownBy(() -> new StoreMockGuard(properties("mock", false)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Mock store verifier");
        assertThatCode(() -> new StoreMockGuard(properties("mock", true))).doesNotThrowAnyException();
        assertThatCode(() -> new StoreMockGuard(properties("real", false))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("구글 실검증 자리 — 조용히 통과시키지 않고 어떤 구매든 검증 실패로 거절한다")
    void unavailablePlayVerifier() {
        assertThatThrownBy(() -> new UnavailablePlayStoreVerifier().verify("harucut.plus.monthly", "any-token"))
                .isInstanceOf(StoreVerificationException.class).hasMessage("Google Play 검증기 미구성");
    }

    @Test
    @DisplayName("상품 설정이 없으면(null) 빈 맵, 있으면 고칠 수 없는 사본")
    void storeProductsCopy() {
        assertThat(new StoreProperties("mock", new StoreProperties.Mock(false), null, null, null, 3).products()).isEmpty();

        Map<String, PlanTier> source = new HashMap<>(Map.of("harucut.plus.monthly", PlanTier.PLUS));
        StoreProperties properties = new StoreProperties("mock", new StoreProperties.Mock(false), source, null, null, 3);
        source.put("harucut.pro.monthly", PlanTier.PRO);

        assertThat(properties.products()).containsExactly(Map.entry("harucut.plus.monthly", PlanTier.PLUS));
        assertThatThrownBy(() -> properties.products().put("x", PlanTier.PRO)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("구매 상태 — 환불이 가장 먼저, 다음 만료(기한 정각 포함), 다음 결제 재시도, 남으면 자동갱신 여부")
    void statusAt() {
        LocalDateTime expires = NOW.plusDays(1);

        assertThat(purchase(expires, true, true, true).statusAt(NOW)).isEqualTo(StorePurchaseStatus.REVOKED);
        assertThat(purchase(expires, true, false, true).statusAt(expires)).isEqualTo(StorePurchaseStatus.EXPIRED);
        assertThat(purchase(expires, true, false, true).statusAt(expires.plusSeconds(1))).isEqualTo(StorePurchaseStatus.EXPIRED);
        assertThat(purchase(expires, true, false, true).statusAt(expires.minusSeconds(1))).isEqualTo(StorePurchaseStatus.PAST_DUE);
        assertThat(purchase(expires, true, false, false).statusAt(NOW)).isEqualTo(StorePurchaseStatus.ACTIVE);
        assertThat(purchase(expires, false, false, false).statusAt(NOW)).isEqualTo(StorePurchaseStatus.CANCELED);
    }

    @Test
    @DisplayName("withSignedAt 은 서명 시각만 바꾼 사본을 준다")
    void withSignedAt() {
        VerifiedPurchase original = purchase(NOW.plusDays(1), true, false, false);

        VerifiedPurchase moved = original.withSignedAt(NOW.plusHours(1));

        assertThat(moved.signedAt()).isEqualTo(NOW.plusHours(1));
        assertThat(moved.withSignedAt(original.signedAt())).isEqualTo(original);
    }

    @Test
    @DisplayName("목 증빙 — 앱스토어 거래는 storeKey·productId·expiresAt 이 필요하고, 나머지는 기본값(자동갱신 켬·환불 아님·재시도 아님·샌드박스·계정 표시 없음)")
    void mockTransactionDefaults() {
        VerifiedPurchase verified = mock.verifyTransaction(
                "mock:{\"storeKey\":\"tx-1\",\"productId\":\"harucut.plus.monthly\",\"expiresAt\":\"2026-12-01T00:00:00\",\"signedAt\":\"2026-11-01T00:00:00\"}");

        assertThat(verified).isEqualTo(new VerifiedPurchase(StorePlatform.APP_STORE, "tx-1", "harucut.plus.monthly",
                LocalDateTime.of(2026, 12, 1, 0, 0), true, false, false, StoreEnvironment.SANDBOX, null, LocalDateTime.of(2026, 11, 1, 0, 0)));

        VerifiedPurchase full = mock.verifyTransaction("mock:{\"storeKey\":\"tx-2\",\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\","
                + "\"autoRenew\":false,\"revoked\":true,\"billingRetry\":true,\"accountToken\":\"acct\",\"signedAt\":\"2026-11-01T00:00:00\"}");
        assertThat(full.autoRenew()).isFalse();
        assertThat(full.revoked()).isTrue();
        assertThat(full.billingRetry()).isTrue();
        assertThat(full.accountToken()).isEqualTo("acct");
    }

    @Test
    @DisplayName("목 증빙 — 서명 시각이 없으면 검증한 지금(JVM 시계)이다")
    void mockSignedAtDefaultsToNow() {
        LocalDateTime before = LocalDateTime.now();

        VerifiedPurchase verified = mock.verifyTransaction("mock:{\"storeKey\":\"tx-1\",\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\"}");

        assertThat(verified.signedAt()).isBetween(before, LocalDateTime.now());
    }

    @Test
    @DisplayName("목 증빙 거절 — mock: 으로 시작하지 않음·null·JSON 아님·필수 값 없음. 앱스토어는 storeKey 가 없으면 거절")
    void mockRejects() {
        assertThatThrownBy(() -> mock.verifyTransaction("forged")).isInstanceOf(StoreVerificationException.class);
        assertThatThrownBy(() -> mock.verifyTransaction(null)).isInstanceOf(StoreVerificationException.class);
        assertThatThrownBy(() -> mock.verifyTransaction("mock:{not json")).isInstanceOf(StoreVerificationException.class)
                .hasMessage("목 증빙 JSON 이 아니다");
        assertThatThrownBy(() -> mock.verifyTransaction("mock:{\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\"}"))
                .isInstanceOf(StoreVerificationException.class);
        assertThatThrownBy(() -> mock.verifyTransaction("mock:{\"storeKey\":\"tx\",\"expiresAt\":\"2026-12-01T00:00:00\"}"))
                .isInstanceOf(StoreVerificationException.class);
        assertThatThrownBy(() -> mock.verifyTransaction("mock:{\"storeKey\":\"tx\",\"productId\":\"p\"}"))
                .isInstanceOf(StoreVerificationException.class);
    }

    @Test
    @DisplayName("목 증빙 — 구글은 storeKey 가 없으면 토큰 문자열 자체가 열쇠고, 있으면 그 값을 쓴다")
    void mockPlayKey() {
        String token = "mock:{\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\"}";

        assertThat(mock.verify("p", token).storeKey()).isEqualTo(token);
        assertThat(mock.verify("p", token).platform()).isEqualTo(StorePlatform.PLAY_STORE);
        assertThat(mock.verify("p", "mock:{\"storeKey\":\"k\",\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\"}").storeKey()).isEqualTo("k");
    }

    @Test
    @DisplayName("목 알림 — 거래·subtype·autoRenew 가 없으면 null, 있으면 읽는다")
    void mockNotification() {
        assertThat(mock.verifyNotification("mock:{\"notificationId\":\"n-1\",\"type\":\"TEST\"}"))
                .isEqualTo(new AppStoreNotification("n-1", "TEST", null, null, null));

        AppStoreNotification full = mock.verifyNotification("mock:{\"notificationId\":\"n-2\",\"type\":\"DID_CHANGE_RENEWAL_STATUS\","
                + "\"subtype\":\"AUTO_RENEW_DISABLED\",\"autoRenew\":false,"
                + "\"transaction\":{\"storeKey\":\"tx-1\",\"productId\":\"p\",\"expiresAt\":\"2026-12-01T00:00:00\",\"signedAt\":\"2026-11-01T00:00:00\"}}");
        assertThat(full.subtype()).isEqualTo("AUTO_RENEW_DISABLED");
        assertThat(full.autoRenew()).isFalse();
        assertThat(full.transaction().storeKey()).isEqualTo("tx-1");
        assertThat(full.transaction().platform()).isEqualTo(StorePlatform.APP_STORE);
    }

    private static StoreProperties properties(String verifier, boolean mockAllowed) {
        return new StoreProperties(verifier, new StoreProperties.Mock(mockAllowed), Map.of(), null, null, 3);
    }

    private static VerifiedPurchase purchase(LocalDateTime expiresAt, boolean autoRenew, boolean revoked, boolean billingRetry) {
        return new VerifiedPurchase(StorePlatform.APP_STORE, "tx-1", "harucut.plus.monthly", expiresAt, autoRenew, revoked, billingRetry,
                StoreEnvironment.SANDBOX, null, NOW.minusDays(1));
    }
}
