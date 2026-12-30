package com.harucut.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DisplayName("RateLimiter")
class RateLimiterTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final RedisScript<Long> script = mock(RedisScript.class);
    private final RateLimiter rateLimiter = new RateLimiter(redisTemplate, script);

    @Test
    @DisplayName("창 안의 횟수가 한도 이하면 허용, 넘으면 거절 — 키는 rate:<버킷>:<대상>, 창 길이는 밀리초 문자열")
    void limit() {
        given(redisTemplate.execute(script, List.of("rate:inquiry:203.0.113.7"), "60000")).willReturn(5L, 6L);

        assertThat(rateLimiter.tryAcquire("inquiry", "203.0.113.7", 5, Duration.ofMinutes(1))).isTrue();
        assertThat(rateLimiter.tryAcquire("inquiry", "203.0.113.7", 5, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    @DisplayName("Redis 가 값을 주지 않거나(null) 실패하면 허용한다(fail-open)")
    void failOpen() {
        given(redisTemplate.execute(script, List.of("rate:a:b"), "1000")).willReturn(null);
        assertThat(rateLimiter.tryAcquire("a", "b", 1, Duration.ofSeconds(1))).isTrue();

        given(redisTemplate.execute(script, List.of("rate:a:c"), "1000")).willThrow(new QueryTimeoutException("redis down"));
        assertThat(rateLimiter.tryAcquire("a", "c", 1, Duration.ofSeconds(1))).isTrue();
    }
}
