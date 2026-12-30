package com.harucut.auth.password;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;

/** 재설정 증표 — 코드가 맞은 뒤 새 비밀번호를 넣을 때까지 10분, 한 번만 쓴다 */
@Repository
@RequiredArgsConstructor
public class PasswordResetRepository {

    private static final String TOKEN_PREFIX = "reset:token:";

    private static final Duration TOKEN_TTL = Duration.ofMinutes(10);

    private final StringRedisTemplate redisTemplate;

    /** 증표 → 계정 publicId. 주소가 아니라 바뀌지 않는 계정 id 에 묶는다(PasswordResetService). */
    public void saveToken(String token, String publicId) {
        redisTemplate.opsForValue().set(TOKEN_PREFIX + token, publicId, TOKEN_TTL);
    }

    public Optional<String> consumeToken(String token) {
        return Optional.ofNullable(redisTemplate.opsForValue().getAndDelete(TOKEN_PREFIX + token));
    }
}
