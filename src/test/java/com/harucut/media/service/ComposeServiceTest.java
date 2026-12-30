package com.harucut.media.service;

import com.harucut.support.UserFixtures;
import com.harucut.support.ComposeFixtures;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.frame.cell.FreeCellsGate;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.entity.Frame;
import com.harucut.frame.enums.FrameType;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.frame.service.FrameService;
import com.harucut.media.compose.ComposeInputFingerprint;
import com.harucut.media.compose.ComposeMetrics;
import com.harucut.media.compose.ComposeOutputPolicy;
import com.harucut.media.compose.ComposeRequestedEvent;
import com.harucut.media.compose.ComposeFailureCode;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.media.compose.ComposeSpecAssembler;
import com.harucut.media.dto.ComposeJobResponse;
import com.harucut.media.dto.ComposeRequest;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.entity.UserMedia;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.exception.MediaErrorCode;
import com.harucut.media.policy.MediaSubscriptionPolicy;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.repository.UserMediaRepository;
import com.harucut.push.service.PushMessage;
import com.harucut.push.service.PushRequestedEvent;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.media.compose.ComposeRetryPolicy;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@DisplayName("ComposeService")
class ComposeServiceTest {

    private static final String PUBLIC_ID = "AbCdEf12Gh01";
    private static final Long FRAME_ID = 7L;
    private static final Long JOB_ID = 5L;
    private static final String IDEM_KEY = "b7e2c1d0-idem";
    private static final List<String> SOURCE_KEYS = List.of(
            "uploads/users/AbCdEf12Gh01/fourcuts/sources/1.jpg",
            "uploads/users/AbCdEf12Gh01/fourcuts/sources/2.jpg",
            "uploads/users/AbCdEf12Gh01/fourcuts/sources/3.jpg",
            "uploads/users/AbCdEf12Gh01/fourcuts/sources/4.jpg");
    private static final String RESULT_KEY =
            "uploads/users/AbCdEf12Gh01/fourcuts/job-" + JOB_ID + ".jpg";
    private static final String THUMB_KEY =
            "uploads/users/AbCdEf12Gh01/fourcuts/job-" + JOB_ID + "-thumb.jpg";

    @Mock
    private UserRepository userRepository;

    @Mock
    private ComposeJobRepository composeJobRepository;

    @Mock
    private UserMediaRepository userMediaRepository;

    @Mock
    private FrameService frameService;

    @Mock
    private ComposeSpecAssembler composeSpecAssembler;

    @Mock
    private S3Deleter s3Deleter;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private EntitlementService entitlementService;

    @Mock
    private ComposeRateLimit composeRateLimit;

    @Mock private MediaSubscriptionPolicy mediaSubscriptionPolicy;
    @Mock private FileStorageService fileStorageService;

    private ComposeService composeService;
    private User user;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        // 2026-07-20T10:00 UTC 고정 — 완성본 기본 파일명(harucut_타임스탬프) 검증용
        Clock fixed = Clock.fixed(Instant.parse("2026-07-20T10:00:00Z"), ZoneOffset.UTC);
        composeService = new ComposeService(userRepository, composeJobRepository,
                userMediaRepository, frameService, composeSpecAssembler, new FreeCellsGate(false, JsonMapper.builder().build()), s3Deleter,
                eventPublisher, new ComposeMetrics(registry = new SimpleMeterRegistry()), fixed, JsonMapper.builder().build(),
                entitlementService, new ComposeOutputPolicy(1),
                new ComposeRetryPolicy(Duration.ofMinutes(10)),
                composeRateLimit, mediaSubscriptionPolicy, fileStorageService);
        lenient().when(composeRateLimit.tryAcquire(anyString())).thenReturn(true);
        user = UserFixtures.withId(User.localUser("owner@harucut.com", "encoded", "소유자"), 1L);
        // 결과 key 는 작업이 생성 때 고정한 storage_root(= 사용자 폴더)에서 나온다
        ReflectionTestUtils.setField(user, "publicId", PUBLIC_ID);
    }

    @Nested
    @DisplayName("requestCompose — 접수")
    class RequestCompose {

        // 2026-11-30 보안 점검 — 한 계정의 반복 접수가 Lambda 비용·대기열을 끝없이 늘리던 일
        @Test
        @DisplayName("10분 상한을 넘은 새 접수는 GEN-061 이고 작업을 만들지 않는다")
        void rejectsWhenOverUserLimit() {
            givenUser();
            Frame frame = frame();
            given(frameService.getComposableFrame(user, FRAME_ID)).willReturn(frame);
            given(composeSpecAssembler.assemble(frame, null)).willReturn(spec());
            given(composeRateLimit.tryAcquire(PUBLIC_ID)).willReturn(false);

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.TOO_MANY_REQUESTS);
            then(composeJobRepository).should(never()).save(any());
        }

        // Codex 리뷰 #78 — 잘못된 요청(남의 원본·없는 프레임)이 한도를 써 버리면 뒤의 정상 접수가 429 를 받았다
        @Test
        @DisplayName("검사에 걸린 요청은 합성 한도를 쓰지 않는다")
        void invalidRequestDoesNotConsumeLimit() {
            givenUser();

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID,
                    request(List.of("uploads/users/someone-else/fourcuts/sources/a.png"))))
                    .isInstanceOf(BusinessException.class);
            then(composeRateLimit).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("정상 접수: Job을 저장하고 커밋 후 실행할 이벤트를 발행한다")
        void acceptsAndPublishes() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            Frame frame = frame();
            given(frameService.getComposableFrame(user, FRAME_ID)).willReturn(frame);
            ComposeSpec spec = spec();
            given(composeSpecAssembler.assemble(frame, null)).willReturn(spec);
            given(composeJobRepository.save(any())).willAnswer(invocation -> {
                ComposeJob job = invocation.getArgument(0);
                ReflectionTestUtils.setField(job, "id", JOB_ID);
                return job;
            });

            ComposeJobResponse response =
                    composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS));

            assertThat(response.jobId()).isEqualTo(JOB_ID);
            assertThat(response.status()).isEqualTo(ComposeStatus.PENDING);
            ArgumentCaptor<ComposeRequestedEvent> captor = ArgumentCaptor.captor();
            then(eventPublisher).should().publishEvent(captor.capture());
            ComposeRequestedEvent event = captor.getValue();
            assertThat(event.jobId()).isEqualTo(JOB_ID);
            assertThat(event.resultKey()).isEqualTo(RESULT_KEY);
            assertThat(event.thumbnailKey()).isEqualTo(THUMB_KEY);
            assertThat(event.sourceKeys()).containsExactlyElementsOf(SOURCE_KEYS);
            assertThat(event.spec()).isEqualTo(spec);
            // 업로드 발급 때 남긴 24시간 정리 책임을 작업이 가져간다
            SOURCE_KEYS.forEach(key -> then(s3Deleter).should().release(key));
            assertThat(requests("accepted")).isEqualTo(1);
            assertThat(requests("replayed")).isZero();
        }

        @Test
        @DisplayName("접수 때 출력 계약과 입력 지문을 작업에 굳힌다 — 지문은 저장될 spec JSON·원본 순서·계약으로 만든다")
        void fixesContractAndFingerprintAtAcceptance() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            Frame frame = frame();
            given(frameService.getComposableFrame(user, FRAME_ID)).willReturn(frame);
            given(composeSpecAssembler.assemble(frame, null)).willReturn(spec());
            ArgumentCaptor<ComposeJob> saved = ArgumentCaptor.captor();
            given(composeJobRepository.save(saved.capture())).willAnswer(inv -> inv.getArgument(0));

            composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS));

            assertThat(saved.getValue().getRenderContract()).isEqualTo(1);   // 이 시험의 ComposeOutputPolicy(1)
            assertThat(saved.getValue().getInputFingerprint()).isEqualTo(ComposeInputFingerprint.of(
                    JsonMapper.builder().build().writeValueAsString(spec()), SOURCE_KEYS, 1));
            ArgumentCaptor<ComposeRequestedEvent> event = ArgumentCaptor.captor();
            then(eventPublisher).should().publishEvent(event.capture());
            assertThat(event.getValue().contract()).isEqualTo(1);
            assertThat(event.getValue().inputFingerprint()).isEqualTo(saved.getValue().getInputFingerprint());
        }

        @Test
        @DisplayName("내 원본 폴더로 시작해도 .. 가 든 key 는 403 이다 — 폴더 접두사 검사만으로는 통과했을 입력")
        void traversalUnderOwnSourceFolderForbidden() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            List<String> keys = List.of(SOURCE_KEYS.get(0), SOURCE_KEYS.get(1), SOURCE_KEYS.get(2),
                    "uploads/users/AbCdEf12Gh01/fourcuts/sources/../../../SomeoneElse1/profile/a.png");

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(keys)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.FORBIDDEN);
            then(composeJobRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("원본 key가 presigned URL로 와도 정규화된 key로 저장된다")
        void sourceUrlsNormalized() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            Frame frame = frame();
            given(frameService.getComposableFrame(user, FRAME_ID)).willReturn(frame);
            given(composeSpecAssembler.assemble(frame, null)).willReturn(spec());
            given(composeJobRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            List<String> urls = SOURCE_KEYS.stream()
                    .map(key -> "https://harucut-test.s3.amazonaws.com/" + key + "?X-Amz-Signature=x")
                    .toList();

            composeService.requestCompose(PUBLIC_ID, request(urls));

            ArgumentCaptor<ComposeJob> captor = ArgumentCaptor.captor();
            then(composeJobRepository).should().save(captor.capture());
            assertThat(captor.getValue().sourceKeys()).containsExactlyElementsOf(SOURCE_KEYS);
        }

        @Test
        @DisplayName("같은 멱등 key의 재요청은 기존 Job을 돌려주고 아무것도 새로 하지 않는다")
        void idempotentReplay() {
            givenUser();
            ComposeJob existing = doneJob(RESULT_KEY, 42L);
            givenVisibleResult();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.of(existing));

            ComposeJobResponse response =
                    composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS));

            assertThat(response.status()).isEqualTo(ComposeStatus.DONE);
            assertThat(response.mediaId()).isEqualTo(42L);
            assertThat(response.viewUrl()).isEqualTo("https://storage/photo.jpg");
            then(composeJobRepository).should(never()).save(any());
            then(eventPublisher).shouldHaveNoInteractions();
            then(frameService).shouldHaveNoInteractions();
            assertThat(requests("replayed")).isEqualTo(1);
            assertThat(requests("accepted")).isZero();
        }

        @Test
        @DisplayName("같은 멱등 key 에 다른 원본이 오면 409 MEDIA-001 이다")
        void sameKeyDifferentSourcesConflicts() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.of(doneJob(RESULT_KEY, 42L)));
            List<String> others = List.of(SOURCE_KEYS.get(1), SOURCE_KEYS.get(0),
                    SOURCE_KEYS.get(2), SOURCE_KEYS.get(3));

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(others)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(MediaErrorCode.IDEMPOTENCY_KEY_REUSED);
            then(composeJobRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("같은 멱등 key 에 다른 프레임이 오면 409 다")
        void sameKeyDifferentFrameConflicts() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.of(job()));

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID,
                    new ComposeRequest(FRAME_ID + 1, SOURCE_KEYS, IDEM_KEY, null)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(MediaErrorCode.IDEMPOTENCY_KEY_REUSED);
        }

        @Test
        @DisplayName("원본을 URL 로 감싸 보낸 재요청도 같은 요청으로 본다 — 정규화한 뒤 비교한다")
        void urlWrappedReplayMatches() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.of(job()));
            List<String> urls = SOURCE_KEYS.stream()
                    .map(key -> "https://harucut-test.s3.amazonaws.com/" + key + "?X-Amz-Signature=x")
                    .toList();

            assertThat(composeService.requestCompose(PUBLIC_ID, request(urls)).status())
                    .isEqualTo(ComposeStatus.PENDING);
        }

        @Test
        @DisplayName("배경색은 요청에 있을 때만 비교한다 — 같은 색은 재생, 다른 색은 409")
        void backgroundColorComparedOnlyWhenSent() {
            ComposeJob job = job();   // spec 배경 #FFE4E1

            assertThat(ComposeService.sameRequest(job, FRAME_ID, SOURCE_KEYS, null)).isTrue();
            assertThat(ComposeService.sameRequest(job, FRAME_ID, SOURCE_KEYS, "#ffe4e1")).isTrue();
            assertThat(ComposeService.sameRequest(job, FRAME_ID, SOURCE_KEYS, "#000000")).isFalse();
        }

        @Test
        @DisplayName("이미지 배경으로 접수된 작업에 배경색을 실어 다시 보내면 다른 요청이다 — 색을 안 보내면 재생")
        void backgroundColorAgainstImageBackgroundIsDifferentRequest() {
            ComposeJob job = ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, new ComposeSpec(2000, 6000,
                    ComposeFixtures.imageBackground("uploads/users/AbCdEf12Gh01/backgrounds/bg.png", 1.0),
                    FrameType.CLASSIC.getLayout().slots(), List.of(false, false, false, false), List.of(), null));

            assertThat(ComposeService.sameRequest(job, FRAME_ID, SOURCE_KEYS, null)).isTrue();
            assertThat(ComposeService.sameRequest(job, FRAME_ID, SOURCE_KEYS, "#FFFFFF")).isFalse();
        }

        @Test
        @DisplayName("동시 중복의 패자는 승자의 Job 을 다시 읽어 돌려받는다")
        void replayAfterConflictReturnsWinner() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.of(job()));

            assertThat(composeService.replayAfterConflict(PUBLIC_ID, request(SOURCE_KEYS)).jobId())
                    .isEqualTo(JOB_ID);
        }

        @Test
        @DisplayName("동시 중복인데 승자가 없으면 null — 다른 제약 위반이라 호출자가 원래 예외를 던진다")
        void replayAfterConflictWithoutWinner() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());

            assertThat(composeService.replayAfterConflict(PUBLIC_ID, request(SOURCE_KEYS))).isNull();
        }

        @Test
        @DisplayName("남의 원본 key는 403 GEN-021이고 Job이 만들어지지 않는다")
        void othersSourceKeyForbidden() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            List<String> othersKeys = List.of(
                    "uploads/users/SomeoneElse1/fourcuts/sources/1.jpg",
                    SOURCE_KEYS.get(1), SOURCE_KEYS.get(2), SOURCE_KEYS.get(3));

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(othersKeys)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.FORBIDDEN);

            then(composeJobRepository).should(never()).save(any());
            then(eventPublisher).shouldHaveNoInteractions();
        }

        // 합성에 성공하면 sourceKeys 가 전부 삭제된다(completeJob). 내 폴더라는 것만 확인하면
        // 사용자가 자기 프로필 사진·스티커 key 를 원본 자리에 넣어 자기 자산을 지울 수 있다 —
        // 그 스티커를 쓰는 프레임의 이후 합성이 전부 영구 실패한다
        @Test
        @DisplayName("내 key라도 원본 폴더 밖이면 403이다 — 자기 자산 자폭 차단")
        void ownKeyOutsideSourceFolderForbidden() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            List<String> myOtherFolderKeys = List.of(
                    "uploads/users/" + PUBLIC_ID + "/components/sticker.png",
                    SOURCE_KEYS.get(1), SOURCE_KEYS.get(2), SOURCE_KEYS.get(3));

            assertThatThrownBy(() ->
                    composeService.requestCompose(PUBLIC_ID, request(myOtherFolderKeys)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.FORBIDDEN);

            then(composeJobRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("프레임 관문의 404가 그대로 전파된다 — 남의/없는 프레임")
        void framGatePropagates() {
            givenUser();
            given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY))
                    .willReturn(Optional.empty());
            given(frameService.getComposableFrame(user, FRAME_ID))
                    .willThrow(new BusinessException(GlobalErrorCode.NOT_FOUND));

            assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("completeJob / failJob — 실행 결과 기록")
    class RecordResult {

        @Test
        @DisplayName("완료: 미디어를 만들고(기본 파일명), Job을 DONE으로, 원본 삭제를 예약한다")
        void completeCreatesMediaAndDeletesSources() {
            ComposeJob job = job();
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job));
            given(composeJobRepository.markDone(JOB_ID, RESULT_KEY, null, null,
                    ComposeStatus.PENDING, ComposeStatus.DONE)).willReturn(1);
            given(userMediaRepository.save(any())).willAnswer(invocation -> {
                UserMedia media = invocation.getArgument(0);
                ReflectionTestUtils.setField(media, "id", 42L);
                return media;
            });

            assertThat(composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY)).isTrue();

            ArgumentCaptor<UserMedia> captor = ArgumentCaptor.captor();
            then(userMediaRepository).should().save(captor.capture());
            assertThat(captor.getValue().getS3Key()).isEqualTo(RESULT_KEY);
            assertThat(captor.getValue().getThumbnailKey()).isEqualTo(THUMB_KEY);
            // 확장자는 s3Key에서 파생된다(DisplayNames) — 결과물이 .jpg가 되면 표시 이름도 따라온다
            assertThat(captor.getValue().getDisplayName()).isEqualTo("harucut_20260720_100000.jpg");
            then(composeJobRepository).should().attachMedia(JOB_ID, 42L);
            then(s3Deleter).should().deleteAfterCommit(SOURCE_KEYS, ComposeService.INPUT_PUT_WINDOW);
            // 개인 작업 완료 푸시 — 전이를 이긴 이 트랜잭션에서만
            then(eventPublisher).should().publishEvent(new PushRequestedEvent(1L, PushMessage.composeDone(JOB_ID)));
        }

        @Test
        @DisplayName("읽은 뒤 다른 통지가 먼저 전이했으면(UPDATE 0행) 미디어도 삭제도 없다")
        void completeLosesRace() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markDone(JOB_ID, RESULT_KEY, null, null,
                    ComposeStatus.PENDING, ComposeStatus.DONE)).willReturn(0);

            assertThat(composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY)).isFalse();

            then(userMediaRepository).shouldHaveNoInteractions();
            then(s3Deleter).shouldHaveNoInteractions();
            then(eventPublisher).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("이미 끝난 Job의 완료 호출은 아무것도 안 한다 — 재실행 경합 보호")
        void completeIgnoredWhenNotPending() {
            given(composeJobRepository.findById(JOB_ID))
                    .willReturn(Optional.of(failedJob("먼저 실패로 기록됨")));

            assertThat(composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY)).isFalse();

            then(userMediaRepository).shouldHaveNoInteractions();
            then(s3Deleter).shouldHaveNoInteractions();
            then(composeJobRepository).should(never())
                    .markDone(any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("실패 기록: FAILED 로 전이하고 원본 삭제를 예약한다. 없는 Job이면 조용히 지나간다")
        void failRecordsReasonAndDeletesSources() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markFailed(JOB_ID, "원본을 읽을 수 없다", ComposeFailureCode.UNKNOWN, null,
                    ComposeStatus.PENDING, ComposeStatus.FAILED)).willReturn(1);
            given(composeJobRepository.findById(999L)).willReturn(Optional.empty());

            assertThat(composeService.failJob(JOB_ID, "원본을 읽을 수 없다", ComposeFailureCode.UNKNOWN)).isTrue();
            then(s3Deleter).should().deleteAfterCommit(SOURCE_KEYS, ComposeService.INPUT_PUT_WINDOW);
            // 실패한 작업의 결과·썸네일 자리는 지금 한 번, 늦은 실행이 쓸 수 있는 기간 뒤 한 번 더 지운다(R5 D09)
            then(s3Deleter).should().deleteAfterCommit(List.of(RESULT_KEY, THUMB_KEY), ComposeService.LATE_WRITE_WINDOW);
            then(eventPublisher).should().publishEvent(
                    new PushRequestedEvent(1L, PushMessage.composeFailed(JOB_ID, "UNKNOWN")));

            assertThat(composeService.failJob(999L, "이유", ComposeFailureCode.UNKNOWN)).isFalse();
        }

        @Test
        @DisplayName("지난 시도의 실패(시도 번호 불일치 → UPDATE 0행)는 반영하지 않는다 — 원본도 결과 자리도 건드리지 않는다")
        void staleAttemptFailureIgnored() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markFailed(JOB_ID, "늦은 1차 실패", ComposeFailureCode.RENDER_FAILED, 1,
                    ComposeStatus.PENDING, ComposeStatus.FAILED)).willReturn(0);

            assertThat(composeService.failJob(JOB_ID, "늦은 1차 실패", ComposeFailureCode.RENDER_FAILED, 1)).isFalse();
            then(s3Deleter).shouldHaveNoInteractions();
            then(eventPublisher).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("출력 계약 2 작업은 검증한 체크섬 쌍 없이 완료하지 않는다")
        void verifiedContractRequiresChecksums() {
            ComposeJob job = job();
            job.fixRenderContract(2);
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job));

            assertThatThrownBy(() -> composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY))
                    .isInstanceOf(IllegalStateException.class);
            then(composeJobRepository).should(never()).markDone(any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("출력 계약 2 작업은 체크섬이 하나만 있어도 완료하지 않는다 — 결과만·썸네일만 둘 다")
        void verifiedContractRequiresBothChecksums() {
            ComposeJob job = job();
            job.fixRenderContract(2);
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job));

            assertThatThrownBy(() -> composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY, "UkVT", null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("출력 계약 2");
            assertThatThrownBy(() -> composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY, null, "VEhVTUI="))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("출력 계약 2");
            then(composeJobRepository).should(never()).markDone(any(), any(), any(), any(), any(), any());
            then(s3Deleter).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("출력 계약 2 작업은 검증한 체크섬 쌍과 함께 DONE 으로 전이한다 — 쌍이 작업에 남는다")
        void verifiedContractCompletesWithChecksums() {
            ComposeJob job = job();
            job.fixRenderContract(2);
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job));
            given(composeJobRepository.markDone(JOB_ID, RESULT_KEY, "UkVT", "VEhVTUI=",
                    ComposeStatus.PENDING, ComposeStatus.DONE)).willReturn(1);
            given(userMediaRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

            assertThat(composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY, "UkVT", "VEhVTUI=")).isTrue();

            then(s3Deleter).should().deleteAfterCommit(SOURCE_KEYS, ComposeService.INPUT_PUT_WINDOW);
        }

        @Test
        @DisplayName("예전 계약(1) 작업도 체크섬을 받으면 그대로 적는다 — 계약 검사는 계약 2 작업에만 건다")
        void legacyContractAcceptsChecksums() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markDone(JOB_ID, RESULT_KEY, "UkVT", "VEhVTUI=",
                    ComposeStatus.PENDING, ComposeStatus.DONE)).willReturn(1);
            given(userMediaRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));

            assertThat(composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY, "UkVT", "VEhVTUI=")).isTrue();
        }

        @Test
        @DisplayName("완료하려는 작업 행이 없으면 예외다 — 통지를 지우지 않고 재전달에 맡긴다(소비자는 그 전에 discardIfJobGone 으로 거른다)")
        void completeMissingJobThrows() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> composeService.completeJob(JOB_ID, RESULT_KEY, THUMB_KEY))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("합성 Job이 사라졌다: " + JOB_ID);
            then(userMediaRepository).shouldHaveNoInteractions();
            then(s3Deleter).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("긴 사유는 255자로 잘려 UPDATE 된다")
        void failTruncatesReason() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markFailed(any(), any(), any(), any(), any(), any())).willReturn(1);

            composeService.failJob(JOB_ID, "x".repeat(300), ComposeFailureCode.UNKNOWN);

            then(composeJobRepository).should().markFailed(JOB_ID, "x".repeat(255), ComposeFailureCode.UNKNOWN, null,
                    ComposeStatus.PENDING, ComposeStatus.FAILED);
        }

        @Test
        @DisplayName("이미 끝난 Job 의 실패(UPDATE 0행)는 원본을 지우지 않는다 — 늦은 실패가 성공 뒤를 건드리지 않는다")
        void failLosesRace() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markFailed(any(), any(), any(), any(), any(), any())).willReturn(0);

            assertThat(composeService.failJob(JOB_ID, "뒤늦은 실패", ComposeFailureCode.UNKNOWN)).isFalse();
            then(s3Deleter).shouldHaveNoInteractions();
            then(eventPublisher).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("getJob — 폴링")
    class GetJob {

        @Test
        void doneIncludesCurrentOwnedMedia() {
            givenUser();
            given(composeJobRepository.findByIdAndUser(JOB_ID, user)).willReturn(Optional.of(doneJob(RESULT_KEY, 42L)));
            givenVisibleResult();

            ComposeJobResponse response = composeService.getJob(PUBLIC_ID, JOB_ID);
            assertThat(response.viewUrl()).isEqualTo("https://storage/photo.jpg");
            assertThat(response.displayName()).isEqualTo("변경된 이름.jpg");
        }

        @Test
        void expiredOrDeletedMediaKeepsDoneWithoutSigning() {
            givenUser();
            given(composeJobRepository.findByIdAndUser(JOB_ID, user)).willReturn(Optional.of(doneJob(RESULT_KEY, 42L)));
            UserMedia expired = UserMedia.of(user, RESULT_KEY, null, "만료.jpg");
            given(userMediaRepository.findByIdAndUser(42L, user)).willReturn(Optional.of(expired)).willReturn(Optional.empty());

            ComposeJobResponse first = composeService.getJob(PUBLIC_ID, JOB_ID);
            assertThat(first.status()).isEqualTo(ComposeStatus.DONE);
            assertThat(first.viewUrl()).isNull();
            assertThat(first.displayName()).isNull();
            assertThat(composeService.getJob(PUBLIC_ID, JOB_ID).viewUrl()).isNull();
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("DONE 인데 미디어 id 가 없는 Job 은 보관함을 찾지 않고 상태만 준다")
        void doneWithoutMediaIdSkipsLookup() {
            givenUser();
            given(composeJobRepository.findByIdAndUser(JOB_ID, user)).willReturn(Optional.of(doneJob(RESULT_KEY, null)));

            ComposeJobResponse response = composeService.getJob(PUBLIC_ID, JOB_ID);

            assertThat(response.status()).isEqualTo(ComposeStatus.DONE);
            assertThat(response.mediaId()).isNull();
            assertThat(response.viewUrl()).isNull();
            then(userMediaRepository).shouldHaveNoInteractions();
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("남의/없는 Job은 404 GEN-031이다")
        void hiddenJob() {
            givenUser();
            given(composeJobRepository.findByIdAndUser(JOB_ID, user)).willReturn(Optional.empty());

            assertThatThrownBy(() -> composeService.getJob(PUBLIC_ID, JOB_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.NOT_FOUND);
        }

        @Test
        @DisplayName("실패한 Job은 사유가 실려 나간다")
        void failedJobCarriesReason() {
            givenUser();
            given(composeJobRepository.findByIdAndUser(JOB_ID, user))
                    .willReturn(Optional.of(failedJob("원본 유실")));

            ComposeJobResponse response = composeService.getJob(PUBLIC_ID, JOB_ID);

            assertThat(response.status()).isEqualTo(ComposeStatus.FAILED);
            assertThat(response.failureReason()).isEqualTo("원본 유실");
        }
    }

    @Test
    @DisplayName("합성 스펙이 spec_json(8000자)을 넘으면 저장 전에 400 FRAME-004 — DB 오류(500)가 아니다")
    void specTooLargeRejectedBeforeSave() {
        givenUser();
        given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey("U:1", IDEM_KEY)).willReturn(Optional.empty());
        Frame frame = frame();
        given(frameService.getComposableFrame(user, FRAME_ID)).willReturn(frame);
        List<ComposeSpec.Layer> layers = IntStream.range(0, 80)
                .mapToObj(i -> new ComposeSpec.Layer("uploads/users/abc/components/layer-" + i + ".png",
                        1.0, 2.0, 3.0, 4.0, 1.0, 0.0, i, 1.0))
                .toList();
        given(composeSpecAssembler.assemble(frame, null)).willReturn(ComposeFixtures.spec("#FFE4E1", layers));

        assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);
        then(composeJobRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("합성 스펙이 정확히 8000자면 받는다 — 8001자부터 거절")
    void specAtColumnLimitAccepted() {
        JsonMapper mapper = JsonMapper.builder().build();
        int base = mapper.writeValueAsString(specWithLayerKey("")).length();
        ComposeSpec atLimit = specWithLayerKey("k".repeat(8000 - base));
        ComposeSpec overLimit = specWithLayerKey("k".repeat(8001 - base));
        assertThat(mapper.writeValueAsString(atLimit)).hasSize(8000);
        given(composeJobRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        ComposeJob accepted = composeService.accept(ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, atLimit));

        assertThat(accepted.getSpec()).isEqualTo(atLimit);
        assertThatThrownBy(() -> composeService.accept(ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, overLimit)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("8001자 > 8000")
                .extracting("errorCode").isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);
        then(composeJobRepository).should().save(any());   // 넘은 쪽은 저장까지 가지 않았다
    }

    private static ComposeSpec specWithLayerKey(String key) {
        return ComposeFixtures.spec("#FFE4E1", List.of(new ComposeSpec.Layer(key, 1.0, 2.0, 3.0, 4.0, 1.0, 0.0, 0, 1.0)));
    }

    private double requests(String outcome) {
        return registry.get("harucut.compose.requests").tag("outcome", outcome).counter().count();
    }

    @Test
    @DisplayName("사용자가 없으면 GEN-031이다")
    void unknownUser() {
        given(userRepository.getByPublicId(PUBLIC_ID)).willThrow(new BusinessException(GlobalErrorCode.NOT_FOUND));

        assertThatThrownBy(() -> composeService.requestCompose(PUBLIC_ID, request(SOURCE_KEYS)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(GlobalErrorCode.NOT_FOUND);
    }

    // ── fixtures ──────────────────────────────

    private void givenVisibleResult() {
        UserMedia media = UserMedia.of(user, RESULT_KEY, null, "변경된 이름.jpg");
        var created = LocalDateTime.of(2026, 7, 20, 10, 0);
        ReflectionTestUtils.setField(media, "createdAt", created);
        given(userMediaRepository.findByIdAndUser(42L, user)).willReturn(Optional.of(media));
        given(mediaSubscriptionPolicy.isHistoryAccessible(user.getId(), created)).willReturn(true);
        given(fileStorageService.generatePresignedGetUrl(RESULT_KEY)).willReturn("https://storage/photo.jpg");
    }

    private void givenUser() {
        given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
    }

    private ComposeJob job() {
        ComposeJob job = ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, spec());
        ReflectionTestUtils.setField(job, "id", JOB_ID);
        return job;
    }

    // 전이는 조건부 UPDATE 라 엔티티 메서드가 없다 — 끝난 Job 은 필드를 직접 채워 만든다
    private ComposeJob doneJob(String resultKey, Long mediaId) {
        ComposeJob job = job();
        ReflectionTestUtils.setField(job, "status", ComposeStatus.DONE);
        ReflectionTestUtils.setField(job, "resultKey", resultKey);
        ReflectionTestUtils.setField(job, "mediaId", mediaId);
        return job;
    }

    private ComposeJob failedJob(String reason) {
        ComposeJob job = job();
        ReflectionTestUtils.setField(job, "status", ComposeStatus.FAILED);
        ReflectionTestUtils.setField(job, "failureReason", reason);
        return job;
    }

    private static ComposeRequest request(List<String> sourceKeys) {
        return new ComposeRequest(FRAME_ID, sourceKeys, IDEM_KEY, null);
    }

    private Frame frame() {
        Frame frame = Frame.system("기본", "설명", "uploads/p.png", FrameType.CLASSIC,
                new BackgroundAttributes.Color("#FFE4E1"));
        ReflectionTestUtils.setField(frame, "id", FRAME_ID);
        return frame;
    }

    private static ComposeSpec spec() {
        return ComposeFixtures.spec("#FFE4E1");
    }

    @Nested
    @DisplayName("선점·재실행 조회 — 시각 창과 재접수 예산")
    class Dispatch {

        private static final LocalDateTime NOW = LocalDateTime.of(2026, 7, 20, 10, 0);
        private static final Duration STALE_AFTER = Duration.ofMinutes(10);

        @Test
        @DisplayName("선점을 이기면 방금 올린 시도 번호를 돌려주고, 그 번호의 백오프(1차 = 10~11분) 뒤로 다음 시도를 적는다")
        void claimReturnsAttemptAndSchedulesBackoff() {
            given(composeJobRepository.claim(JOB_ID, NOW, NOW.minusMinutes(10))).willReturn(1);
            given(composeJobRepository.findAttemptNo(JOB_ID)).willReturn(1);

            assertThat(composeService.claim(JOB_ID, STALE_AFTER)).isEqualTo(1);

            ArgumentCaptor<LocalDateTime> next = ArgumentCaptor.captor();
            then(composeJobRepository).should().scheduleNextAttempt(eq(JOB_ID), next.capture());
            assertThat(next.getValue()).isBetween(NOW.plusMinutes(10), NOW.plusMinutes(11));
        }

        @Test
        @DisplayName("선점에 지면 null 이고 다음 시도 시각을 건드리지 않는다")
        void claimLostReturnsNull() {
            given(composeJobRepository.claim(JOB_ID, NOW, NOW.minusMinutes(10))).willReturn(0);

            assertThat(composeService.claim(JOB_ID, STALE_AFTER)).isNull();

            then(composeJobRepository).should(never()).findAttemptNo(any());
            then(composeJobRepository).should(never()).scheduleNextAttempt(any(), any());
        }

        @Test
        @DisplayName("멈춘 작업 조회: stale 창·최대 4회·총 기한 90분·limit 을 그대로 넘기고, 결과·썸네일 key 가 실린 이벤트로 바꾼다")
        void findStalledMapsToEvents() {
            ComposeJob job = job();
            job.fixRenderContract(2);
            job.fixInputFingerprint("fp");
            given(composeJobRepository.findStalled(NOW, NOW.minusMinutes(10), 4, NOW.minusMinutes(90),
                    PageRequest.of(0, 20))).willReturn(List.of(job));

            assertThat(composeService.findStalled(STALE_AFTER, 20)).containsExactly(new ComposeRequestedEvent(
                    JOB_ID, spec(), SOURCE_KEYS, RESULT_KEY, THUMB_KEY, ComposeService.RESULT_FORMAT, 2, null, "fp"));
        }

        @Test
        @DisplayName("재접수 예산을 다 쓴 작업 조회: 같은 창·예산을 넘기고 작업 id 와 지금 시도 번호만 내보낸다")
        void findDispatchExpiredMapsIdAndAttempt() {
            ComposeJob job = job();
            ReflectionTestUtils.setField(job, "attemptNo", 4);
            given(composeJobRepository.findDispatchExpired(NOW.minusMinutes(10), 4, NOW.minusMinutes(90),
                    PageRequest.of(0, 20))).willReturn(List.of(job));

            assertThat(composeService.findDispatchExpired(STALE_AFTER, 20))
                    .containsExactly(new ComposeService.ExpiredDispatch(JOB_ID, 4));
        }
    }

    @Nested
    @DisplayName("행사 참가자 작업 — 계정이 없고 이용권 예약이 걸려 있다")
    class ParticipantJob {

        private static final String ROOT = "uploads/events/9/runs/3/";

        private ComposeJob participantJob() {
            ComposeJob job = ComposeJob.forParticipant(77L, ROOT, FRAME_ID, IDEM_KEY, SOURCE_KEYS, spec(), 9L, 3L, 11L, 12L);
            ReflectionTestUtils.setField(job, "id", JOB_ID);
            return job;
        }

        @Test
        @DisplayName("완료: 보관함·푸시 없이 이용권 예약을 확정하고 원본을 지운다")
        void completeCommitsEntitlementWithoutMedia() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(participantJob()));
            given(composeJobRepository.markDone(JOB_ID, ROOT + "fourcuts/job-5.jpg", null, null,
                    ComposeStatus.PENDING, ComposeStatus.DONE)).willReturn(1);

            assertThat(composeService.completeJob(JOB_ID, ROOT + "fourcuts/job-5.jpg", ROOT + "fourcuts/job-5-thumb.jpg")).isTrue();

            then(entitlementService).should().commit(JOB_ID);
            then(userMediaRepository).shouldHaveNoInteractions();
            then(eventPublisher).shouldHaveNoInteractions();
            then(s3Deleter).should().deleteAfterCommit(SOURCE_KEYS, ComposeService.INPUT_PUT_WINDOW);
        }

        @Test
        @DisplayName("최종 실패: 푸시 없이 예약을 돌려주고, 원본과 회차 폴더의 결과·썸네일 자리를 지운다")
        void failReleasesEntitlementWithoutPush() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(participantJob()));
            given(composeJobRepository.markFailed(JOB_ID, "렌더 실패", ComposeFailureCode.RENDER_FAILED, 2,
                    ComposeStatus.PENDING, ComposeStatus.FAILED)).willReturn(1);

            assertThat(composeService.failJob(JOB_ID, "렌더 실패", ComposeFailureCode.RENDER_FAILED, 2)).isTrue();

            then(entitlementService).should().release(JOB_ID);
            then(eventPublisher).shouldHaveNoInteractions();
            then(s3Deleter).should().deleteAfterCommit(SOURCE_KEYS, ComposeService.INPUT_PUT_WINDOW);
            then(s3Deleter).should().deleteAfterCommit(
                    List.of(ROOT + "fourcuts/job-5.jpg", ROOT + "fourcuts/job-5-thumb.jpg"), ComposeService.LATE_WRITE_WINDOW);
        }

        @Test
        @DisplayName("개인 작업은 이용권을 건드리지 않는다 — 완료도 실패도")
        void personalJobNeverTouchesEntitlement() {
            given(composeJobRepository.findById(JOB_ID)).willReturn(Optional.of(job()));
            given(composeJobRepository.markFailed(any(), any(), any(), any(), any(), any())).willReturn(1);

            composeService.failJob(JOB_ID, "실패", ComposeFailureCode.UNKNOWN);

            then(entitlementService).shouldHaveNoInteractions();
        }
    }

    @Test
    @DisplayName("통지가 왔는데 작업 행이 없으면(탈퇴) 결과 자리를 재삭제까지 걸어 지운다 — 있으면 건드리지 않는다")
    void discardsOutputsOfMissingJob() {
        given(composeJobRepository.existsById(99L)).willReturn(false);
        given(composeJobRepository.existsById(100L)).willReturn(true);

        assertThat(composeService.discardIfJobGone(100L, "uploads/r.jpg", "uploads/t.jpg")).isFalse();
        then(s3Deleter).shouldHaveNoInteractions();

        assertThat(composeService.discardIfJobGone(99L, "uploads/r.jpg", "uploads/t.jpg")).isTrue();
        then(s3Deleter).should().deleteAfterCommit(Arrays.asList("uploads/r.jpg", "uploads/t.jpg"), ComposeService.LATE_WRITE_WINDOW);
    }

    @Test
    @DisplayName("입력 지문 대조 — 같으면 통과, 다르면 거절. 지문이 없는 작업·없는 작업은 대조하지 않는다")
    void sameInputCompares() {
        ComposeJob job = ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, spec());
        job.fixInputFingerprint("fp");
        given(composeJobRepository.findById(1L)).willReturn(Optional.of(job));
        given(composeJobRepository.findById(2L)).willReturn(Optional.of(ComposeJob.create(user, FRAME_ID, IDEM_KEY, SOURCE_KEYS, spec())));
        given(composeJobRepository.findById(3L)).willReturn(Optional.empty());

        assertThat(composeService.sameInput(1L, "fp")).isTrue();
        assertThat(composeService.sameInput(1L, "other")).isFalse();
        assertThat(composeService.sameInput(1L, null)).isFalse();
        assertThat(composeService.sameInput(2L, "anything")).isTrue();
        assertThat(composeService.sameInput(3L, "anything")).isTrue();
    }
}
