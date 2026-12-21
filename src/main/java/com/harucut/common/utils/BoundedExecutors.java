package com.harucut.common.utils;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

// 커밋 뒤 부수 작업(합성 접수·S3 첫 삭제)을 맡기는 전용 풀. 빈으로 두지 않는다 —
// Executor 빈이 생기면 Boot 의 기본 applicationTaskExecutor 가 빠진다
public final class BoundedExecutors {

    private BoundedExecutors() {
    }

    /**
     * 고정 크기·유한 대기열·데몬 스레드. 60초 쉬면 스레드를 거두고, 대기열이 차면 버리면서 onRejected 를 부른다 —
     * 버린 일은 호출자의 재시도 배치가 이어 간다.
     */
    public static ExecutorService dropping(int threads, int queueCapacity, ThreadFactory threadFactory, Runnable onRejected) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = threadFactory.newThread(runnable);
                    thread.setDaemon(true);
                    return thread;
                },
                (runnable, executor) -> onRejected.run());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
}
