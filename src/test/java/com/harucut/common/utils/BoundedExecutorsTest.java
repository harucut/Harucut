package com.harucut.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("BoundedExecutors.dropping")
class BoundedExecutorsTest {

    @Test
    @DisplayName("스레드와 대기열이 다 차면 넘친 일은 실행하지 않고 onRejected 를 부른다 — 호출자를 막거나 예외를 내지 않는다")
    void dropsWhenFull() throws InterruptedException {
        AtomicInteger rejected = new AtomicInteger();
        List<String> ran = new CopyOnWriteArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        ExecutorService pool = BoundedExecutors.dropping(1, 1, runnable -> new Thread(runnable, "bounded-test"), rejected::incrementAndGet);
        try {
            pool.execute(() -> {
                started.countDown();
                await(release);
                ran.add("first");
                done.countDown();
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            pool.execute(() -> {
                ran.add("queued");
                done.countDown();
            });
            pool.execute(() -> ran.add("dropped-1"));
            pool.execute(() -> ran.add("dropped-2"));

            assertThat(rejected).hasValue(2);
            release.countDown();
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(ran).containsExactly("first", "queued");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("주어진 팩토리로 만든 스레드를 데몬으로 바꿔 쓴다 — JVM 종료를 붙잡지 않는다")
    void daemonThreadsFromFactory() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Thread[] worker = new Thread[1];
        // 팩토리가 일부러 비데몬으로 만들어 준다 — 새 스레드는 만든 스레드의 데몬 여부를 물려받으므로, 이렇게 해야 「바꿔 쓴다」가 드러난다
        ExecutorService pool = BoundedExecutors.dropping(1, 1, runnable -> {
            Thread thread = new Thread(runnable, "bounded-named");
            thread.setDaemon(false);
            return thread;
        }, () -> {
        });
        try {
            pool.execute(() -> {
                worker[0] = Thread.currentThread();
                done.countDown();
            });

            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker[0].getName()).isEqualTo("bounded-named");
            assertThat(worker[0].isDaemon()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("풀 크기는 고정(core = max = threads)이고 60초 쉬면 코어 스레드도 거둔다")
    void fixedSizeWithIdleTimeout() {
        ThreadPoolExecutor pool = (ThreadPoolExecutor) BoundedExecutors.dropping(3, 7, Thread::new, () -> {
        });
        try {
            assertThat(pool.getCorePoolSize()).isEqualTo(3);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(3);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(7);
            assertThat(pool.allowsCoreThreadTimeOut()).isTrue();
            assertThat(pool.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
