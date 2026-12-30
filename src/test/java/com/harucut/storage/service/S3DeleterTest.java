package com.harucut.storage.service;

import com.harucut.common.utils.OpaqueTokens;
import com.harucut.storage.repository.S3DeletionRepository;
import com.harucut.storage.event.S3DeleteEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
@DisplayName("S3Deleter")
class S3DeleterTest {

    private static final String KEY = "uploads/users/AbCdEf12Gh/fourcuts/photo1.png";
    private static final String OTHER = "uploads/users/AbCdEf12Gh/fourcuts/photo2.png";
    private static final String EXTERNAL_URL = "https://cdn.example.com/stickers/heart.png";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 9, 0);

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private S3DeletionRepository deletionRepository;

    private S3Deleter s3Deleter;

    @BeforeEach
    void setUp() {
        s3Deleter = new S3Deleter(eventPublisher, deletionRepository,
                Clock.fixed(Instant.parse("2026-12-01T09:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("null·빈 값·외부 URL을 거르고 중복을 제거해 이벤트로 발행한다")
    void filtersAndDeduplicates() {
        given(deletionRepository.schedule(eq(KEY), anyString(), any(), any())).willReturn(1);
        s3Deleter.deleteAfterCommit(Arrays.asList(KEY, null, "  ", EXTERNAL_URL, KEY));

        ArgumentCaptor<S3DeleteEvent> captor = ArgumentCaptor.forClass(S3DeleteEvent.class);
        then(eventPublisher).should().publishEvent(captor.capture());
        assertThat(captor.getValue().keys()).containsExactly(KEY);
        // 같은 트랜잭션에 삭제 예약 행 — key 하나에 한 번
        then(deletionRepository).should().schedule(eq(KEY), eq(OpaqueTokens.hash(KEY)), any(), any());
        then(deletionRepository).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("이미 예약된 key(재시도 중·상한을 넘어 남긴 것)는 첫 시도 이벤트에 넣지 않는다 — 그 행의 상태를 따른다")
    void existingReservationIsNotFirstAttempt() {
        given(deletionRepository.schedule(eq(KEY), anyString(), any(), any())).willReturn(0);
        given(deletionRepository.schedule(eq(OTHER), anyString(), any(), any())).willReturn(1);

        s3Deleter.deleteAfterCommit(List.of(KEY, OTHER));

        ArgumentCaptor<S3DeleteEvent> captor = ArgumentCaptor.forClass(S3DeleteEvent.class);
        then(eventPublisher).should().publishEvent(captor.capture());
        assertThat(captor.getValue().keys()).containsExactly(OTHER);
    }

    @Test
    @DisplayName("예약 행: 첫 재시도는 5분 뒤 — 커밋 직후 리스너의 첫 시도와 배치가 겹치지 않게")
    void firstRetryIsAfterFirstBackoff() {
        given(deletionRepository.schedule(eq(KEY), anyString(), any(), any())).willReturn(1);

        s3Deleter.deleteAfterCommit(List.of(KEY));

        then(deletionRepository).should().schedule(KEY, OpaqueTokens.hash(KEY), NOW.plusMinutes(5), NOW);
    }

    @Test
    @DisplayName("재삭제 예약: 지금 지우는 예약에 더해 관리 key 마다 재삭제 시각을 건다 — 비관리 key·중복은 건드리지 않는다")
    void armsRedeleteForManagedKeys() {
        given(deletionRepository.schedule(anyString(), anyString(), any(), any())).willReturn(1);

        s3Deleter.deleteAfterCommit(Arrays.asList(KEY, EXTERNAL_URL, null, KEY, OTHER), Duration.ofHours(6));

        then(deletionRepository).should().armRedelete(OpaqueTokens.hash(KEY), NOW.plusHours(6), NOW);
        then(deletionRepository).should().armRedelete(OpaqueTokens.hash(OTHER), NOW.plusHours(6), NOW);
        then(deletionRepository).should(times(2)).armRedelete(anyString(), any(), any());
        ArgumentCaptor<S3DeleteEvent> captor = ArgumentCaptor.forClass(S3DeleteEvent.class);
        then(eventPublisher).should().publishEvent(captor.capture());
        assertThat(captor.getValue().keys()).containsExactly(KEY, OTHER);
    }

    @Test
    @DisplayName("업로드 책임: 잡을 때는 lease 뒤로 예약만 하고(이벤트 없음), 풀 때는 key 해시로 행을 지운다")
    void holdAndRelease() {
        s3Deleter.holdForUpload(KEY, Duration.ofHours(24));
        s3Deleter.release(KEY);

        then(deletionRepository).should().schedule(KEY, OpaqueTokens.hash(KEY), NOW.plusHours(24), NOW);
        then(deletionRepository).should().deleteByKeyHash(OpaqueTokens.hash(KEY));
        then(eventPublisher).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("미뤄 둔 key 를 지금 지운다: 책임 행이 있으면 차례만 당기고, 없으면 새로 예약한다 — 어느 쪽이든 첫 시도 이벤트를 낸다")
    void deleteHeldMakesDueOrSchedules() {
        given(deletionRepository.makeDue(OpaqueTokens.hash(KEY), NOW)).willReturn(1);
        given(deletionRepository.makeDue(OpaqueTokens.hash(OTHER), NOW)).willReturn(0);

        s3Deleter.deleteHeldAfterCommit(KEY);
        s3Deleter.deleteHeldAfterCommit(OTHER);

        then(deletionRepository).should(never()).schedule(eq(KEY), anyString(), any(), any());
        then(deletionRepository).should().schedule(OTHER, OpaqueTokens.hash(OTHER), NOW.plusMinutes(5), NOW);
        then(eventPublisher).should().publishEvent(new S3DeleteEvent(List.of(KEY)));
        then(eventPublisher).should().publishEvent(new S3DeleteEvent(List.of(OTHER)));
    }

    @Test
    @DisplayName("지울 관리 key가 하나도 없으면 이벤트를 발행하지 않는다")
    void nothingManagedNoPublish() {
        s3Deleter.deleteAfterCommit(Arrays.asList(null, "  ", EXTERNAL_URL));

        then(eventPublisher).shouldHaveNoInteractions();
        then(deletionRepository).shouldHaveNoInteractions();
    }
}
