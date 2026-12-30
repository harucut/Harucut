package com.harucut.event.batch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

@DisplayName("EventRetentionScheduler — 매일 도는 보관 배치의 입구")
class EventRetentionSchedulerTest {

    private final EventRetentionService retentionService = mock(EventRetentionService.class);
    private final EventRetentionScheduler scheduler = new EventRetentionScheduler(retentionService);

    @Test
    @DisplayName("배치를 한 번 돌린다")
    void runs() {
        given(retentionService.run()).willReturn(new EventRetentionService.Result(3, 2, 1, 0));

        scheduler.run();

        then(retentionService).should().run();
    }

    @Test
    @DisplayName("배치가 실패해도 예외를 스케줄러 밖으로 내보내지 않는다 — 다음 실행(내일)이 이어서 본다")
    void swallowsFailure() {
        given(retentionService.run()).willThrow(new IllegalStateException("DB 끊김"));

        assertThatCode(scheduler::run).doesNotThrowAnyException();
    }
}
