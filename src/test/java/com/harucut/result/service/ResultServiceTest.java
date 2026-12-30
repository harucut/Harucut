package com.harucut.result.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.event.dto.PageTheme;
import com.harucut.event.dto.ResolvedPageTheme;
import com.harucut.event.entity.Event;
import com.harucut.event.entity.EventExperienceVersion;
import com.harucut.event.repository.EventExperienceVersionRepository;
import com.harucut.event.repository.EventRepository;
import com.harucut.event.service.ThemeResolver;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.result.dto.DownloadUrlResponse;
import com.harucut.result.dto.ResultStatusResponse;
import com.harucut.result.dto.ResultTokenResponse;
import com.harucut.result.entity.ResultAccess;
import com.harucut.result.exception.ResultErrorCode;
import com.harucut.result.repository.ResultAccessRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.support.ComposeFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

// 통합 시험(참가자 흐름·보관·사진함)이 정상 흐름을 본다. 여기서는 판정 경계 — 보관 기한의 끝, 삭제, 회수, 준비 전 — 를 하나씩 고정한다
@ExtendWith(MockitoExtension.class)
@DisplayName("ResultService")
class ResultServiceTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    /** 지금 = 2026-12-01 12:00 (서울) */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 12, 0);
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 11, 20, 9, 5, 7);
    private static final Long JOB_ID = 5L;
    private static final Long EVENT_ID = 9L;
    private static final String ROOT = "uploads/events/9/runs/3/";
    private static final String RESULT_KEY = ROOT + "fourcuts/job-5.jpg";
    private static final String THUMB_KEY = ROOT + "fourcuts/job-5-thumb.jpg";
    private static final ResultPrincipal PRINCIPAL = new ResultPrincipal(70L, JOB_ID);

    @Mock private ResultAccessRepository resultAccessRepository;
    @Mock private ComposeJobRepository composeJobRepository;
    @Mock private EventRepository eventRepository;
    @Mock private EventExperienceVersionRepository experienceVersionRepository;
    @Mock private FileStorageService fileStorageService;
    @Mock private ThemeResolver themeResolver;

    private ResultService service;
    private Event event;

    @BeforeEach
    void setUp() {
        service = new ResultService(resultAccessRepository, composeJobRepository, eventRepository, experienceVersionRepository,
                fileStorageService, JsonMapper.builder().build(), themeResolver,
                Clock.fixed(Instant.parse("2026-12-01T03:00:00Z"), SEOUL));
        event = Event.draft(1L, "minji-junho", "민지 ♥ 준호", 1L, "{}");   // 결과 보관 30일(기본)
        lenient().when(fileStorageService.shortGetUrl(THUMB_KEY)).thenReturn("https://s3/thumb");
        lenient().when(fileStorageService.shortGetUrl(RESULT_KEY)).thenReturn("https://s3/result");
        lenient().when(fileStorageService.shortTtl()).thenReturn(Duration.ofMinutes(5));
    }

    @Nested
    @DisplayName("issue·revoke·expiresAt")
    class Tokens {

        @Test
        @DisplayName("발급: 원문은 응답에만 주고 해시만 저장한다 — 만료는 작업에 굳은 보관 약정(서버 시간대 오프셋)")
        void issueStoresHashOnly() {
            ResultTokenResponse response = service.issue(job(ComposeStatus.PENDING, NOW.plusDays(3)), event);

            ArgumentCaptor<ResultAccess> saved = ArgumentCaptor.captor();
            then(resultAccessRepository).should().save(saved.capture());
            assertThat(saved.getValue().getTokenHash()).isEqualTo(OpaqueTokens.hash(response.resultToken()))
                    .isNotEqualTo(response.resultToken());
            assertThat(saved.getValue().getComposeJobId()).isEqualTo(JOB_ID);
            assertThat(saved.getValue().revoked()).isFalse();
            assertThat(response.resultExpiresAt()).isEqualTo(OffsetDateTime.parse("2026-12-04T12:00:00+09:00"));
        }

        @Test
        @DisplayName("약정이 없는 작업(약정 컬럼 이전)은 만든 시각 + 행사 보관 일수가 기한이다")
        void legacyJobUsesCreatedAtPlusEventDays() {
            assertThat(service.expiresAt(job(ComposeStatus.DONE, null), event))
                    .isEqualTo(OffsetDateTime.parse("2026-12-20T09:05:07+09:00"));

            event.configure("Asia/Seoul", true, true, 7);
            assertThat(service.expiresAt(job(ComposeStatus.DONE, null), event))
                    .isEqualTo(OffsetDateTime.parse("2026-11-27T09:05:07+09:00"));
        }

        @Test
        @DisplayName("회수: 그 작업의 링크를 지금 시각으로 전부 회수하고 개수를 돌려준다")
        void revokeDelegatesWithNow() {
            given(resultAccessRepository.revokeByComposeJobId(JOB_ID, NOW)).willReturn(2);

            assertThat(service.revokeAccess(job(ComposeStatus.DONE, NOW.plusDays(3)))).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("status — 결과 링크로 본 상태")
    class Status {

        @Test
        @DisplayName("DONE 이고 기한 안이면 썸네일·원본의 짧은 주소, 행사 이름, 기한, 찍을 때의 테마를 준다")
        void doneWithinRetention() {
            ComposeJob job = job(ComposeStatus.DONE, NOW.plusNanos(1));
            ReflectionTestUtils.setField(job, "resultKey", RESULT_KEY);
            givenAccessTo(job);
            EventExperienceVersion version = mock(EventExperienceVersion.class);
            given(version.getSettingsJson()).willReturn("{\"theme\":{\"schemaVersion\":1,\"font\":\"PRETENDARD\"}}");
            given(experienceVersionRepository.findById(11L)).willReturn(Optional.of(version));
            ResolvedPageTheme resolved = mock(ResolvedPageTheme.class);
            ArgumentCaptor<PageTheme> theme = ArgumentCaptor.captor();
            given(themeResolver.resolve(theme.capture())).willReturn(resolved);

            ResultStatusResponse response = service.status(PRINCIPAL);

            assertThat(response.status()).isEqualTo("DONE");
            assertThat(response.eventName()).isEqualTo("민지 ♥ 준호");
            assertThat(response.thumbnailUrl()).isEqualTo("https://s3/thumb");
            assertThat(response.imageUrl()).isEqualTo("https://s3/result");
            assertThat(response.expiresAt()).isEqualTo(NOW.plusNanos(1).atZone(SEOUL).toOffsetDateTime());
            assertThat(response.theme()).isSameAs(resolved);
            assertThat(theme.getValue().font()).isEqualTo("PRETENDARD");
        }

        @Test
        @DisplayName("기한이 된 바로 그 시각부터 EXPIRED 다 — 주소를 서명하지 않는다")
        void expiredAtBoundary() {
            ComposeJob job = job(ComposeStatus.DONE, NOW);
            ReflectionTestUtils.setField(job, "resultKey", RESULT_KEY);
            givenAccessTo(job);

            ResultStatusResponse response = service.status(PRINCIPAL);

            assertThat(response.status()).isEqualTo("EXPIRED");
            assertThat(response.thumbnailUrl()).isNull();
            assertThat(response.imageUrl()).isNull();
            assertThat(response.expiresAt()).isEqualTo(OffsetDateTime.parse("2026-12-01T12:00:00+09:00"));
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("사진함에서 삭제됐거나 정리된 결과는 기한 안이어도 EXPIRED 로 보인다 — 삭제 사실을 따로 알리지 않는다")
        void deletedLooksExpired() {
            for (String field : new String[]{"deletedAt", "purgedAt"}) {
                ComposeJob job = job(ComposeStatus.DONE, NOW.plusDays(3));
                ReflectionTestUtils.setField(job, "resultKey", RESULT_KEY);
                ReflectionTestUtils.setField(job, field, NOW.minusHours(1));
                givenAccessTo(job);

                ResultStatusResponse response = service.status(PRINCIPAL);

                assertThat(response.status()).as(field).isEqualTo("EXPIRED");
                assertThat(response.imageUrl()).isNull();
            }
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("아직 안 끝났거나 실패한 작업은 그 상태 이름만 준다 — 주소 없음")
        void pendingAndFailed() {
            for (ComposeStatus status : new ComposeStatus[]{ComposeStatus.PENDING, ComposeStatus.FAILED}) {
                givenAccessTo(job(status, NOW.plusDays(3)));

                ResultStatusResponse response = service.status(PRINCIPAL);

                assertThat(response.status()).isEqualTo(status.name());
                assertThat(response.thumbnailUrl()).isNull();
                assertThat(response.imageUrl()).isNull();
            }
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("DONE 인데 결과 key 가 비어 있으면 원본 주소는 빼고 썸네일만 준다(지금 동작)")
        void doneWithoutResultKey() {
            givenAccessTo(job(ComposeStatus.DONE, NOW.plusDays(3)));

            ResultStatusResponse response = service.status(PRINCIPAL);

            assertThat(response.status()).isEqualTo("DONE");
            assertThat(response.thumbnailUrl()).isEqualTo("https://s3/thumb");
            assertThat(response.imageUrl()).isNull();
        }

        @Test
        @DisplayName("경험 버전이 없는 작업·버전 행이 사라진 작업은 기본 테마로 그린다")
        void themeFallsBackToDefault() {
            ComposeJob withoutVersion = ComposeJob.forParticipant(77L, ROOT, 7L, "idem", ComposeFixtures.SOURCE_KEYS,
                    ComposeFixtures.spec(), EVENT_ID, 3L, null, 12L);
            ReflectionTestUtils.setField(withoutVersion, "id", JOB_ID);
            withoutVersion.fixRetention(NOW.plusDays(3));
            givenAccessTo(withoutVersion);
            service.status(PRINCIPAL);
            then(experienceVersionRepository).shouldHaveNoInteractions();

            givenAccessTo(job(ComposeStatus.PENDING, NOW.plusDays(3)));
            given(experienceVersionRepository.findById(11L)).willReturn(Optional.empty());
            service.status(PRINCIPAL);

            then(themeResolver).should(org.mockito.Mockito.times(2)).resolve(isNull());
        }

        @Test
        @DisplayName("회수된 링크·없는 링크·작업이 사라진 링크는 모두 RESULT 토큰 무효다")
        void invalidTokens() {
            ResultAccess revoked = new ResultAccess("hash", JOB_ID);
            ReflectionTestUtils.setField(revoked, "revokedAt", NOW.minusDays(1));
            given(resultAccessRepository.findById(70L)).willReturn(Optional.of(revoked), Optional.empty(),
                    Optional.of(new ResultAccess("hash", JOB_ID)));
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.empty());

            for (String reason : new String[]{"회수됨", "행 없음", "작업 없음"}) {
                assertThatThrownBy(() -> service.status(PRINCIPAL)).as(reason)
                        .isInstanceOf(BusinessException.class)
                        .extracting("errorCode").isEqualTo(ResultErrorCode.TOKEN_INVALID);
            }
            assertThatThrownBy(() -> service.download(PRINCIPAL))
                    .extracting("errorCode").isEqualTo(ResultErrorCode.TOKEN_INVALID);
            then(composeJobRepository).should(org.mockito.Mockito.times(2)).findById(JOB_ID);   // 회수·행 없음은 작업을 읽기 전에 끊긴다
        }

        @Test
        @DisplayName("행사에 속하지 않은 작업(개인 합성)이나 행사가 사라진 작업은 GEN-031 이다")
        void jobWithoutEvent() {
            ComposeJob personal = ComposeJob.create(
                    com.harucut.user.entity.User.localUser("o@harucut.com", "encoded", "소유자"), 7L, "idem",
                    ComposeFixtures.SOURCE_KEYS, ComposeFixtures.spec());
            given(resultAccessRepository.findById(70L)).willReturn(Optional.of(new ResultAccess("hash", JOB_ID)));
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(personal),
                    Optional.of(job(ComposeStatus.DONE, NOW.plusDays(3))));
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.status(PRINCIPAL)).as("개인 작업")
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
            then(eventRepository).shouldHaveNoInteractions();
            assertThatThrownBy(() -> service.status(PRINCIPAL)).as("행사 없음")
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("thumbnailUrl — 재방문 목록의 미리보기")
    class Thumbnail {

        @Test
        @DisplayName("끝났고 기한 안인 작업만 준다 — 기한이 된 그 시각부터, 그리고 안 끝난 작업은 null")
        void onlyDoneWithinRetention() {
            assertThat(service.thumbnailUrl(job(ComposeStatus.DONE, NOW.plusNanos(1)), event)).isEqualTo("https://s3/thumb");
            assertThat(service.thumbnailUrl(job(ComposeStatus.DONE, NOW), event)).isNull();
            assertThat(service.thumbnailUrl(job(ComposeStatus.PENDING, NOW.plusDays(3)), event)).isNull();
            assertThat(service.thumbnailUrl(job(ComposeStatus.FAILED, NOW.plusDays(3)), event)).isNull();
        }
    }

    @Nested
    @DisplayName("download — 저장 주소")
    class Download {

        @Test
        @DisplayName("끝난 결과: 「행사 이름-찍은 시각.확장자」로 내려받는 짧은 주소와 그 만료 시각(지금 + 짧은 수명)")
        void signsAttachmentWithEventNameAndTakenAt() {
            ComposeJob job = doneJob(NOW.plusNanos(1));
            givenAccessTo(job);
            given(fileStorageService.shortDownloadUrl(RESULT_KEY, "민지 ♥ 준호-20261120-090507.jpg")).willReturn("https://s3/dl");

            DownloadUrlResponse response = service.download(PRINCIPAL);

            assertThat(response.url()).isEqualTo("https://s3/dl");
            assertThat(response.expiresAt()).isEqualTo(OffsetDateTime.parse("2026-12-01T12:05:00+09:00"));
        }

        @Test
        @DisplayName("참가자 재방문 다운로드도 같은 주소·같은 검사다 — 결과 토큰을 읽지 않는다")
        void participantDownloadSharesChecks() {
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
            given(fileStorageService.shortDownloadUrl(RESULT_KEY, "민지 ♥ 준호-20261120-090507.jpg")).willReturn("https://s3/dl");

            assertThat(service.downloadForParticipant(doneJob(NOW.plusDays(1))).url()).isEqualTo("https://s3/dl");
            assertThatThrownBy(() -> service.downloadForParticipant(doneJob(NOW)))
                    .extracting("errorCode").isEqualTo(ResultErrorCode.EXPIRED);
            then(resultAccessRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("기한이 된 그 시각부터, 그리고 삭제·정리된 결과는 RESULT 만료다 — 서명하지 않는다")
        void expiredOrDeleted() {
            ComposeJob deleted = doneJob(NOW.plusDays(3));
            ReflectionTestUtils.setField(deleted, "deletedAt", NOW.minusHours(1));
            ComposeJob purged = doneJob(NOW.plusDays(3));
            ReflectionTestUtils.setField(purged, "purgedAt", NOW.minusHours(1));

            for (ComposeJob job : new ComposeJob[]{doneJob(NOW), deleted, purged}) {
                givenAccessTo(job);
                assertThatThrownBy(() -> service.download(PRINCIPAL))
                        .isInstanceOf(BusinessException.class)
                        .extracting("errorCode").isEqualTo(ResultErrorCode.EXPIRED);
            }
            then(fileStorageService).should(never()).shortDownloadUrl(any(), any());
        }

        @Test
        @DisplayName("아직 안 끝났거나 결과 key 가 없으면 준비 전이다 — 단 기한이 지났으면 만료가 먼저다")
        void notReady() {
            for (ComposeJob job : new ComposeJob[]{job(ComposeStatus.PENDING, NOW.plusDays(3)),
                    job(ComposeStatus.FAILED, NOW.plusDays(3)), job(ComposeStatus.DONE, NOW.plusDays(3))}) {
                givenAccessTo(job);
                assertThatThrownBy(() -> service.download(PRINCIPAL))
                        .extracting("errorCode").isEqualTo(ResultErrorCode.NOT_READY);
            }
            givenAccessTo(job(ComposeStatus.PENDING, NOW.minusDays(1)));
            assertThatThrownBy(() -> service.download(PRINCIPAL))
                    .extracting("errorCode").isEqualTo(ResultErrorCode.EXPIRED);
            then(fileStorageService).should(never()).shortDownloadUrl(any(), any());
        }
    }

    // ── fixtures ──────────────────────────────

    private void givenAccessTo(ComposeJob job) {
        given(resultAccessRepository.findById(70L)).willReturn(Optional.of(new ResultAccess("hash", JOB_ID)));
        given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job));
        given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
    }

    /** 행사 참가자 작업 — 경험 버전 11, 만든 시각 2026-11-20 09:05:07. retainUntil 이 null 이면 약정 없는 옛 작업 */
    private static ComposeJob job(ComposeStatus status, LocalDateTime retainUntil) {
        ComposeJob job = ComposeJob.forParticipant(77L, ROOT, 7L, "idem", ComposeFixtures.SOURCE_KEYS,
                ComposeFixtures.spec(), EVENT_ID, 3L, 11L, 12L);
        ReflectionTestUtils.setField(job, "id", JOB_ID);
        ReflectionTestUtils.setField(job, "status", status);
        ReflectionTestUtils.setField(job, "createdAt", CREATED);
        job.fixRetention(retainUntil);
        return job;
    }

    private static ComposeJob doneJob(LocalDateTime retainUntil) {
        ComposeJob job = job(ComposeStatus.DONE, retainUntil);
        ReflectionTestUtils.setField(job, "resultKey", RESULT_KEY);
        return job;
    }
}
