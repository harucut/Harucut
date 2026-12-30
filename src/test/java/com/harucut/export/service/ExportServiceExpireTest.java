package com.harucut.export.service;

import com.harucut.export.entity.ExportJob;
import com.harucut.export.repository.ExportJobRepository;
import com.harucut.storage.service.S3Deleter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

@DisplayName("ExportService — 만료 처리(수령·사진 삭제·기한 정리가 함께 쓰는 한 곳)")
class ExportServiceExpireTest {

    private static final LocalDateTime NOW = LocalDateTime.parse("2026-12-25T03:00:00");

    private final ExportJobRepository exportJobRepository = mock(ExportJobRepository.class);
    private final S3Deleter s3Deleter = mock(S3Deleter.class);
    private final ExportService service = new ExportService(null, exportJobRepository, null, null, null, s3Deleter, null, null, null, null,
            Clock.fixed(Instant.parse("2026-12-25T03:00:00Z"), ZoneOffset.UTC));
    private final ExportJob export = ExportJob.pending(9L, 1L, "Ev1", 2L, 1);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(export, "id", 7L);
    }

    @Test
    @DisplayName("EXPIRED 로 바꾼 쪽만 객체 삭제를 예약한다")
    void expireSchedulesDeletionOnce() {
        given(exportJobRepository.expire(7L, NOW)).willReturn(1);

        service.expire(export);

        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
    }

    @Test
    @DisplayName("이미 다른 요청이 만료시켰으면(0행) 삭제를 다시 예약하지 않는다")
    void expireLostRace() {
        given(exportJobRepository.expire(7L, NOW)).willReturn(0);

        service.expire(export);

        then(s3Deleter).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("사진 삭제: 그 사진을 담은 살아 있는 묶음마다 만료 처리한다")
    void invalidateContaining() {
        ExportJob other = ExportJob.pending(9L, 1L, "Ev1", 2L, 1);
        ReflectionTestUtils.setField(other, "id", 8L);
        given(exportJobRepository.findLiveContaining(55L)).willReturn(List.of(export, other));
        given(exportJobRepository.expire(7L, NOW)).willReturn(1);
        given(exportJobRepository.expire(8L, NOW)).willReturn(0);

        service.invalidateContaining(55L);

        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
        then(s3Deleter).shouldHaveNoMoreInteractions();
    }
}
