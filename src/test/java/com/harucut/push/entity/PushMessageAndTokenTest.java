package com.harucut.push.entity;

import com.harucut.push.service.PushMessage;
import com.harucut.push.service.PushType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PushMessage · DeviceToken.mask")
class PushMessageAndTokenTest {

    @Test
    @DisplayName("data 에는 type 이 늘 들어가고 종류별 값이 붙는다")
    void dataAlwaysCarriesType() {
        assertThat(PushMessage.of(PushType.SUBSCRIPTION_EXPIRING).data()).containsExactly(Map.entry("type", "SUBSCRIPTION_EXPIRING"));
        assertThat(PushMessage.composeDone(7L).data()).containsOnly(Map.entry("type", "COMPOSE_DONE"), Map.entry("jobId", "7"));
        assertThat(PushMessage.composeFailed(7L, "UNKNOWN").data())
                .containsOnly(Map.entry("type", "COMPOSE_FAILED"), Map.entry("jobId", "7"), Map.entry("failureCode", "UNKNOWN"));
    }

    @Test
    @DisplayName("data 가 null 이면 type 만, 값이 null 인 항목은 뺀다 — 실패 코드 없는 합성 실패도 보낼 수 있다")
    void nullDataAndNullValues() {
        assertThat(new PushMessage(PushType.PAYMENT_FAILED, null).data()).containsExactly(Map.entry("type", "PAYMENT_FAILED"));
        assertThat(PushMessage.composeFailed(7L, null).data()).containsOnly(Map.entry("type", "COMPOSE_FAILED"), Map.entry("jobId", "7"));
    }

    @Test
    @DisplayName("data 는 넘긴 맵의 사본이고 고칠 수 없다, 호출자가 준 type 값은 그대로 둔다(같은 키는 뒤에 온 값)")
    void dataIsAnImmutableCopy() {
        Map<String, String> source = new HashMap<>(Map.of("jobId", "7", "type", "OVERRIDDEN"));
        PushMessage message = new PushMessage(PushType.COMPOSE_DONE, source);
        source.put("jobId", "8");

        assertThat(message.data()).containsEntry("jobId", "7").containsEntry("type", "OVERRIDDEN");
        assertThatThrownBy(() -> message.data().put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("토큰은 로그에 앞 8자와 말줄임만 — 8자보다 짧으면 있는 만큼, null 은 null")
    void mask() {
        assertThat(DeviceToken.mask("ExponentPushToken[aaaaaaaaaaaaaaaaaaaaaa]")).isEqualTo("Exponent…");
        assertThat(DeviceToken.mask("12345678")).isEqualTo("12345678…");
        assertThat(DeviceToken.mask("abc")).isEqualTo("abc…");
        assertThat(DeviceToken.mask("")).isEqualTo("…");
        assertThat(DeviceToken.mask(null)).isNull();
    }
}
