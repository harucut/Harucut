package com.harucut.common.utils;

import com.harucut.common.exception.GlobalErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PageRequests")
class PageRequestsTest {

    @Test
    @DisplayName("경계 — page 0·size 1 은 받고, page -1·size 0 은 GEN-002")
    void bounds() {
        assertThat(PageRequests.of(0, 1)).isEqualTo(PageRequest.of(0, 1));
        assertThat(PageRequests.of(3, 20)).isEqualTo(PageRequest.of(3, 20));
        assertCode(() -> PageRequests.of(-1, 10), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> PageRequests.of(0, 0), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    // 상한을 두면 동작이 바뀐다(공지·결제 내역·약관 동의 이력·내 사진 목록이 이 값을 그대로 쓴다) — 지금 동작을 고정해 둔다
    @Test
    @DisplayName("size 에 상한이 없다 — 아주 큰 값도 그대로 Pageable 이 된다")
    void noUpperBoundOnSize() {
        assertThat(PageRequests.of(0, 100_000).getPageSize()).isEqualTo(100_000);
        assertThat(PageRequests.of(0, Integer.MAX_VALUE).getPageSize()).isEqualTo(Integer.MAX_VALUE);
    }
}
