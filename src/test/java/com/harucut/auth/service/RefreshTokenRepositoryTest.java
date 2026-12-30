package com.harucut.auth.service;

import com.harucut.auth.jwt.IssuedToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

/** 결과 문자열 → 타입 매핑만 본다. Lua 의 실제 동작은 실제 Redis 로 시험한다(RefreshSessionRedisTest) */
@ExtendWith(MockitoExtension.class)
class RefreshTokenRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    private static final IssuedToken CANDIDATE = new IssuedToken("candidate", Duration.ofDays(14));

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private RedisScript<List> rotateScript;

    @Mock
    private RedisScript<Long> createScript;

    @Mock
    private RedisScript<Long> revokeAllScript;

    private RefreshTokenRepository repository;

    @BeforeEach
    void setUp() {
        repository = new RefreshTokenRepository(redisTemplate, rotateScript, createScript, revokeAllScript,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /*
     * Redis 에 남는 키와 스크립트 인자의 자리 — 배포된 Lua 와 이미 저장된 세션이 이 모양에 기댄다.
     * 스크립트가 그 인자로 하는 일은 실제 Redis 로 본다(RefreshSessionRedisTest).
     */
    @Test
    @DisplayName("save: 세션 키·목록 키와 토큰, TTL(초), 세션, 지금(ms), 상한 10, 세션 키 접두사를 생성 스크립트에 넘긴다")
    void saveArguments() {
        repository.save("p", "s", CANDIDATE);

        then(redisTemplate).should().execute(createScript,
                List.of("REFRESH_TOKEN:USER:p:s", "REFRESH_SESSIONS:USER:p"),
                "candidate", "1209600", "s", String.valueOf(NOW.toEpochMilli()), "10", "REFRESH_TOKEN:USER:p:");
    }

    @Test
    @DisplayName("rotate: 세션 키·유예 키(내민 토큰)·목록 키와 내민 토큰, 새 토큰, TTL(초), 유예 10초, 세션, 지금(ms)을 회전 스크립트에 넘긴다")
    void rotateArguments() {
        given(redisTemplate.execute(eq(rotateScript), anyList(), any(Object[].class))).willReturn(List.of("ROTATED", "candidate"));

        repository.rotate("p", "s", "presented", CANDIDATE);

        then(redisTemplate).should().execute(rotateScript,
                List.of("REFRESH_TOKEN:USER:p:s", "REFRESH_GRACE:presented", "REFRESH_SESSIONS:USER:p"),
                "presented", "candidate", "1209600", "10", "s", String.valueOf(NOW.toEpochMilli()));
    }

    @Test
    @DisplayName("delete: 그 세션의 키를 지우고 사용자 세션 목록에서 그 세션만 뺀다")
    void deleteOneSession() {
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> sessions = mock(ZSetOperations.class);
        given(redisTemplate.opsForZSet()).willReturn(sessions);

        repository.delete("p", "s");

        then(redisTemplate).should().delete("REFRESH_TOKEN:USER:p:s");
        then(sessions).should().remove("REFRESH_SESSIONS:USER:p", "s");
    }

    @Test
    @DisplayName("deleteAll: 목록 키와 세션 키 접두사를 전체 회수 스크립트에 넘긴다")
    void deleteAllArguments() {
        repository.deleteAll("p");

        then(redisTemplate).should().execute(revokeAllScript, List.of("REFRESH_SESSIONS:USER:p"), "REFRESH_TOKEN:USER:p:");
    }

    @Test
    @DisplayName("ROTATED 면 스크립트가 저장한 새 토큰, GRACE 면 현재 토큰을 준다")
    void tokens() {
        assertThat(rotateReturning("ROTATED", "new")).isEqualTo(new RotationResult.Rotated("new"));
        assertThat(rotateReturning("GRACE", "current")).isEqualTo(new RotationResult.Graced("current"));
    }

    @Test
    @DisplayName("NO_SESSION·REUSE 면 토큰 없는 결과를 준다")
    void noToken() {
        assertThat(rotateReturning("NO_SESSION", "")).isInstanceOf(RotationResult.NoSession.class);
        assertThat(rotateReturning("REUSE", "")).isInstanceOf(RotationResult.ReuseDetected.class);
    }

    @Test
    @DisplayName("모르는 상태 문자열이면 조용히 통과시키지 않는다")
    void unknownStatus() {
        assertThatThrownBy(() -> rotateReturning("WAT", "")).isInstanceOf(IllegalStateException.class);
    }

    private RotationResult rotateReturning(String status, String token) {
        given(redisTemplate.execute(eq(rotateScript), anyList(), any(Object[].class)))
                .willReturn(List.of(status, token));
        return repository.rotate("p", "s", "presented", CANDIDATE);
    }
}
