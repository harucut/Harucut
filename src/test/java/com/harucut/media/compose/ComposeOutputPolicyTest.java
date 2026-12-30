package com.harucut.media.compose;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 출력 계약 스위치(compose.output-contract) — 보류 영역이라 운영 코드는 그대로 두고 지금 동작만 고정한다
@DisplayName("ComposeOutputPolicy")
class ComposeOutputPolicyTest {

    @ParameterizedTest
    @ValueSource(ints = {ComposeOutputContract.LEGACY, ComposeOutputContract.VERIFIED_PAIR})
    @DisplayName("1(예전)과 2(검증한 쌍)만 받아 새 작업의 계약으로 돌려준다")
    void acceptsKnownContracts(int contract) {
        assertThat(new ComposeOutputPolicy(contract).contractForNewJobs()).isEqualTo(contract);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 3, -1})
    @DisplayName("그 밖의 값은 기동에서 죽는다 — 모르는 계약으로 작업을 접수하지 않는다")
    void rejectsUnknownContracts(int contract) {
        assertThatThrownBy(() -> new ComposeOutputPolicy(contract))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("compose.output-contract")
                .hasMessageContaining(String.valueOf(contract));
    }

    @Test
    @DisplayName("계약 상수는 저장·payload 에 실리는 값이다 — 1 과 2")
    void contractConstants() {
        assertThat(ComposeOutputContract.LEGACY).isEqualTo(1);
        assertThat(ComposeOutputContract.VERIFIED_PAIR).isEqualTo(2);
    }
}
