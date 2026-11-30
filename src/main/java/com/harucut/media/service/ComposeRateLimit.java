package com.harucut.media.service;

import com.harucut.config.RateLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 회원 한 사람이 10분에 새로 맡길 수 있는 개인 합성 수(2026-11-30 보안 점검). 합성 하나가 Lambda 실행 한 번이라, 상한이 없으면
 * 한 계정의 반복 접수가 비용과 다른 사람의 대기 시간을 늘린다. 한 번 찍고 프레임을 바꿔 다시 만드는 정도는 넉넉히 들어간다.
 * 멱등 재생은 세지 않는다(ComposeService). Redis 가 죽으면 허용한다(RateLimiter — fail-open).
 */
@Component
public class ComposeRateLimit {

    static final Duration WINDOW = Duration.ofMinutes(10);

    private final RateLimiter rateLimiter;
    private final int perUser;

    public ComposeRateLimit(RateLimiter rateLimiter, @Value("${media.compose.per-user-per-10m:30}") int perUser) {
        this.rateLimiter = rateLimiter;
        this.perUser = perUser;
    }

    public boolean tryAcquire(String publicId) {
        return rateLimiter.tryAcquire("compose-user", publicId, perUser, WINDOW);
    }
}
