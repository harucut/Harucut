package com.harucut.event.batch;

import com.harucut.asset.repository.AssetRepository;
import com.harucut.booth.entity.BoothDevice;
import com.harucut.booth.enums.BoothDeviceStatus;
import com.harucut.booth.repository.BoothDeviceRepository;
import com.harucut.event.entity.Event;
import com.harucut.event.enums.EventStatus;
import com.harucut.event.repository.EventRepository;
import com.harucut.export.service.ExportService;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.service.ComposeService;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.result.repository.ResultAccessRepository;
import com.harucut.storage.service.S3Deleter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/*
 * 보관 배치의 갈래 — 배치 크기를 넘는 결과, 그사이 지워진 행사·사진, 한 행사의 실패 격리처럼 통합 시험(EventRetentionIntegrationTest)이
 * 만들기 어려운 순간을 저장소 목으로 고정한다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("EventRetentionService — 보관 배치의 갈래")
class EventRetentionServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 4, 0);
    private static final int BATCH = 2;

    @Mock private EventRepository eventRepository;
    @Mock private ComposeJobRepository composeJobRepository;
    @Mock private AssetRepository assetRepository;
    @Mock private ResultAccessRepository resultAccessRepository;
    @Mock private ParticipantSessionRepository sessionRepository;
    @Mock private BoothDeviceRepository boothDeviceRepository;
    @Mock private ExportService exportService;
    @Mock private S3Deleter s3Deleter;
    @Mock private PlatformTransactionManager transactionManager;

    private EventRetentionService service;

    @BeforeEach
    void setUp() {
        service = new EventRetentionService(eventRepository, composeJobRepository, assetRepository, resultAccessRepository,
                sessionRepository, boothDeviceRepository, exportService, s3Deleter, transactionManager,
                Clock.fixed(NOW.atZone(ZONE).toInstant(), ZONE), BATCH);
        given(eventRepository.findAllByStatusIn(EnumSet.of(EventStatus.LIVE, EventStatus.CAPTURE_CLOSED))).willReturn(List.of());
        given(eventRepository.findAllByStatusAndCleanedAtIsNullAndArchivedAtBefore(any(), any())).willReturn(List.of());
    }

    @Test
    @DisplayName("결과 정리: 배치 크기만큼 꽉 찬 배치 뒤에는 한 번 더 읽는다 — 그사이 다른 요청이 먼저 지운 사진(markPurged 0)은 객체·묶음을 건드리지 않는다")
    void purgeInBatches() {
        Event event = liveEvent(1L);
        given(eventRepository.lockRetentionDays(1L)).willReturn(List.of(30));
        ComposeJob first = job(11L);
        ComposeJob raced = job(12L);
        ComposeJob last = job(13L);
        given(composeJobRepository.findPurgeable(1L, NOW, PageRequest.of(0, BATCH))).willReturn(List.of(first, raced), List.of(last));
        given(composeJobRepository.markPurged(11L, NOW)).willReturn(1);
        given(composeJobRepository.markPurged(12L, NOW)).willReturn(0);
        given(composeJobRepository.markPurged(13L, NOW)).willReturn(1);
        given(assetRepository.findSettledCaptureInputIds(NOW.minusDays(30), PageRequest.of(0, BATCH))).willReturn(List.of(1L, 2L), List.of(3L, 4L), List.of());

        EventRetentionService.Result result = service.run();

        // 건수는 읽은 사진 수다(경합으로 건너뛴 것 포함) — 로그용
        assertThat(result).isEqualTo(new EventRetentionService.Result(3, 4, 0, 0));
        // 입력 행은 고른 id 로만, 배치 크기씩 나눠 지운다
        then(assetRepository).should().deleteAllByIdInBatch(List.of(1L, 2L));
        then(assetRepository).should().deleteAllByIdInBatch(List.of(3L, 4L));
        then(composeJobRepository).should(times(2)).findPurgeable(1L, NOW, PageRequest.of(0, BATCH));
        then(s3Deleter).should().deleteAfterCommit(List.of("results/11.jpg", ComposeService.thumbnailKeyFor(first)), ComposeService.LATE_WRITE_WINDOW);
        then(s3Deleter).should().deleteAfterCommit(List.of("results/13.jpg", ComposeService.thumbnailKeyFor(last)), ComposeService.LATE_WRITE_WINDOW);
        then(s3Deleter).shouldHaveNoMoreInteractions();
        then(exportService).should().invalidateContaining(11L);
        then(exportService).should().invalidateContaining(13L);
        then(exportService).should(never()).invalidateContaining(12L);
        assertThat(event.getStatus()).isEqualTo(EventStatus.LIVE);
    }

    @Test
    @DisplayName("결과 정리: 목록을 읽은 뒤 행사가 사라졌으면 아무것도 지우지 않는다 — 정확히 배치 크기에서 끝나면 빈 배치를 한 번 더 읽고 멈춘다")
    void purgeEdges() {
        Event vanished = mockEvent(1L, EventStatus.LIVE);
        Event full = mockEvent(2L, EventStatus.LIVE);
        given(eventRepository.findAllByStatusIn(any())).willReturn(List.of(vanished, full));
        given(eventRepository.lockRetentionDays(1L)).willReturn(List.of());
        given(eventRepository.lockRetentionDays(2L)).willReturn(List.of(7));
        List<ComposeJob> fullBatch = List.of(job(21L), job(22L));
        given(composeJobRepository.findPurgeable(2L, NOW, PageRequest.of(0, BATCH))).willReturn(fullBatch, List.of());
        given(composeJobRepository.markPurged(anyLong(), any())).willReturn(1);

        assertThat(service.run().purgedResults()).isEqualTo(2);

        then(composeJobRepository).should(never()).findPurgeable(org.mockito.ArgumentMatchers.eq(1L), any(), any());
        then(composeJobRepository).should(times(2)).findPurgeable(2L, NOW, PageRequest.of(0, BATCH));
    }

    @Test
    @DisplayName("보관 종료: 촬영이 끝났고(종료 상태이거나 종료 시각이 됐고) 보이는 작업이 없을 때만 — 종료 시각과 같은 순간부터, 상시 캠페인은 종료 시각으로 닫지 않는다")
    void archiveRules() {
        Event closed = mockEvent(1L, EventStatus.CAPTURE_CLOSED);
        Event endedExactlyNow = mockEvent(2L, EventStatus.LIVE);
        given(endedExactlyNow.getCaptureEndsAt()).willReturn(NOW);
        Event endsSoon = mockEvent(3L, EventStatus.LIVE);
        given(endsSoon.getCaptureEndsAt()).willReturn(NOW.plusSeconds(1));
        Event noEnd = mockEvent(4L, EventStatus.LIVE);
        Event alwaysOn = mockEvent(5L, EventStatus.LIVE);
        given(alwaysOn.isAlwaysOn()).willReturn(true);
        given(alwaysOn.getCaptureEndsAt()).willReturn(NOW.minusDays(1));
        Event closedAlwaysOn = mockEvent(6L, EventStatus.CAPTURE_CLOSED);
        given(closedAlwaysOn.isAlwaysOn()).willReturn(true);
        Event closedWithPhotos = mockEvent(7L, EventStatus.CAPTURE_CLOSED);
        given(composeJobRepository.lockVisibleJobIds(7L)).willReturn(List.of(70L));
        Event vanished = mockEvent(8L, EventStatus.CAPTURE_CLOSED);
        given(eventRepository.lockById(8L)).willReturn(Optional.empty());
        given(eventRepository.findAllByStatusIn(any())).willReturn(
                List.of(closed, endedExactlyNow, endsSoon, noEnd, alwaysOn, closedAlwaysOn, closedWithPhotos, vanished));

        EventRetentionService.Result result = service.run();

        assertThat(result.archivedEvents()).isEqualTo(3);
        for (Event archived : List.of(closed, endedExactlyNow, closedAlwaysOn)) {
            then(archived).should().archive(NOW);
        }
        for (Event kept : List.of(endsSoon, noEnd, alwaysOn, closedWithPhotos, vanished)) {
            then(kept).should(never()).archive(any());
        }
        // 촬영 중인 행사는 작업을 잠금 읽기로 세지도 않는다
        then(composeJobRepository).should(never()).lockVisibleJobIds(3L);
    }

    @Test
    @DisplayName("한 행사의 실패는 그 행사만 건너뛴다 — 결과 정리·보관 종료·부가 행 정리 모두 다음 행사를 계속 처리하고 건수에서만 뺀다")
    void failuresAreIsolated() {
        Event broken = mockEvent(1L, EventStatus.CAPTURE_CLOSED);
        Event healthy = mockEvent(2L, EventStatus.CAPTURE_CLOSED);
        given(eventRepository.findAllByStatusIn(any())).willReturn(List.of(broken, healthy));
        given(eventRepository.lockRetentionDays(1L)).willThrow(new IllegalStateException("잠금 실패"));
        given(eventRepository.lockRetentionDays(2L)).willReturn(List.of(30));
        List<ComposeJob> one = List.of(job(21L));
        given(composeJobRepository.findPurgeable(2L, NOW, PageRequest.of(0, BATCH))).willReturn(one);
        given(composeJobRepository.markPurged(21L, NOW)).willReturn(1);
        // 보관 종료: 운영자의 설정 저장과 겹쳐 낙관적 잠금에서 졌다
        willThrow(new OptimisticLockingFailureException("겹침")).given(broken).archive(NOW);
        Event archivedBroken = mockEvent(3L, EventStatus.ARCHIVED);
        Event archivedHealthy = mockEvent(4L, EventStatus.ARCHIVED);
        given(eventRepository.findAllByStatusAndCleanedAtIsNullAndArchivedAtBefore(EventStatus.ARCHIVED, NOW.minusDays(30))).willReturn(List.of(archivedBroken, archivedHealthy));
        willThrow(new IllegalStateException("삭제 실패")).given(sessionRepository).deleteByEventId(3L);
        BoothDevice active = BoothDevice.pending(1L, 4L, "입구");
        BoothDevice revoked = mock(BoothDevice.class);
        given(revoked.isRevoked()).willReturn(true);
        given(boothDeviceRepository.findAllByEventIdOrderByIdAsc(4L)).willReturn(List.of(active, revoked));

        EventRetentionService.Result result = service.run();

        assertThat(result).isEqualTo(new EventRetentionService.Result(1, 0, 1, 1));
        then(healthy).should().archive(NOW);
        then(resultAccessRepository).should(never()).deleteByEventId(3L);
        then(sessionRepository).should().deleteByEventId(4L);
        then(resultAccessRepository).should().deleteByEventId(4L);
        assertThat(active.getStatus()).isEqualTo(BoothDeviceStatus.REVOKED);
        // 끝까지 치운 행사만 표시한다 — 실패한 행사는 다음 실행이 다시 고른다
        then(eventRepository).should().markCleaned(4L, NOW);
        then(eventRepository).should(never()).markCleaned(org.mockito.ArgumentMatchers.eq(3L), any());
        then(revoked).should(never()).revoke();   // 이미 회수된 기기는 다시 건드리지 않는다
    }

    // ── helpers ──────────────────────────────

    private Event liveEvent(Long id) {
        Event event = mockEvent(id, EventStatus.LIVE);
        given(eventRepository.findAllByStatusIn(any())).willReturn(List.of(event));
        return event;
    }

    private Event mockEvent(Long id, EventStatus status) {
        Event event = mock(Event.class);
        given(event.getId()).willReturn(id);
        given(event.getPublicId()).willReturn("Event" + id);
        given(event.getStatus()).willReturn(status);
        given(eventRepository.lockById(id)).willReturn(Optional.of(event));
        given(eventRepository.lockRetentionDays(id)).willReturn(List.of(30));
        return event;
    }

    private static ComposeJob job(Long id) {
        ComposeJob job = mock(ComposeJob.class);
        given(job.getId()).willReturn(id);
        given(job.getResultKey()).willReturn("results/" + id + ".jpg");
        return job;
    }
}
