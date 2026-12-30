package com.harucut.export;

import com.harucut.event.repository.EventRepository;
import com.harucut.export.entity.ExportJob;
import com.harucut.export.entity.ExportJobItem;
import com.harucut.export.enums.ExportStatus;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.export.repository.ExportJobItemRepository;
import com.harucut.export.repository.ExportJobRepository;
import com.harucut.export.service.ExportService;
import com.harucut.export.service.ExportWorker;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import com.harucut.support.ZipUploads;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

@DisplayName("ExportWorker — 선점·압축·실패·종료·정리의 갈래")
class ExportWorkerTest {

    @Test
    @DisplayName("multipart 는 완료됐는데 DONE 기록이 실패하면 완료된 객체를 지운다 — 취소는 완료된 객체를 못 지운다")
    void deletesCompletedObjectWhenDoneRecordFails() {
        Fixture f = Fixture.withoutPhotos();
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willThrow(new IllegalStateException("db down"));

        f.worker.run(7L);

        then(f.s3Client).should().completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        then(f.s3Deleter).should().holdForUpload(f.export.getS3Key(), Duration.ofHours(6));   // 올리기 전에 지울 책임부터
        then(f.fileStorageService).should().delete(f.export.getS3Key());   // DB 없이 먼저 한 번
        then(f.s3Deleter).should().deleteHeldAfterCommit(f.export.getS3Key());   // 실패 기록과 함께 — S3 가 실패해도 다시 지운다
        then(f.s3Deleter).should(never()).release(anyString());
        then(f.s3Client).should(never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        then(f.exportJobRepository).should().fail(eq(7L), eq("IllegalStateException"), any());
    }

    @Test
    @DisplayName("압축하는 동안 무효가 돼 완료 기록이 0행이면 올린 객체의 삭제를 예약한다(직접 지우지 않는다 — 실패해도 다시 지우게)")
    void schedulesDeletionWhenInvalidatedDuringUpload() {
        Fixture f = Fixture.withoutPhotos();
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(0);

        f.worker.run(7L);

        then(f.s3Deleter).should().holdForUpload(f.export.getS3Key(), Duration.ofHours(6));
        then(f.s3Deleter).should().deleteHeldAfterCommit(f.export.getS3Key());   // 미뤄 둔 책임을 지금으로
        then(f.s3Deleter).should(never()).release(anyString());
        then(f.fileStorageService).should(never()).delete(anyString());
        then(f.exportJobRepository).should(never()).fail(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("종료 훅: 압축 중이면 다음 사진 경계에서 멈추고 업로드를 취소한 뒤 새 key 로 PENDING — 실패로 기록하지 않고, 버린 옛 key 만 지울 차례로")
    void handsBackOnShutdown() {
        Fixture f = new Fixture(Clock.systemUTC());
        String oldKey = f.export.getS3Key();
        given(f.exportJobRepository.requeue(eq(7L), anyString(), any())).willReturn(1);
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> {
            f.worker.shutdown();   // 첫 사진을 읽는 동안 종료가 시작된다
            return new ByteArrayInputStream(new byte[]{1});
        });

        f.worker.run(7L);

        ArgumentCaptor<String> newKey = ArgumentCaptor.forClass(String.class);
        then(f.exportJobRepository).should().requeue(eq(7L), newKey.capture(), any());
        assertThat(newKey.getValue()).isNotEqualTo(oldKey).startsWith("uploads/events/Ev1/exports/").endsWith(".zip");
        then(f.s3Deleter).should().deleteHeldAfterCommit(oldKey);   // 옛 key 는 더 올릴 것이 없다
        then(f.s3Deleter).should(never()).deleteHeldAfterCommit(newKey.getValue());
        then(f.s3Client).should().abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        then(f.s3Client).should(never()).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        then(f.exportJobRepository).should(never()).fail(anyLong(), anyString(), any());
        then(f.fileStorageService).should(times(1)).openStream(anyString());   // 두 번째 사진은 읽지 않는다
    }

    @Test
    @DisplayName("다시 만들 key 는 같은 폴더·시도마다 다른 꼬리 — 여러 번 내려놓아도 꼬리가 쌓이지 않는다")
    void retryKey() {
        String first = ExportJob.retryKey("uploads/events/Ev1/exports/AbC.zip");
        String second = ExportJob.retryKey(first);
        assertThat(first).matches("uploads/events/Ev1/exports/AbC-r[A-Za-z0-9_-]{8}\\.zip");
        assertThat(second).matches("uploads/events/Ev1/exports/AbC-r[A-Za-z0-9_-]{8}\\.zip").isNotEqualTo(first);
    }

    @Test
    @DisplayName("진행 신호는 전송과 따로 돈다: 사진 하나를 읽는 데 staleAfter 보다 오래 걸려도 그동안 계속 신호를 보내고, 끝나면 멈춘다")
    void heartbeatsDuringSlowTransfer() throws InterruptedException {
        Fixture f = new Fixture(Clock.systemUTC(), Duration.ofMillis(100));   // 신호 간격 20ms
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(1);
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> {
            Thread.sleep(300);   // 사진 하나가 staleAfter(100ms)의 세 배 — 사진 사이에서만 신호를 보내면 여기서 끊긴다
            return new ByteArrayInputStream(new byte[]{1});
        });
        AtomicInteger beatsDuringFirstPhoto = new AtomicInteger();
        given(f.exportJobRepository.touch(eq(7L), any())).willAnswer(i -> {
            beatsDuringFirstPhoto.incrementAndGet();
            return 1;
        });

        f.worker.run(7L);
        int afterRun = beatsDuringFirstPhoto.get();
        Thread.sleep(100);

        assertThat(afterRun).isGreaterThanOrEqualTo(10);   // 600ms 동안 20ms 간격 — 넉넉히 잡아도 10번 이상
        assertThat(beatsDuringFirstPhoto.get()).isEqualTo(afterRun);   // 끝난 뒤에는 보내지 않는다
    }

    @Test
    @DisplayName("정리: 진행 신호가 staleAfter 넘게 끊긴 RUNNING 만 조건부로 실패시키고 업로드 책임을 당긴다 — 읽은 뒤 신호가 와서 0행이면 건드리지 않는다")
    void recoverOnlyStale() {
        Clock clock = Clock.fixed(Instant.parse("2026-10-26T00:10:00Z"), ZoneOffset.UTC);
        Fixture f = new Fixture(clock);
        ExportJob lost = ExportJob.pending(9L, 1L, "Ev1", 2L, 1);
        ExportJob raced = ExportJob.pending(9L, 1L, "Ev2", 2L, 1);
        ReflectionTestUtils.setField(lost, "id", 11L);
        ReflectionTestUtils.setField(raced, "id", 12L);
        LocalDateTime before = LocalDateTime.parse("2026-10-26T00:05:00");
        given(f.exportJobRepository.findAllByStatusAndUpdatedAtBefore(ExportStatus.RUNNING, before)).willReturn(List.of(lost, raced));
        given(f.exportJobRepository.failStale(eq(11L), eq(before), anyString(), any())).willReturn(1);
        given(f.exportJobRepository.failStale(eq(12L), eq(before), anyString(), any())).willReturn(0);
        given(f.exportJobRepository.findAllByStatus(ExportStatus.PENDING)).willReturn(List.of());

        f.worker.recover();

        then(f.s3Deleter).should().deleteHeldAfterCommit(lost.getS3Key());
        then(f.s3Deleter).should(never()).deleteHeldAfterCommit(raced.getS3Key());
        then(f.exportJobRepository).should(never()).fail(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("선점에 지면(다른 인스턴스가 먼저 잡았거나 그사이 무효가 됐다) 아무것도 하지 않는다 — 읽지도 올리지도 않는다")
    void doesNothingWhenNotClaimed() {
        Fixture f = new Fixture(Clock.systemUTC());
        given(f.exportJobRepository.claim(eq(7L), any())).willReturn(0);

        f.worker.run(7L);

        then(f.exportJobRepository).should(never()).findById(anyLong());
        then(f.s3Deleter).shouldHaveNoInteractions();
        then(f.fileStorageService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("담긴 사진 가운데 그사이 사라졌거나 못 쓰게 된 것(지워짐·미완성)은 건너뛰고 나머지만 순번을 이어 담는다")
    void skipsUnusablePhotos() throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        Fixture f = new Fixture(Clock.systemUTC(), Duration.ofMinutes(5), List.of(1L, 2L, 3L, 4L), zipped);
        // 1: 정상, 2: 접수 뒤 지워짐, 3: 행이 없음, 4: 정상
        List<ComposeJob> photos = new ArrayList<>(List.of(Fixture.photo(1L), Fixture.photo(2L), Fixture.photo(4L)));
        given(photos.get(1).isDeleted()).willReturn(true);
        given(f.composeJobRepository.findAllById(any())).willReturn(photos);
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> new ByteArrayInputStream(new byte[]{1, 2, 3}));
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(1);

        f.worker.run(7L);

        then(f.fileStorageService).should(never()).openStream("uploads/events/e/results/2.jpg");
        assertThat(ZipUploads.unzip(zipped.toByteArray())).containsExactly(
                java.util.Map.entry("0001-1.jpg", "\u0001\u0002\u0003"), java.util.Map.entry("0002-4.jpg", "\u0001\u0002\u0003"));
        // 기록한 크기는 올린 바이트 수, 기한은 지금 + 24시간, 지울 책임은 DONE 과 함께 푼다
        then(f.exportJobRepository).should().complete(eq(7L), eq((long) zipped.size()), any(), any());
        then(f.s3Deleter).should().release(f.export.getS3Key());
        then(f.s3Deleter).should(never()).deleteHeldAfterCommit(anyString());
    }

    @Test
    @DisplayName("여러 행사 묶음은 행사마다 {slug}/ 폴더에 담고 번호도 행사 안에서 매긴다 — 행사 행이 사라졌으면 event/ 폴더")
    void multiExportUsesFolderPerEvent() throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        Fixture f = new Fixture(Clock.systemUTC(), Duration.ofMinutes(5), List.of(1L, 2L, 3L, 4L), zipped);
        ExportJob multi = ExportJob.pendingMulti(com.harucut.export.enums.ExportScope.WORKSPACE, 9L, "Ws1", null, 2L, 4);
        given(f.exportJobRepository.findById(7L)).willReturn(Optional.of(multi));
        List<ComposeJob> photos = List.of(Fixture.photo(1L), Fixture.photo(2L), Fixture.photo(3L), Fixture.photo(4L));
        given(photos.get(0).getEventId()).willReturn(100L);
        given(photos.get(1).getEventId()).willReturn(200L);
        given(photos.get(2).getEventId()).willReturn(100L);
        given(photos.get(3).getEventId()).willReturn(300L);   // 행사 행이 없다
        given(f.composeJobRepository.findAllById(any())).willReturn(photos);
        com.harucut.event.entity.Event wedding = mock(com.harucut.event.entity.Event.class);
        given(wedding.getId()).willReturn(100L);
        given(wedding.getSlug()).willReturn("wedding");
        com.harucut.event.entity.Event party = mock(com.harucut.event.entity.Event.class);
        given(party.getId()).willReturn(200L);
        given(party.getSlug()).willReturn("party");
        given(f.eventRepository.findAllById(List.of(100L, 200L, 300L))).willReturn(List.of(wedding, party));
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> new ByteArrayInputStream(new byte[]{1}));
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(1);

        f.worker.run(7L);

        assertThat(ZipUploads.unzip(zipped.toByteArray()).keySet())
                .containsExactly("wedding/0001-1.jpg", "party/0001-2.jpg", "wedding/0002-3.jpg", "event/0001-4.jpg");
    }

    @Test
    @DisplayName("올리기 전에 실패하면(지울 책임을 남기지 못했다) 취소할 업로드가 없다 — 실패 사유(예외 이름)만 기록하고 지울 책임을 처리한다")
    void failsBeforeUploadStarts() {
        Fixture f = Fixture.withoutPhotos();
        org.mockito.BDDMockito.willThrow(new IllegalStateException("db down")).given(f.s3Deleter).holdForUpload(anyString(), any());

        f.worker.run(7L);

        then(f.fileStorageService).should(never()).openMultipartUpload(anyString(), anyString());
        then(f.s3Client).shouldHaveNoInteractions();
        then(f.fileStorageService).should(never()).delete(anyString());
        then(f.exportJobRepository).should().fail(eq(7L), eq("IllegalStateException"), any());
        then(f.s3Deleter).should().deleteHeldAfterCommit(f.export.getS3Key());
    }

    @Test
    @DisplayName("사진을 읽다 실패하면 업로드를 취소하고 실패로 기록한다 — 취소가 실패해도(버킷 수명 규칙 몫) 실패 기록은 남는다")
    void abortsWhenReadingFails() {
        Fixture f = new Fixture(Clock.systemUTC());
        given(f.fileStorageService.openStream(anyString())).willThrow(new java.io.UncheckedIOException(new java.io.IOException("끊김")));
        given(f.s3Client.abortMultipartUpload(any(AbortMultipartUploadRequest.class))).willThrow(new IllegalStateException("취소 실패"));

        f.worker.run(7L);

        then(f.s3Client).should().abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        then(f.s3Client).should(never()).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
        then(f.exportJobRepository).should().fail(eq(7L), eq("UncheckedIOException"), any());
        then(f.s3Deleter).should().deleteHeldAfterCommit(f.export.getS3Key());
        then(f.fileStorageService).should(never()).delete(anyString());
        then(f.exportJobRepository).should(never()).complete(anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("완료된 객체를 바로 지우지 못해도(S3 장애) 실패 기록과 삭제 예약은 그대로 남긴다 — 종료 중이어도 올린 뒤라면 내려놓지 않고 실패로 끝낸다")
    void recordsFailureEvenWhenImmediateDeleteFails() {
        Fixture f = Fixture.withoutPhotos();
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willAnswer(i -> {
            f.worker.shutdown();   // 업로드를 마친 뒤 DONE 을 기록하는 순간 종료가 시작됐다
            throw new IllegalStateException("db down");
        });
        org.mockito.BDDMockito.willThrow(new IllegalStateException("s3 down")).given(f.fileStorageService).delete(anyString());

        f.worker.run(7L);

        then(f.fileStorageService).should().delete(f.export.getS3Key());
        then(f.exportJobRepository).should().fail(eq(7L), eq("IllegalStateException"), any());
        then(f.s3Deleter).should().deleteHeldAfterCommit(f.export.getS3Key());
        then(f.exportJobRepository).should(never()).requeue(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("종료 훅: 내려놓으려는데 그사이 무효가 돼 PENDING 으로 못 돌렸으면(0행) 옛 key 의 삭제를 당기지 않는다")
    void handBackLosesToInvalidation() {
        Fixture f = new Fixture(Clock.systemUTC());
        given(f.exportJobRepository.requeue(eq(7L), anyString(), any())).willReturn(0);
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> {
            f.worker.shutdown();
            return new ByteArrayInputStream(new byte[]{1});
        });

        f.worker.run(7L);

        then(f.exportJobRepository).should().requeue(eq(7L), anyString(), any());
        then(f.s3Deleter).should(never()).deleteHeldAfterCommit(anyString());
        then(f.exportJobRepository).should(never()).fail(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("진행 신호 기록이 실패해도 압축은 계속되고 다음 박자에 다시 보낸다")
    void heartbeatFailureDoesNotStopTheBuild() {
        Fixture f = new Fixture(Clock.systemUTC(), Duration.ofMillis(100));
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(1);
        given(f.fileStorageService.openStream(anyString())).willAnswer(i -> {
            Thread.sleep(150);
            return new ByteArrayInputStream(new byte[]{1});
        });
        AtomicInteger beats = new AtomicInteger();
        given(f.exportJobRepository.touch(eq(7L), any())).willAnswer(i -> {
            beats.incrementAndGet();
            throw new IllegalStateException("db 잠깐 끊김");
        });

        f.worker.run(7L);

        assertThat(beats.get()).isGreaterThanOrEqualTo(2);   // 첫 실패 뒤에도 반복이 멈추지 않았다
        then(f.exportJobRepository).should().complete(eq(7L), anyLong(), any(), any());
        then(f.exportJobRepository).should(never()).fail(anyLong(), anyString(), any());
    }

    @Test
    @DisplayName("접수 알림·주기 정리가 넣은 묶음은 작업자 스레드가 만든다 — 이미 넣은 묶음은 끝날 때까지 다시 넣지 않고, 끝나면 다시 넣을 수 있다")
    void enqueuesOncePerExport() throws InterruptedException {
        Fixture f = Fixture.withoutPhotos();
        given(f.exportJobRepository.complete(anyLong(), anyLong(), any(), any())).willReturn(1);
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        List<String> threads = java.util.Collections.synchronizedList(new ArrayList<>());
        given(f.exportJobRepository.claim(eq(7L), any())).willAnswer(i -> {
            threads.add(Thread.currentThread().getName());
            started.countDown();
            release.await();
            return 1;
        });
        ReflectionTestUtils.setField(f.export, "id", 7L);
        given(f.exportJobRepository.findAllByStatus(ExportStatus.PENDING)).willReturn(List.of(f.export));
        given(f.exportJobRepository.findAllByStatusAndUpdatedAtBefore(any(), any())).willReturn(List.of());

        f.worker.onRequested(new com.harucut.export.service.ExportRequestedEvent(7L));
        assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        f.worker.onRequested(new com.harucut.export.service.ExportRequestedEvent(7L));   // 만드는 중 — 큐에 쌓지 않는다
        f.worker.recover();                                                             // 주기 정리도 같은 묶음을 다시 넣지 않는다
        release.countDown();
        then(f.exportJobRepository).should(org.mockito.Mockito.timeout(5000)).complete(eq(7L), anyLong(), any(), any());
        Thread.sleep(100);
        then(f.exportJobRepository).should(times(1)).claim(eq(7L), any());
        assertThat(threads).containsExactly("export-worker");

        // 끝난 뒤에는 주기 정리가 PENDING 을 다시 넣는다
        f.worker.recover();
        then(f.exportJobRepository).should(org.mockito.Mockito.timeout(5000).times(2)).claim(eq(7L), any());
        f.worker.shutdown();
    }

    @Test
    @DisplayName("종료가 시작된 뒤에는 새로 넣지 않는다 — 실행기가 닫히는 순간과 겹쳐 거절돼도 예외 없이 넘기고, 그 묶음을 '넣은 것'으로 남기지 않는다")
    void dropsWorkWhileStopping() throws InterruptedException {
        Fixture f = Fixture.withoutPhotos();
        // 종료 표시(stopping) 전에 실행기만 닫힌 순간 — 접수 알림이 그 틈에 왔다
        ((java.util.concurrent.ExecutorService) ReflectionTestUtils.getField(f.worker, "executor")).shutdownNow();
        f.worker.onRequested(new com.harucut.export.service.ExportRequestedEvent(7L));
        assertThat((java.util.Set<?>) ReflectionTestUtils.getField(f.worker, "queued")).isEmpty();

        f.worker.shutdown();
        f.worker.onRequested(new com.harucut.export.service.ExportRequestedEvent(8L));
        assertThat((java.util.Set<?>) ReflectionTestUtils.getField(f.worker, "queued")).isEmpty();
        then(f.exportJobRepository).should(never()).claim(anyLong(), any());
    }

    @Test
    @DisplayName("기한 정리: 기한이 지난 DONE 묶음을 수령·사진 삭제 때와 같은 만료 처리로 넘긴다")
    void sweepExpired() {
        Clock clock = Clock.fixed(Instant.parse("2026-10-26T00:10:00Z"), ZoneOffset.UTC);
        Fixture f = new Fixture(clock);
        ExportJob expired = ExportJob.pending(9L, 1L, "Ev1", 2L, 1);
        given(f.exportJobRepository.findAllByStatusAndExpiresAtBefore(ExportStatus.DONE, LocalDateTime.parse("2026-10-26T00:10:00")))
                .willReturn(List.of(expired));

        f.worker.sweepExpired();

        // expire 는 패키지 전용이라 호출 기록으로 확인한다
        assertThat(org.mockito.Mockito.mockingDetails(f.exportService).getInvocations())
                .singleElement()
                .satisfies(invocation -> {
                    assertThat(invocation.getMethod().getName()).isEqualTo("expire");
                    assertThat(invocation.getArguments()).containsExactly(expired);
                });
    }

    // 묶음 7번을 압축하는 작업자 — 따로 말하지 않으면 사진 2장짜리
    private static final class Fixture {
        final ExportJobRepository exportJobRepository = mock(ExportJobRepository.class);
        final ExportJobItemRepository itemRepository = mock(ExportJobItemRepository.class);
        final ComposeJobRepository composeJobRepository = mock(ComposeJobRepository.class);
        final FileStorageService fileStorageService = mock(FileStorageService.class);
        final S3Client s3Client;
        final S3Deleter s3Deleter = mock(S3Deleter.class);
        final ExportService exportService = mock(ExportService.class);
        final EventRepository eventRepository = mock(EventRepository.class);
        final ExportWorker worker;
        final ExportJob export = ExportJob.pending(9L, 1L, "Ev1", 2L, 2);

        Fixture(Clock clock) {
            this(clock, Duration.ofMinutes(5));
        }

        Fixture(Clock clock, Duration staleAfter) {
            this(clock, staleAfter, List.of(1L, 2L));
        }

        // 담긴 사진이 없는 묶음 — 읽을 사진 없이 곧장 업로드 완료·기록으로 간다
        static Fixture withoutPhotos() {
            return new Fixture(Clock.systemUTC(), Duration.ofMinutes(5), List.of());
        }

        private Fixture(Clock clock, Duration staleAfter, List<Long> photoIds) {
            this(clock, staleAfter, photoIds, new ByteArrayOutputStream());
        }

        // uploaded: 올린 ZIP 바이트가 모이는 곳
        private Fixture(Clock clock, Duration staleAfter, List<Long> photoIds, ByteArrayOutputStream uploaded) {
            s3Client = ZipUploads.collectParts(fileStorageService, uploaded);
            given(exportJobRepository.claim(eq(7L), any())).willReturn(1);
            given(exportJobRepository.findById(7L)).willReturn(Optional.of(export));
            List<ExportJobItem> items = new ArrayList<>();
            photoIds.forEach(id -> items.add(new ExportJobItem(7L, id, items.size())));
            given(itemRepository.findAllByExportJobIdOrderBySortOrderAsc(7L)).willReturn(items);
            List<ComposeJob> photos = photoIds.stream().map(Fixture::photo).toList();   // 스터빙 안에서 다른 목을 스터빙하지 않게 먼저
            given(composeJobRepository.findAllById(any())).willReturn(photos);
            worker = new ExportWorker(exportJobRepository, itemRepository, composeJobRepository,
                    eventRepository, fileStorageService, s3Deleter, exportService,
                    mock(PlatformTransactionManager.class), clock, Duration.ofHours(24), Duration.ofHours(6), staleAfter);
        }

        private static ComposeJob photo(Long id) {
            ComposeJob job = mock(ComposeJob.class);
            given(job.getId()).willReturn(id);
            given(job.getStatus()).willReturn(ComposeStatus.DONE);
            given(job.getResultKey()).willReturn("uploads/events/e/results/" + id + ".jpg");
            return job;
        }
    }
}
