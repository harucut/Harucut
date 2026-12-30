package com.harucut.media.compose;

import com.harucut.support.ComposeFixtures;
import com.harucut.media.service.ComposeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.inOrder;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.after;

// 워커의 계약이 비동기 전환으로 바뀌었다: 이제 Job을 끝내지 않는다.
// 선점하고 Lambda에 접수시키는 데까지가 전부고, DONE/FAILED는 ComposeResultConsumer가 찍는다.
// 그래서 이 테스트의 대부분은 "무엇을 하는가"가 아니라 "무엇을 하지 않는가"를 본다
@ExtendWith(MockitoExtension.class)
@DisplayName("ComposeWorker")
class ComposeWorkerTest {

    private static final Long JOB_ID = 5L;
    private static final Duration STALE_AFTER = Duration.ofMinutes(10);

    @Mock
    private LambdaComposeExecutor composeExecutor;

    @Mock
    private ComposeService composeService;

    private ComposeWorker worker;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        // 지표는 목이 아니라 진짜다 — SimpleMeterRegistry 는 의존성 없이 값을 그대로 들고 있어서
        // "접수가 실제로 세어졌는가"를 확인할 수 있다
        registry = new SimpleMeterRegistry();
        worker = new ComposeWorker(composeExecutor, composeService,
                new ComposeMetrics(registry), STALE_AFTER, Runnable::run);
    }

    @Test
    @DisplayName("선점한 뒤 실행기에 넘기고 끝난다 — 결과는 기록하지 않는다")
    void claimsThenHandsOffToExecutor() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(1);

        worker.handle(event());

        InOrder order = inOrder(composeExecutor, composeService);
        // 선점이 먼저다. 반대면 통지가 먼저 돌아와 아직 도장 안 찍힌 Job을 만난다
        order.verify(composeService).claim(JOB_ID, STALE_AFTER);
        // 선점에서 받은 시도 번호를 실어 넘긴다 — 실패 통지가 지금 시도인지 서버가 대조한다(R5 D09)
        order.verify(composeExecutor).execute(event().withAttempt(1));
        // 여기서 completeJob을 부르면 아직 그리지도 않은 Job이 DONE이 된다 —
        // 비동기 invoke는 "접수했다"는 뜻일 뿐이다
        then(composeService).shouldHaveNoMoreInteractions();   // 선점 말고는 부르지 않는다 — completeJob·failJob 의 어느 오버로드도
    }

    @Test
    @DisplayName("접수가 실패해도 FAILED로 적지 않는다 — PENDING으로 둬야 재실행이 줍는다")
    void acceptanceFailureLeavesJobPending() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(1);
        willThrow(new IllegalStateException("Lambda 접수 실패 (status=500)"))
                .given(composeExecutor).execute(any());

        // 예외가 밖으로 새면 전용 스레드나 스케줄러 루프가 그걸 뒤집어쓴다
        assertThatCode(() -> worker.handle(event())).doesNotThrowAnyException();

        then(composeService).shouldHaveNoMoreInteractions();   // 선점 말고는 부르지 않는다 — completeJob·failJob 의 어느 오버로드도
    }

    @Test
    @DisplayName("선점에 실패하면 아무것도 하지 않는다 — 이벤트와 재실행이 같은 Job을 밀어 넣어도 한 번만 돈다")
    void skipsWhenAlreadyClaimed() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(null);

        worker.handle(event());

        then(composeExecutor).shouldHaveNoInteractions();
        then(composeService).shouldHaveNoMoreInteractions();   // 선점 말고는 부르지 않는다 — completeJob·failJob 의 어느 오버로드도
    }

    @Test
    @DisplayName("재실행도 이벤트와 같은 문을 지난다 — 선점을 거쳐 접수한다")
    void rerunTakesSamePath() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(1);

        worker.rerun(event());

        InOrder order = inOrder(composeExecutor, composeService);
        order.verify(composeService).claim(JOB_ID, STALE_AFTER);
        order.verify(composeExecutor).execute(event().withAttempt(1));
    }

    // 지표가 있었다면 이번 사고(즉시 접수가 통째로 죽음)를 첫날 봤다.
    // dispatch{result="claimed"} 가 0 이고 skipped 만 오르는 것이 그 신호다
    @Test
    @DisplayName("접수 성공·건너뜀·실패가 각각 세어진다 — 이 지표가 조기 경보다")
    void countsEachDispatchOutcome() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(1, null, 2);
        willThrow(new IllegalStateException("접수 실패"))
                .given(composeExecutor).execute(any());

        worker.handle(event());   // claim true  -> executor 예외 -> failed
        worker.handle(event());   // claim false -> skipped

        assertThat(counter("harucut.compose.dispatch", "result", "failed")).isEqualTo(1);
        assertThat(counter("harucut.compose.dispatch", "result", "skipped")).isEqualTo(1);
        assertThat(counter("harucut.compose.dispatch", "result", "claimed"))
                .as("한 번도 안 오른 카운터도 0으로 보여야 한다 — 그래야 '0건'과 '미계측'이 구분된다")
                .isZero();
    }

    // 운영 구성(스레드 4·대기열 1,000)을 그대로 쓴다. 커밋한 요청 스레드가 선점·Lambda 호출을 기다리지 않는다
    @Test
    @DisplayName("접수 스레드 4개가 모두 막히고 대기열(1,000)이 차면 그 뒤 접수는 버린다 — 예외 없이, 재실행 배치 몫으로. 정지 뒤 이벤트도 버린다")
    void dropsWhenDispatchQueueIsFull() throws Exception {
        CountDownLatch busy = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        given(composeService.claim(JOB_ID, STALE_AFTER)).willAnswer(invocation -> {
            busy.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        });
        ComposeWorker real = new ComposeWorker(composeExecutor, composeService, new ComposeMetrics(registry), STALE_AFTER);
        try {
            for (int i = 0; i < 4; i++) {
                real.handle(event());
            }
            assertThat(busy.await(5, TimeUnit.SECONDS)).as("스레드 4개가 동시에 선점 중").isTrue();
            for (int i = 0; i < 1_000; i++) {
                real.handle(event());
            }
            for (int i = 0; i < 3; i++) {
                assertThatCode(() -> real.handle(event())).as("넘친 접수").doesNotThrowAnyException();
            }
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(10))
                .until(() -> counter("harucut.compose.dispatch", "result", "skipped") == 1_004);

        real.stop();
        assertThatCode(() -> real.handle(event())).as("정지 뒤 접수").doesNotThrowAnyException();
        then(composeService).should(after(200).times(1_004)).claim(JOB_ID, STALE_AFTER);
    }

    @Test
    @DisplayName("주입한 실행기가 ExecutorService 가 아니면 정지는 아무것도 하지 않는다")
    void stopWithPlainExecutorIsNoop() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(null);

        assertThatCode(worker::stop).doesNotThrowAnyException();

        worker.handle(event());
        assertThat(counter("harucut.compose.dispatch", "result", "skipped")).isEqualTo(1);
    }

    @Test
    @DisplayName("접수 시간은 성공·실패 모두 잰다 — 건너뛴 것은 재지 않는다")
    void recordsDispatchDuration() {
        given(composeService.claim(JOB_ID, STALE_AFTER)).willReturn(1, 2, null);
        willDoNothing().willThrow(new IllegalStateException("접수 실패")).given(composeExecutor).execute(any());

        worker.handle(event());
        worker.handle(event());
        worker.handle(event());

        assertThat(registry.get("harucut.compose.dispatch.duration").timer().count()).isEqualTo(2);
        assertThat(counter("harucut.compose.dispatch", "result", "claimed")).isEqualTo(1);
    }

    private double counter(String name, String tagKey, String tagValue) {
        return registry.get(name).tag(tagKey, tagValue).counter().count();
    }

    private static ComposeRequestedEvent event() {
        return ComposeFixtures.requested(JOB_ID);
    }
}
