package com.harucut.storage.event;

import com.harucut.storage.service.S3DeletionAttempt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;

@ExtendWith(MockitoExtension.class)
@DisplayName("S3DeleteListener")
class S3DeleteListenerTest {

    @Mock
    private S3DeletionAttempt deletionAttempt;

    private S3DeleteListener listener;

    @BeforeEach
    void setUp() {
        listener = new S3DeleteListener(deletionAttempt, Runnable::run);
    }

    @Test
    @DisplayName("이벤트의 모든 key 를 첫 시도로 넘긴다")
    void attemptsAllKeys() {
        listener.on(new S3DeleteEvent(List.of("uploads/a.png", "uploads/b.png")));

        then(deletionAttempt).should().attemptFirst("uploads/a.png");
        then(deletionAttempt).should().attemptFirst("uploads/b.png");
    }

    @Test
    @DisplayName("하나가 예외여도 나머지는 지우고 예외를 전파하지 않는다 — 실행기 스레드를 죽이지 않는다")
    void bestEffortOnFailure() {
        willThrow(new RuntimeException("DB 장애")).given(deletionAttempt).attemptFirst("uploads/a.png");

        assertThatCode(() -> listener.on(new S3DeleteEvent(List.of("uploads/a.png", "uploads/b.png"))))
                .doesNotThrowAnyException();

        then(deletionAttempt).should().attemptFirst("uploads/b.png");
    }

    // 운영 구성(스레드 1·대기열 1,000)을 그대로 쓴다 — 커밋한 요청 스레드가 S3·DB 정리를 기다리지 않는다
    @Test
    @DisplayName("대기열(1,000)이 차면 첫 시도를 버리고 예외 없이 지나간다 — 예약 행이 남아 재시도 배치가 지운다. 정지 뒤 이벤트도 버린다")
    void dropsWhenQueueIsFullAndAfterStop() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        willAnswer(invocation -> {
            running.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).given(deletionAttempt).attemptFirst("uploads/blocker.png");
        S3DeleteListener real = new S3DeleteListener(deletionAttempt);
        try {
            real.on(new S3DeleteEvent(List.of("uploads/blocker.png")));
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 1_000; i++) {
                real.on(new S3DeleteEvent(List.of("uploads/queued.png")));
            }
            assertThatCode(() -> real.on(new S3DeleteEvent(List.of("uploads/dropped.png")))).doesNotThrowAnyException();
        } finally {
            release.countDown();
        }
        then(deletionAttempt).should(timeout(5000).times(1_000)).attemptFirst("uploads/queued.png");

        real.stop();
        assertThatCode(() -> real.on(new S3DeleteEvent(List.of("uploads/after-stop.png")))).doesNotThrowAnyException();
        then(deletionAttempt).should(never()).attemptFirst("uploads/dropped.png");
        then(deletionAttempt).should(after(200).never()).attemptFirst("uploads/after-stop.png");
    }

    @Test
    @DisplayName("주입한 실행기가 ExecutorService 가 아니면 정지는 아무것도 하지 않는다")
    void stopWithPlainExecutorIsNoop() {
        assertThatCode(listener::stop).doesNotThrowAnyException();

        listener.on(new S3DeleteEvent(List.of("uploads/a.png")));
        then(deletionAttempt).should().attemptFirst("uploads/a.png");
    }
}
