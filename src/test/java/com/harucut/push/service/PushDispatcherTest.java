package com.harucut.push.service;

import static org.mockito.Mockito.timeout;
import static org.assertj.core.api.Assertions.assertThat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import com.harucut.push.repository.DeviceTokenRepository;
import com.harucut.push.sender.PushSender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

@DisplayName("푸시 디스패처")
class PushDispatcherTest {

    private final DeviceTokenRepository repository = mock(DeviceTokenRepository.class);
    private final PushSender sender = mock(PushSender.class);
    private final PushDispatcher dispatcher = new PushDispatcher(repository, sender, new NoopTransactionManager());

    @Test
    @DisplayName("계정의 기기로 보내고, 받지 않는 기기는 지운다")
    void sendsAndPrunes() {
        PushMessage message = PushMessage.of(PushType.PAYMENT_FAILED);
        given(repository.findTokensByUserId(1L)).willReturn(List.of("ExpoPushToken[a]", "ExpoPushToken[b]"));
        given(sender.send(List.of("ExpoPushToken[a]", "ExpoPushToken[b]"), message)).willReturn(Set.of("ExpoPushToken[b]"));

        dispatcher.dispatch(new PushRequestedEvent(1L, message));

        then(repository).should().deleteByTokens(Set.of("ExpoPushToken[b]"));
    }

    @Test
    @DisplayName("기기가 없으면 보내지 않고, 발송기 예외는 밖으로 내지 않는다")
    void noDevicesAndSwallows() {
        given(repository.findTokensByUserId(1L)).willReturn(List.of());
        dispatcher.dispatch(new PushRequestedEvent(1L, PushMessage.of(PushType.PAYMENT_FAILED)));
        then(sender).should(never()).send(any(), any());

        given(repository.findTokensByUserId(2L)).willReturn(List.of("ExpoPushToken[a]"));
        given(sender.send(any(), any())).willThrow(new IllegalStateException("boom"));
        dispatcher.dispatch(new PushRequestedEvent(2L, PushMessage.of(PushType.PAYMENT_FAILED)));
        then(repository).should(never()).deleteByTokens(any());
    }

    private static final class NoopTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @Test
    @DisplayName("받지 않는 기기가 없으면 아무것도 지우지 않는다")
    void nothingToPrune() {
        given(repository.findTokensByUserId(1L)).willReturn(List.of("ExpoPushToken[a]"));
        given(sender.send(any(), any())).willReturn(Set.of());

        dispatcher.dispatch(new PushRequestedEvent(1L, PushMessage.of(PushType.PAYMENT_FAILED)));

        then(sender).should().send(List.of("ExpoPushToken[a]"), PushMessage.of(PushType.PAYMENT_FAILED));
        then(repository).should(never()).deleteByTokens(any());
    }

    @Test
    @DisplayName("이벤트를 받으면 요청 스레드가 아니라 전용 스레드(push-dispatch)에서 보낸다")
    void dispatchesOffTheCallerThread() throws InterruptedException {
        AtomicBoolean onDispatchThread = new AtomicBoolean();
        given(repository.findTokensByUserId(1L)).willAnswer(invocation -> {
            onDispatchThread.set("push-dispatch".equals(Thread.currentThread().getName()));
            return List.of("ExpoPushToken[a]");
        });
        given(sender.send(any(), any())).willReturn(Set.of());

        dispatcher.on(new PushRequestedEvent(1L, PushMessage.of(PushType.PAYMENT_FAILED)));

        then(sender).should(timeout(5_000)).send(List.of("ExpoPushToken[a]"), PushMessage.of(PushType.PAYMENT_FAILED));
        assertThat(onDispatchThread).isTrue();
        dispatcher.shutdown();
    }

    @Test
    @DisplayName("대기열(1000)이 차면 넘친 요청은 버린다 — 호출자를 막지도 예외를 내지도 않고, 대기 중이던 것은 모두 보낸다")
    void dropsWhenQueueIsFull() throws InterruptedException {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger dispatched = new AtomicInteger();
        given(repository.findTokensByUserId(any())).willAnswer(invocation -> {
            dispatched.incrementAndGet();
            firstStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
            return List.of();
        });

        dispatcher.on(new PushRequestedEvent(0L, PushMessage.of(PushType.PAYMENT_FAILED)));
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        for (long userId = 1; userId <= 1_005; userId++) {
            dispatcher.on(new PushRequestedEvent(userId, PushMessage.of(PushType.PAYMENT_FAILED)));
        }
        release.countDown();
        dispatcher.shutdown();

        // 실행 중 1 + 대기열 1000 — 나머지 5건은 버려졌다
        assertThat(dispatched).hasValue(1_001);
        then(repository).should(never()).findTokensByUserId(1_001L);
        then(repository).should().findTokensByUserId(1_000L);
    }

    // 종료 대기 상한(10초)이 코드 상수라 이 시험은 10초가 걸린다 — 줄이려면 운영 코드에 주입 지점을 내야 해서 그대로 둔다
    @Test
    @DisplayName("종료: 10초를 기다려도 끝나지 않는 발송은 인터럽트로 끊는다 — 종료가 끝없이 매달리지 않는다")
    void shutdownInterruptsStuckSend() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch finished = new CountDownLatch(1);
        given(repository.findTokensByUserId(1L)).willReturn(List.of("ExpoPushToken[a]"));
        given(sender.send(any(), any())).willAnswer(invocation -> {
            started.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
            } finally {
                finished.countDown();
            }
            return Set.of();
        });
        dispatcher.on(new PushRequestedEvent(1L, PushMessage.of(PushType.PAYMENT_FAILED)));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        long before = System.nanoTime();
        dispatcher.shutdown();
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);

        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted).isTrue();
        assertThat(waitedMillis).isBetween(9_000L, 20_000L);
    }
}
