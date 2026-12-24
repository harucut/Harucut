package com.harucut.auth.email;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/** 메일로 보낸 코드 — 쓰임새별 키에 5분 둔다 */
@Repository
@RequiredArgsConstructor
public class EmailCodeRepository {

    private static final Duration CODE_TTL = Duration.ofMinutes(5);

    private final StringRedisTemplate redisTemplate;

    public void save(EmailCodePurpose purpose, String email, String code) {
        redisTemplate.opsForValue().set(key(purpose, email), code, CODE_TTL);
    }

    public Optional<String> find(EmailCodePurpose purpose, String email) {
        return Optional.ofNullable(redisTemplate.opsForValue().get(key(purpose, email)));
    }

    public void remove(EmailCodePurpose purpose, String email) {
        redisTemplate.delete(key(purpose, email));
    }

    private static String key(EmailCodePurpose purpose, String email) {
        return purpose.keyPrefix() + email.toLowerCase(Locale.ROOT);
    }
}
