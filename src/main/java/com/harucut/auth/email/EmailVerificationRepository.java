package com.harucut.auth.email;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Locale;

/** 「이 주소는 인증됨」 표시 — 코드가 맞은 뒤 가입을 마칠 때까지 10분 둔다 */
@Repository
@RequiredArgsConstructor
public class EmailVerificationRepository {

    private static final String VERIFIED_PREFIX = "email:verified:";

    private static final Duration VERIFIED_TTL = Duration.ofMinutes(10);

    private static final String VERIFIED_VALUE = "VERIFIED";

    private final StringRedisTemplate redisTemplate;

    public void markVerified(String email) {
        redisTemplate.opsForValue()
                .set(key(email), VERIFIED_VALUE, VERIFIED_TTL);
    }

    public boolean isVerified(String email) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(key(email)));
    }

    public void removeVerified(String email) {
        redisTemplate.delete(key(email));
    }

    private static String key(String email) {
        return VERIFIED_PREFIX + email.toLowerCase(Locale.ROOT);
    }
}
