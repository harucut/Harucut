package com.harucut.push.sender;

import com.harucut.push.service.PushMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("로그 푸시 발송기")
class LogPushSenderTest {

    @Test
    @DisplayName("아무 데도 보내지 않고, 지울 기기도 없다고 답한다 — 기기 토큰은 그대로 남는다")
    void returnsNothingToPrune() {
        assertThat(new LogPushSender().send(List.of("ExponentPushToken[aaaaaaaaaaaaaaaaaaaaaa]", "short"), PushMessage.composeDone(7L)))
                .isEmpty();
        assertThat(new LogPushSender().send(List.of(), PushMessage.composeDone(7L))).isEmpty();
    }
}
