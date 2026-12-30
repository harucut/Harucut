package com.harucut.asset.batch;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.frame.service.FrameAssetResolver;
import com.harucut.storage.config.StorageProperties;
import com.harucut.storage.service.S3Deleter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

// 정리 배치의 쪽 넘기기·실행 상한·건너뛰기 — DB 없이 저장소를 목으로 둔다(참조 판정 SQL 은 통합 시험이 본다)
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("AssetOrphanCleaner — 쪽 넘기기와 상한")
class AssetOrphanCleanerTest {

    private static final Instant NOW = Instant.parse("2026-10-26T01:00:00Z");

    @Mock private AssetRepository assetRepository;
    @Mock private FrameAssetResolver frameAssetResolver;
    @Mock private S3Deleter s3Deleter;
    @Mock private PlatformTransactionManager transactionManager;

    private AssetOrphanCleaner cleaner;

    @BeforeEach
    void setUp() {
        given(transactionManager.getTransaction(any())).willReturn(new SimpleTransactionStatus());
        StorageProperties properties = new StorageProperties(
                new StorageProperties.Upload(Duration.ofMinutes(10), true),
                new StorageProperties.Download(Duration.ofMinutes(5)),
                new StorageProperties.Asset(2, Duration.ofSeconds(1), 40_000_000L, Duration.ofDays(7), Duration.ofHours(2)));
        cleaner = new AssetOrphanCleaner(assetRepository, frameAssetResolver, s3Deleter, properties, transactionManager,
                Clock.fixed(NOW, ZoneOffset.UTC));
        given(assetRepository.deleteIfUnreferenced(anyLong(), anyString())).willReturn(1);
    }

    @Test
    @DisplayName("유예는 일반 자산 7일·촬영 입력 2시간, 쪽은 200개씩 마지막 id 다음부터 — 빈 쪽이 나오면 멈춘다")
    void pagesByLastIdUntilEmpty() {
        LocalDateTime now = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
        given(assetRepository.findOrphanCandidates(eq(now.minusDays(7)), eq(0L), any())).willReturn(assets(1, 2));
        given(assetRepository.findOrphanCandidates(eq(now.minusDays(7)), eq(2L), any())).willReturn(List.of());
        given(assetRepository.findAbandonedCaptureInputs(eq(now.minusHours(2)), eq(0L), any())).willReturn(assets(10, 10));
        given(assetRepository.findAbandonedCaptureInputs(eq(now.minusHours(2)), eq(10L), any())).willReturn(List.of());

        assertThat(cleaner.run()).isEqualTo(3);

        then(assetRepository).should().findOrphanCandidates(eq(now.minusDays(7)), eq(0L),
                eq(org.springframework.data.domain.PageRequest.of(0, 200)));
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/1.png"));
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/2.png"));
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/10.png"));
    }

    @Test
    @DisplayName("key 로 참조되는 자산(컴포넌트·구운 글자·프리뷰·배경·진행 중 합성)은 지우려 하지도 않는다")
    void skipsReferencedByKey() {
        given(assetRepository.findOrphanCandidates(any(), eq(0L), any())).willReturn(assets(1, 6));
        given(assetRepository.findComponentSourcesIn(any())).willReturn(List.of("uploads/1.png"));
        given(assetRepository.findRenderedKeysIn(any())).willReturn(List.of("uploads/2.png"));
        given(assetRepository.findPreviewKeysIn(any())).willReturn(List.of("uploads/3.png"));
        given(assetRepository.countFramesWithBackgroundLike("%uploads/4.png%")).willReturn(1L);
        // 앞의 넷은 이미 참조로 확인됐다 — 합성 스냅샷은 남은 둘만 묻는다
        given(frameAssetResolver.keysUsedByPendingJobs(List.of("uploads/5.png", "uploads/6.png")))
                .willReturn(java.util.Set.of("uploads/5.png"));

        assertThat(cleaner.run()).isEqualTo(1);

        then(assetRepository).should().deleteIfUnreferenced(6L, "uploads/6.png");
        then(assetRepository).should(times(1)).deleteIfUnreferenced(anyLong(), anyString());
        // 다른 조회로 이미 참조가 확인된 key 는 배경 LIKE 를 다시 묻지 않는다
        then(assetRepository).should(never()).countFramesWithBackgroundLike("%uploads/1.png%");
        then(assetRepository).should().countFramesWithBackgroundLike("%uploads/5.png%");
    }

    @Test
    @DisplayName("조건부 삭제가 0건이면(그사이 참조가 생김) 세지 않고 S3 도 건드리지 않는다")
    void conditionalDeleteMiss() {
        given(assetRepository.findOrphanCandidates(any(), eq(0L), any())).willReturn(assets(1, 2));
        given(assetRepository.deleteIfUnreferenced(1L, "uploads/1.png")).willReturn(0);

        assertThat(cleaner.run()).isEqualTo(1);

        then(s3Deleter).should(never()).deleteAfterCommit(List.of("uploads/1.png"));
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/2.png"));
    }

    @Test
    @DisplayName("삭제 도중 FK 참조가 생겨 실패한 자산은 건너뛰고 나머지를 계속 지운다")
    void foreignKeyRaceIsSkipped() {
        given(assetRepository.findOrphanCandidates(any(), eq(0L), any())).willReturn(assets(1, 2));
        given(assetRepository.deleteIfUnreferenced(1L, "uploads/1.png")).willThrow(new DataIntegrityViolationException("fk"));

        assertThat(cleaner.run()).isEqualTo(1);

        then(s3Deleter).should(never()).deleteAfterCommit(List.of("uploads/1.png"));
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/2.png"));
    }

    @Test
    @DisplayName("한 실행은 5000개까지만 — 쪽 중간이어도 멈추고, 촬영 입력 차례는 돌지 않는다")
    void stopsAtRunLimit() {
        // 4900개까지는 꽉 찬 쪽, 그다음 쪽(4901~5100)의 100번째에서 상한에 닿는다
        given(assetRepository.findOrphanCandidates(any(), anyLong(), any())).willAnswer(invocation -> {
            long afterId = invocation.getArgument(1);
            return assets(afterId + 1, afterId + 200);
        });

        assertThat(cleaner.run()).isEqualTo(5000);

        verify(assetRepository, times(5000)).deleteIfUnreferenced(anyLong(), anyString());
        then(assetRepository).should().deleteIfUnreferenced(5000L, "uploads/5000.png");
        then(assetRepository).should(never()).deleteIfUnreferenced(5001L, "uploads/5001.png");
        then(assetRepository).should(never()).findAbandonedCaptureInputs(any(), anyLong(), any());
    }

    @Test
    @DisplayName("일반 자산을 지운 수는 촬영 입력 차례의 상한에서 빠진다 — 4999개 뒤에는 촬영 입력 하나만")
    void runLimitIsSharedAcrossSweeps() {
        given(assetRepository.findOrphanCandidates(any(), eq(0L), any())).willReturn(assets(1, 4999));
        given(assetRepository.findOrphanCandidates(any(), eq(4999L), any())).willReturn(List.of());
        given(assetRepository.findAbandonedCaptureInputs(any(), eq(0L), any())).willReturn(assets(9001, 9003));

        assertThat(cleaner.run()).isEqualTo(5000);

        then(assetRepository).should().deleteIfUnreferenced(9001L, "uploads/9001.png");
        then(assetRepository).should(never()).deleteIfUnreferenced(9002L, "uploads/9002.png");
    }

    private static List<Asset> assets(long fromId, long toId) {
        return LongStream.rangeClosed(fromId, toId).mapToObj(id -> {
            Asset asset = Asset.pendingUpload("As" + id, 10L, AssetPurpose.FRAME_ASSET, "uploads/" + id + ".png",
                    "image/png", 1L, 1L);
            ReflectionTestUtils.setField(asset, "id", id);
            return asset;
        }).toList();
    }
}
