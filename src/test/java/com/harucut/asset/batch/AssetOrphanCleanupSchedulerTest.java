package com.harucut.asset.batch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("AssetOrphanCleanupScheduler")
class AssetOrphanCleanupSchedulerTest {

    @Mock
    private AssetOrphanCleaner cleaner;

    @InjectMocks
    private AssetOrphanCleanupScheduler scheduler;

    @Test
    @DisplayName("실행마다 정리를 한 번 돌린다")
    void runsCleanerOnce() {
        given(cleaner.run()).willReturn(3);

        scheduler.run();

        then(cleaner).should().run();
    }

    @Test
    @DisplayName("정리가 실패해도 예외를 밖으로 내지 않는다 — 스케줄러 스레드가 죽지 않고 다음 실행이 이어서 본다")
    void swallowsFailure() {
        given(cleaner.run()).willThrow(new IllegalStateException("DB 끊김"));

        assertThatCode(scheduler::run).doesNotThrowAnyException();
        then(cleaner).should().run();
    }
}
