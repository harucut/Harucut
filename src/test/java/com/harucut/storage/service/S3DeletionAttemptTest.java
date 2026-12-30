package com.harucut.storage.service;

import com.harucut.common.utils.OpaqueTokens;
import com.harucut.storage.repository.S3DeletionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;

// 통합 시험(S3DeletionIntegrationTest)이 행의 흐름을 본다. 여기서는 그 시험이 만들기 어려운 것 — S3·DB 예외 경로와 백오프 표 — 을 고정한다
@ExtendWith(MockitoExtension.class)
@DisplayName("S3DeletionAttempt — 예외 경로")
class S3DeletionAttemptTest {

    private static final String KEY = "uploads/users/AbCdEf12Gh/frames/a.png";
    private static final String HASH = OpaqueTokens.hash(KEY);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 9, 0);
    private static final LocalDateTime SEEN = NOW.minusMinutes(1);

    @Mock private FileStorageService fileStorageService;
    @Mock private S3DeletionRepository repository;
    @Mock private PlatformTransactionManager transactionManager;

    private S3DeletionAttempt attempt;

    @BeforeEach
    void setUp() {
        attempt = new S3DeletionAttempt(fileStorageService, repository, transactionManager,
                Clock.fixed(Instant.parse("2026-12-01T09:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("S3 삭제가 실패하면 false — 실패 횟수 기준 백오프 뒤로 다음 시각을, 예외 종류·문구를 사유로 남긴다")
    void s3FailureRecordsBackoffAndReason() {
        willThrow(S3Exception.builder().message("Access Denied").statusCode(403).build()).given(fileStorageService).delete(KEY);

        assertThat(attempt.attempt(KEY, 0, SEEN)).isFalse();
        assertThat(attempt.attempt(KEY, 2, SEEN)).isFalse();

        then(repository).should().recordFailure(HASH, 0, SEEN, NOW.plusMinutes(5), "S3Exception: Access Denied", NOW);
        then(repository).should().recordFailure(HASH, 2, SEEN, NOW.plusHours(1), "S3Exception: Access Denied", NOW);
        then(repository).should(never()).rearmForRedelete(anyString(), any(), any());
        then(repository).should(never()).deleteIfSchedule(anyString(), any());
    }

    @Test
    @DisplayName("사유는 500자(last_error 컬럼)로 자른다 — 딱 500자는 그대로, 문구 없는 예외는 「종류: null」")
    void reasonTruncatedTo500() {
        willThrow(new IllegalStateException("x".repeat(600)))
                .willThrow(new IllegalStateException("y".repeat(500 - "IllegalStateException: ".length())))
                .willThrow(new IllegalStateException())
                .given(fileStorageService).delete(KEY);

        attempt.attempt(KEY, 0, SEEN);
        attempt.attempt(KEY, 0, SEEN);
        attempt.attempt(KEY, 0, SEEN);

        String prefix = "IllegalStateException: ";
        then(repository).should().recordFailure(HASH, 0, SEEN, NOW.plusMinutes(5),
                prefix + "x".repeat(500 - prefix.length()), NOW);
        then(repository).should().recordFailure(HASH, 0, SEEN, NOW.plusMinutes(5),
                prefix + "y".repeat(500 - prefix.length()), NOW);
        then(repository).should().recordFailure(HASH, 0, SEEN, NOW.plusMinutes(5), prefix + "null", NOW);
    }

    @Test
    @DisplayName("실패 기록마저 실패해도(DB 장애) 예외를 올리지 않는다 — 커밋 뒤 단계가 500 이 되지 않게. 행이 남아 배치가 다시 본다")
    void failureBookkeepingFailureIsSwallowed() {
        willThrow(new RuntimeException("S3 down")).given(fileStorageService).delete(KEY);
        given(repository.recordFailure(anyString(), anyInt(), any(), any(), anyString(), any()))
                .willThrow(new IllegalStateException("DB down"));

        assertThatCode(() -> assertThat(attempt.attempt(KEY, 7, SEEN)).isFalse()).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("지운 뒤 행 정리가 실패해도 지운 것은 지운 것이다(true) — 트랜잭션을 못 열어도, 정리 쿼리가 터져도")
    void cleanupFailureAfterDeleteIsSwallowed() {
        given(transactionManager.getTransaction(any())).willThrow(new CannotCreateTransactionException("풀 고갈")).willReturn(null);
        given(repository.rearmForRedelete(HASH, SEEN, NOW)).willThrow(new IllegalStateException("DB down"));

        assertThat(attempt.attempt(KEY, 0, SEEN)).as("트랜잭션을 못 열었다").isTrue();
        assertThat(attempt.attempt(KEY, 0, SEEN)).as("정리 쿼리가 터졌다").isTrue();
    }

    @Test
    @DisplayName("지운 뒤: 재삭제가 걸린 행은 재무장만 하고, 아니면 본 일정 그대로인 행만 지운다")
    void rearmsOrDeletesRow() {
        given(repository.rearmForRedelete(HASH, SEEN, NOW)).willReturn(1, 0);

        assertThat(attempt.attempt(KEY, 0, SEEN)).isTrue();
        then(repository).should(never()).deleteIfSchedule(anyString(), any());

        assertThat(attempt.attempt(KEY, 0, SEEN)).isTrue();
        then(repository).should().deleteIfSchedule(HASH, SEEN);
    }

    @Test
    @DisplayName("백오프 표: 5분·15분·1시간·3시간·6시간·12시간·24시간, 그 뒤는 24시간 — 상한 8회")
    void backoffTable() {
        assertThat(java.util.stream.IntStream.rangeClosed(1, 9).mapToObj(S3DeletionAttempt::backoff))
                .containsExactly(Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(3),
                        Duration.ofHours(6), Duration.ofHours(12), Duration.ofHours(24), Duration.ofHours(24), Duration.ofHours(24));
        assertThat(attempt.maxAttempts()).isEqualTo(8);
    }
}
