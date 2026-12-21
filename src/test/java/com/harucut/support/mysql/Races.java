package com.harucut.support.mysql;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// 실제 MySQL 동시성 시험의 공통 뼈대 — 잠금을 잡아 둔 채 요청을 출발시키고 푼다
final class Races {

    private Races() {
    }

    /**
     * lock 으로 행을 잡아 둔 채(커밋 전) 두 요청을 출발시키고, 둘 다 기다리는 중에(1초 뒤) 푼다.
     * 실패한 요청의 예외 목록을 돌려준다.
     */
    static List<Throwable> raceBehind(PlatformTransactionManager transactionManager, Runnable lock, Runnable a, Runnable b)
            throws Exception {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> {
            lock.run();
            locked.countDown();
            await(release);
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Throwable> first = CompletableFuture.supplyAsync(() -> attempt(a));
        CompletableFuture<Throwable> second = CompletableFuture.supplyAsync(() -> attempt(b));
        Thread.sleep(1000);
        release.countDown();
        holder.get(20, TimeUnit.SECONDS);

        List<Throwable> failures = new ArrayList<>();
        for (CompletableFuture<Throwable> f : List.of(first, second)) {
            Throwable failure = f.get(30, TimeUnit.SECONDS);
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    /** 실행하고, 던진 RuntimeException 을 값으로 돌려준다(성공이면 null) */
    static Throwable attempt(Runnable action) {
        try {
            action.run();
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    /** 최대 20초 기다린다 */
    static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
