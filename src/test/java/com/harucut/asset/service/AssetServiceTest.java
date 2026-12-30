package com.harucut.asset.service;

import com.harucut.support.UserFixtures;
import com.harucut.asset.dto.AssetResponse;
import com.harucut.asset.dto.UploadIntentRequest;
import com.harucut.asset.dto.UploadIntentResponse;
import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.enums.AssetStatus;
import com.harucut.asset.exception.AssetErrorCode;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.storage.config.StorageProperties;
import com.harucut.storage.dto.PresignedPut;
import com.harucut.storage.dto.StoredObject;
import com.harucut.storage.enums.ContentType;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.service.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import com.harucut.storage.service.S3Deleter;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Semaphore;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.storage.dto.PresignedUploadRequest;
import com.harucut.workspace.enums.WorkspaceRole;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("AssetService")
class AssetServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-26T01:00:00Z");

    @Mock private AssetRepository assetRepository;
    @Mock private UserRepository userRepository;
    @Mock private WorkspaceService workspaceService;
    @Mock private FileStorageService fileStorageService;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private S3Deleter s3Deleter;

    private AssetService service;
    private User user;
    private Workspace personal;

    @BeforeEach
    void setUp() {
        given(transactionManager.getTransaction(any())).willReturn(new SimpleTransactionStatus());
        StorageProperties properties = new StorageProperties(
                new StorageProperties.Upload(Duration.ofMinutes(10), true),
                new StorageProperties.Download(Duration.ofMinutes(5)),
                new StorageProperties.Asset(2, Duration.ofSeconds(1), 40_000_000L, Duration.ofDays(7), Duration.ofHours(2)));
        service = new AssetService(assetRepository, userRepository, workspaceService, fileStorageService, s3Deleter,
                properties, Clock.fixed(NOW, ZoneOffset.UTC), transactionManager);

        user = UserFixtures.withId(User.localUser("me@harucut.com", "encoded", "나"), 1L);
        given(userRepository.getByPublicId(user.getPublicId())).willReturn(user);
        personal = Workspace.personal(1L);
        ReflectionTestUtils.setField(personal, "id", 10L);
        given(workspaceService.personalWorkspaceOf(1L)).willReturn(personal);
        given(assetRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
    }

    @Nested
    @DisplayName("createIntent")
    class CreateIntent {

        @Test
        @DisplayName("개인 공간에 PENDING 자산을 만들고 사용자 폴더 key 로 조건부 PUT 을 서명한다")
        void createsPendingAssetAndPresigns() {
            given(fileStorageService.presignPut(anyString(), eq("image/png"), eq(2048L), eq(Duration.ofMinutes(10)), eq(true)))
                    .willReturn(new PresignedPut("https://s3/put", Map.of("Content-Type", "image/png", "If-None-Match", "*"),
                            NOW.plusSeconds(600)));

            UploadIntentResponse response = service.createIntent(user.getPublicId(),
                    new UploadIntentRequest(AssetPurpose.FRAME_ASSET, ContentType.PNG, 2048L, "bg.png", null));

            ArgumentCaptor<Asset> saved = ArgumentCaptor.captor();
            then(assetRepository).should().save(saved.capture());
            Asset asset = saved.getValue();
            assertThat(asset.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
            assertThat(asset.getWorkspaceId()).isEqualTo(10L);
            assertThat(asset.getS3Key()).isEqualTo(
                    "uploads/users/" + user.getPublicId() + "/assets/" + asset.getPublicId() + ".png");
            assertThat(response.assetId()).isEqualTo(asset.getPublicId());
            assertThat(response.method()).isEqualTo("PUT");
            assertThat(response.headers()).containsEntry("If-None-Match", "*");
        }

        @Test
        @DisplayName("CAPTURE_INPUT 은 400 ASSET-005 — 참가자 경로 전용이다(PAGE_THEME_ASSET 은 P2B 부터 받는다)")
        void purposeNotAllowed() {
            assertThatThrownBy(() -> service.createIntent(user.getPublicId(),
                    new UploadIntentRequest(AssetPurpose.CAPTURE_INPUT, ContentType.PNG, 10L, "a.png", null)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(AssetErrorCode.PURPOSE_NOT_ALLOWED);
            then(assetRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("용도가 받지 않는 형식이면 415 GEN-051 — FRAME_ASSET 에 WEBP")
        void contentTypeNotAccepted() {
            assertThatThrownBy(() -> service.createIntent(user.getPublicId(),
                    new UploadIntentRequest(AssetPurpose.FRAME_ASSET, ContentType.WEBP, 10L, "a.webp", null)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }

        @Test
        @DisplayName("파일명 확장자가 형식과 다르면 415 GEN-051")
        void extensionMismatch() {
            assertThatThrownBy(() -> service.createIntent(user.getPublicId(),
                    new UploadIntentRequest(AssetPurpose.FRAME_ASSET, ContentType.PNG, 10L, "a.jpg", null)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }

        @Test
        @DisplayName("공간을 지정하면 그 공간의 편집 역할(OWNER·ADMIN·DESIGNER)을 확인하고 그 공간 자산으로 만든다")
        void createsInGivenWorkspace() {
            Workspace team = Workspace.organization("웨딩팀");
            ReflectionTestUtils.setField(team, "id", 20L);
            given(workspaceService.requireRole("WsTeam", 1L, WorkspaceRole.DESIGNERS)).willReturn(team);
            given(fileStorageService.presignPut(anyString(), anyString(), anyLong(), any(), anyBoolean()))
                    .willReturn(new PresignedPut("https://s3/put", Map.of(), NOW.plusSeconds(600)));

            service.createIntent(user.getPublicId(),
                    new UploadIntentRequest(AssetPurpose.FRAME_ASSET, ContentType.PNG, 2048L, "bg.png", "WsTeam"));

            ArgumentCaptor<Asset> saved = ArgumentCaptor.captor();
            then(assetRepository).should().save(saved.capture());
            assertThat(saved.getValue().getWorkspaceId()).isEqualTo(20L);
            assertThat(saved.getValue().getUploadedByUserId()).isEqualTo(1L);
            then(workspaceService).should(never()).personalWorkspaceOf(anyLong());
        }
    }

    @Nested
    @DisplayName("촬영 입력(CAPTURE_INPUT) — 참가자 경로")
    class CaptureInput {

        @BeforeEach
        void presign() {
            given(fileStorageService.presignPut(anyString(), anyString(), anyLong(), any(), anyBoolean()))
                    .willReturn(new PresignedPut("https://s3/put", Map.of(), NOW.plusSeconds(600)));
        }

        @Test
        @DisplayName("의도: 행사·회차 폴더의 key(JPEG 은 .jpg)로 PENDING 입력을 만들고 행사·참가자·회차·칸을 남긴다")
        void jpegIntent() {
            UploadIntentResponse response = service.createCaptureInputIntent("EvPublic", 3L, "RunPublic", 4L, 5L, 2,
                    ContentType.JPEG, 4096L);

            ArgumentCaptor<Asset> saved = ArgumentCaptor.captor();
            then(assetRepository).should().save(saved.capture());
            Asset asset = saved.getValue();
            assertThat(asset.getS3Key()).isEqualTo("uploads/events/EvPublic/runs/RunPublic/inputs/" + asset.getPublicId() + ".jpg");
            assertThat(asset.getPurpose()).isEqualTo(AssetPurpose.CAPTURE_INPUT);
            assertThat(asset.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
            assertThat(asset.getContentType()).isEqualTo("image/jpeg");
            assertThat(asset.getDeclaredSize()).isEqualTo(4096L);
            assertThat(asset.getWorkspaceId()).isNull();
            assertThat(asset.getEventId()).isEqualTo(3L);
            assertThat(asset.getCaptureRunId()).isEqualTo(4L);
            assertThat(asset.getParticipantId()).isEqualTo(5L);
            assertThat(asset.getSlotIndex()).isEqualTo(2);
            assertThat(response.assetId()).isEqualTo(asset.getPublicId());
            assertThat(response.uploadUrl()).isEqualTo("https://s3/put");
            then(fileStorageService).should().presignPut(asset.getS3Key(), "image/jpeg", 4096L, Duration.ofMinutes(10), true);
        }

        @Test
        @DisplayName("의도: PNG 는 .png")
        void pngIntent() {
            service.createCaptureInputIntent("EvPublic", 3L, "RunPublic", 4L, 5L, 0, ContentType.PNG, 4096L);

            ArgumentCaptor<Asset> saved = ArgumentCaptor.captor();
            then(assetRepository).should().save(saved.capture());
            assertThat(saved.getValue().getS3Key()).endsWith("/inputs/" + saved.getValue().getPublicId() + ".png");
            assertThat(saved.getValue().getContentType()).isEqualTo("image/png");
        }

        @Test
        @DisplayName("의도: JPEG·PNG 가 아니면 415 GEN-051 이고 아무것도 만들지 않는다")
        void otherTypesRejected() {
            assertCode(() -> service.createCaptureInputIntent("EvPublic", 3L, "RunPublic", 4L, 5L, 0, ContentType.GIF, 10L),
                    GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
            assertCode(() -> service.createCaptureInputIntent("EvPublic", 3L, "RunPublic", 4L, 5L, 0, ContentType.WEBP, 10L),
                    GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
            then(assetRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("완료 확인: 그 참가자의 촬영 입력만 — 남의 입력·촬영 입력이 아닌 자산·없는 자산은 404")
        void completeOnlyOwnCaptureInput() {
            given(assetRepository.findByPublicId("Mine")).willReturn(Optional.of(input(5L)));
            given(assetRepository.findByPublicId("Others")).willReturn(Optional.of(input(6L)));
            given(assetRepository.findByPublicId("Frame")).willReturn(Optional.of(
                    Asset.pendingUpload("Frame", 10L, AssetPurpose.FRAME_ASSET, "uploads/f.png", "image/png", 1L, 1L)));
            given(assetRepository.findByPublicId("Nope")).willReturn(Optional.empty());

            assertCode(() -> service.completeCaptureInput(5L, "Others", run -> true), GlobalErrorCode.NOT_FOUND);
            assertCode(() -> service.completeCaptureInput(5L, "Frame", run -> true), GlobalErrorCode.NOT_FOUND);
            assertCode(() -> service.completeCaptureInput(5L, "Nope", run -> true), GlobalErrorCode.NOT_FOUND);
            then(fileStorageService).should(never()).head(anyString());
        }

        @Test
        @DisplayName("완료 확인: 판정 전 입력은 회차가 살아 있을 때만 — 끝난 회차면 409 PART-003 이고 S3 를 보지 않는다")
        void pendingInputNeedsActiveRun() {
            Asset input = input(5L);
            given(assetRepository.findByPublicId("Mine")).willReturn(Optional.of(input));

            assertCode(() -> service.completeCaptureInput(5L, "Mine", run -> false), ParticipantErrorCode.CAPTURE_RUN_NOT_ACTIVE);

            assertThat(input.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
            then(fileStorageService).should(never()).head(anyString());
        }

        @Test
        @DisplayName("완료 확인: 회차가 살아 있으면 그 회차 id 로 묻고 complete 와 같은 검증으로 판정한다")
        void pendingInputJudgedWhileRunActive() throws Exception {
            byte[] png = png(8, 6);
            Asset input = Asset.captureInput("Mine", 3L, 5L, 4L, 0, "uploads/events/e/runs/r/inputs/Mine.png", "image/png", png.length);
            ReflectionTestUtils.setField(input, "id", 9L);
            given(assetRepository.findByPublicId("Mine")).willReturn(Optional.of(input));
            given(assetRepository.findById(9L)).willReturn(Optional.of(input));
            given(fileStorageService.head(input.getS3Key())).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
            given(fileStorageService.downloadBytes(input.getS3Key())).willReturn(png);
            given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));

            AssetService.CompleteResult result = service.completeCaptureInput(5L, "Mine", run -> run == 4L);

            assertThat(result.rejection()).isNull();
            assertThat(result.asset().status()).isEqualTo(AssetStatus.VERIFIED);
            assertThat(result.asset().width()).isEqualTo(8);
            assertThat(result.asset().height()).isEqualTo(6);
        }

        @Test
        @DisplayName("완료 확인: 이미 판정이 끝난 입력은 회차가 끝났어도 그 결과를 그대로 돌려준다 — 멱등")
        void judgedInputIgnoresRunState() {
            Asset input = input(5L);
            input.reject("ASSET-002");
            given(assetRepository.findByPublicId("Mine")).willReturn(Optional.of(input));

            AssetService.CompleteResult result = service.completeCaptureInput(5L, "Mine", run -> false);

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.SIZE_MISMATCH);
            assertThat(result.asset().status()).isEqualTo(AssetStatus.REJECTED);
        }

        @Test
        @DisplayName("묶이지 않은 입력 치우기: 행을 지우고, 파일은 발급한 PUT 수명(10분)+5분 뒤에 지우도록 맡긴다")
        void discardsUnboundInputs() {
            List<Asset> inputs = List.of(input(5L), Asset.captureInput("Second", 3L, 5L, 4L, 1,
                    "uploads/events/e/runs/r/inputs/Second.jpg", "image/jpeg", 1L));
            given(assetRepository.lockUnboundCaptureInputs(4L)).willReturn(inputs);

            service.discardUnboundInputs(4L);

            then(s3Deleter).should().deleteAfterCommit(
                    List.of("uploads/events/e/runs/r/inputs/Mine.jpg", "uploads/events/e/runs/r/inputs/Second.jpg"),
                    Duration.ofMinutes(15));
            then(assetRepository).should().deleteAllInBatch(inputs);
        }

        @Test
        @DisplayName("묶이지 않은 입력이 없으면 아무것도 지우지 않는다")
        void nothingToDiscard() {
            given(assetRepository.lockUnboundCaptureInputs(4L)).willReturn(List.of());

            service.discardUnboundInputs(4L);

            then(s3Deleter).shouldHaveNoInteractions();
            then(assetRepository).should(never()).deleteAllInBatch(any());
        }

        @Test
        @DisplayName("묶이지 않은 입력 수는 저장소가 센 값 그대로다")
        void countsUnboundInputs() {
            given(assetRepository.countByCaptureRunIdAndBoundComposeJobIdIsNull(4L)).willReturn(3L);

            assertThat(service.countUnboundInputs(4L)).isEqualTo(3L);
        }

        private Asset input(Long participantId) {
            return Asset.captureInput("Mine", 3L, participantId, 4L, 0, "uploads/events/e/runs/r/inputs/Mine.jpg", "image/jpeg", 1L);
        }
    }

    @Nested
    @DisplayName("complete — 동시 판정·크기 상한·검증 자리")
    class CompleteEdges {

        private Asset pending;

        @BeforeEach
        void pendingAsset() {
            pending = Asset.pendingUpload("As8kLm2Pq9Xz", 10L, AssetPurpose.FRAME_ASSET,
                    "uploads/users/x/assets/As8kLm2Pq9Xz.png", "image/png", 0L, 1L);
            ReflectionTestUtils.setField(pending, "id", 5L);
            given(assetRepository.findByPublicId("As8kLm2Pq9Xz")).willReturn(Optional.of(pending));
            given(assetRepository.findById(5L)).willReturn(Optional.of(pending));
            given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));
        }

        @Test
        @DisplayName("판정을 적으려는 사이 다른 complete 가 먼저 끝냈으면 그 결과를 돌려주고 덮어쓰지 않는다")
        void concurrentCompleteWins() throws Exception {
            byte[] png = stored(png(64, 32));
            Asset judgedElsewhere = Asset.pendingUpload("As8kLm2Pq9Xz", 10L, AssetPurpose.FRAME_ASSET,
                    pending.getS3Key(), "image/png", png.length, 1L);
            judgedElsewhere.reject("ASSET-004");
            given(assetRepository.findById(5L)).willReturn(Optional.of(judgedElsewhere));

            AssetService.CompleteResult result = service.complete(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.TOO_MANY_PIXELS);
            assertThat(result.asset().status()).isEqualTo(AssetStatus.REJECTED);
            assertThat(judgedElsewhere.getRejectReason()).isEqualTo("ASSET-004");
        }

        @Test
        @DisplayName("10MB 는 크기 검사를 지나 내용 검증까지 가고, 1바이트라도 넘으면 선언과 같아도 ASSET-002 — 바이트는 내려받지 않는다")
        void sizeLimitBoundary() {
            ReflectionTestUtils.setField(pending, "declaredSize", PresignedUploadRequest.MAX_FILE_SIZE);
            given(fileStorageService.head(pending.getS3Key()))
                    .willReturn(Optional.of(new StoredObject(PresignedUploadRequest.MAX_FILE_SIZE, "image/png")));
            given(fileStorageService.downloadBytes(pending.getS3Key())).willReturn("not an image".getBytes());

            assertThat(service.complete(user.getPublicId(), "As8kLm2Pq9Xz").rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);

            Asset over = Asset.pendingUpload("Over", 10L, AssetPurpose.FRAME_ASSET, "uploads/users/x/assets/Over.png",
                    "image/png", PresignedUploadRequest.MAX_FILE_SIZE + 1, 1L);
            ReflectionTestUtils.setField(over, "id", 6L);
            given(assetRepository.findByPublicId("Over")).willReturn(Optional.of(over));
            given(assetRepository.findById(6L)).willReturn(Optional.of(over));
            given(fileStorageService.head(over.getS3Key()))
                    .willReturn(Optional.of(new StoredObject(PresignedUploadRequest.MAX_FILE_SIZE + 1, "image/png")));

            assertThat(service.complete(user.getPublicId(), "Over").rejection()).isEqualTo(AssetErrorCode.SIZE_MISMATCH);
            then(fileStorageService).should(never()).downloadBytes(over.getS3Key());
        }

        @Test
        @DisplayName("검증 자리가 다 찼으면 503 ASSET-006 이고 판정하지 않는다 — 자리가 나면 같은 complete 가 통과하고 자리를 돌려놓는다")
        void verifyBusyThenRetry() throws Exception {
            stored(png(64, 32));
            Semaphore slots = (Semaphore) ReflectionTestUtils.getField(service, "verifySlots");
            slots.acquire(2);

            assertCode(() -> service.complete(user.getPublicId(), "As8kLm2Pq9Xz"), AssetErrorCode.VERIFY_BUSY);
            assertThat(pending.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
            then(fileStorageService).should(never()).downloadBytes(anyString());

            slots.release(2);
            assertThat(service.complete(user.getPublicId(), "As8kLm2Pq9Xz").asset().status()).isEqualTo(AssetStatus.VERIFIED);
            assertThat(slots.availablePermits()).isEqualTo(2);
        }

        @Test
        @DisplayName("깨진 이미지로 거부돼도 검증 자리는 돌려놓는다")
        void slotReleasedAfterRejection() {
            stored("not an image".getBytes());
            Semaphore slots = (Semaphore) ReflectionTestUtils.getField(service, "verifySlots");

            assertThat(service.complete(user.getPublicId(), "As8kLm2Pq9Xz").rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);

            assertThat(slots.availablePermits()).isEqualTo(2);
        }

        @Test
        @DisplayName("자리를 기다리다 스레드가 중단되면 503 ASSET-006 이고 중단 표시를 남긴다")
        void interruptedWhileWaiting() throws Exception {
            stored(png(64, 32));
            Thread.currentThread().interrupt();
            try {
                assertCode(() -> service.complete(user.getPublicId(), "As8kLm2Pq9Xz"), AssetErrorCode.VERIFY_BUSY);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
            assertThat(pending.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
        }

        @Test
        @DisplayName("업로더가 아니어도 그 공간의 멤버면 본다")
        void workspaceMemberCanSee() {
            User member = UserFixtures.withId(User.localUser("member@harucut.com", "encoded", "멤버"), 2L);
            given(userRepository.getByPublicId(member.getPublicId())).willReturn(member);
            given(workspaceService.isMember(10L, 2L)).willReturn(true);

            assertThat(service.get(member.getPublicId(), "As8kLm2Pq9Xz").assetId()).isEqualTo("As8kLm2Pq9Xz");
        }

        @Test
        @DisplayName("get: VERIFIED 면 짧은 GET URL 과 지금+짧은 수명의 만료 시각이 실린다")
        void getVerifiedHasShortUrl() {
            pending.verify(2048L, 64, 32, LocalDateTime.of(2026, 10, 26, 10, 0));
            given(fileStorageService.shortGetUrl(pending.getS3Key())).willReturn("https://s3/get");

            AssetResponse response = service.get(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(response.url()).isEqualTo("https://s3/get");
            assertThat(response.urlExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        }

        // S3 에 이 바이트가 선언 크기 그대로 올라가 있다
        private byte[] stored(byte[] bytes) {
            ReflectionTestUtils.setField(pending, "declaredSize", (long) bytes.length);
            given(fileStorageService.head(pending.getS3Key())).willReturn(Optional.of(new StoredObject(bytes.length, "image/png")));
            given(fileStorageService.downloadBytes(pending.getS3Key())).willReturn(bytes);
            return bytes;
        }
    }

    @Nested
    @DisplayName("complete")
    class Complete {

        private Asset pending;

        @BeforeEach
        void pendingAsset() {
            pending = Asset.pendingUpload("As8kLm2Pq9Xz", 10L, AssetPurpose.FRAME_ASSET,
                    "uploads/users/x/assets/As8kLm2Pq9Xz.png", "image/png", 0L, 1L);
            ReflectionTestUtils.setField(pending, "id", 5L);
            given(assetRepository.findByPublicId("As8kLm2Pq9Xz")).willReturn(Optional.of(pending));
            given(assetRepository.findById(5L)).willReturn(Optional.of(pending));
        }

        @Test
        @DisplayName("정상 PNG 면 VERIFIED 로 바뀌고 크기·URL 이 실린다")
        void verifiesValidImage() throws Exception {
            byte[] png = png(64, 32);
            ReflectionTestUtils.setField(pending, "declaredSize", (long) png.length);
            given(fileStorageService.head(pending.getS3Key()))
                    .willReturn(Optional.of(new StoredObject(png.length, "image/png")));
            given(fileStorageService.downloadBytes(pending.getS3Key())).willReturn(png);
            given(fileStorageService.shortGetUrl(pending.getS3Key())).willReturn("https://s3/get");
            given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));

            AssetService.CompleteResult result = service.complete(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(result.rejection()).isNull();
            AssetResponse asset = result.asset();
            assertThat(asset.status()).isEqualTo(AssetStatus.VERIFIED);
            assertThat(asset.width()).isEqualTo(64);
            assertThat(asset.height()).isEqualTo(32);
            assertThat(asset.url()).isEqualTo("https://s3/get");
            assertThat(asset.urlExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        }

        @Test
        @DisplayName("객체가 없으면 409 ASSET-001 이고 상태는 그대로다")
        void objectMissing() {
            given(fileStorageService.head(pending.getS3Key())).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.complete(user.getPublicId(), "As8kLm2Pq9Xz"))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(AssetErrorCode.OBJECT_NOT_UPLOADED);
            assertThat(pending.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);
        }

        @Test
        @DisplayName("크기가 선언과 다르면 REJECTED + ASSET-002, 바이트는 내려받지 않는다")
        void sizeMismatch() {
            ReflectionTestUtils.setField(pending, "declaredSize", 100L);
            given(fileStorageService.head(pending.getS3Key()))
                    .willReturn(Optional.of(new StoredObject(101L, "image/png")));

            AssetService.CompleteResult result = service.complete(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.SIZE_MISMATCH);
            assertThat(pending.getStatus()).isEqualTo(AssetStatus.REJECTED);
            assertThat(pending.getRejectReason()).isEqualTo("ASSET-002");
            then(fileStorageService).should(never()).downloadBytes(anyString());
        }

        @Test
        @DisplayName("깨진 이미지면 REJECTED + ASSET-003, URL 은 없다")
        void invalidImage() {
            byte[] junk = "not an image".getBytes();
            ReflectionTestUtils.setField(pending, "declaredSize", (long) junk.length);
            given(fileStorageService.head(pending.getS3Key()))
                    .willReturn(Optional.of(new StoredObject(junk.length, "image/png")));
            given(fileStorageService.downloadBytes(pending.getS3Key())).willReturn(junk);

            AssetService.CompleteResult result = service.complete(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);
            assertThat(result.asset().url()).isNull();
        }

        @Test
        @DisplayName("이미 판정이 끝났으면 S3 를 다시 보지 않고 그대로 돌려준다 — 멱등")
        void alreadyJudged() {
            pending.reject("ASSET-003");

            AssetService.CompleteResult result = service.complete(user.getPublicId(), "As8kLm2Pq9Xz");

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);
            then(fileStorageService).should(never()).head(anyString());
        }

        @Test
        @DisplayName("업로더도 공간 멤버도 아니면 404")
        void notAccessible() {
            User other = UserFixtures.withId(User.localUser("other@harucut.com", "encoded", "남"), 2L);
            given(userRepository.getByPublicId(other.getPublicId())).willReturn(other);
            given(workspaceService.isMember(10L, 2L)).willReturn(false);

            assertThatThrownBy(() -> service.complete(other.getPublicId(), "As8kLm2Pq9Xz"))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
            then(fileStorageService).should(never()).head(anyString());
        }
    }

    @Nested
    @DisplayName("adopt — 예전 key 를 자산으로 편입(발행용)")
    class Adopt {

        private static final String KEY = "uploads/users/x/components/legacy.png";

        @Test
        @DisplayName("이미 VERIFIED 자산이면 S3 를 다시 보지 않고 그대로 쓴다")
        void existingVerified() {
            Asset verified = Asset.pendingUpload("As1", 10L, AssetPurpose.FRAME_ASSET, KEY, "image/png", 1L, 1L);
            verified.verify(1L, 1, 1, LocalDateTime.of(2026, 10, 26, 10, 0));
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.of(verified));

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isNull();
            assertThat(result.asset()).isSameAs(verified);
            then(fileStorageService).should(never()).head(anyString());
        }

        @Test
        @DisplayName("처음이면 자산 행을 만들고 같은 검증으로 VERIFIED")
        void newAdoptionVerified() throws Exception {
            byte[] png = png(20, 10);
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.empty());
            given(fileStorageService.head(KEY)).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
            given(fileStorageService.downloadBytes(KEY)).willReturn(png);

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isNull();
            assertThat(result.asset().getS3Key()).isEqualTo(KEY);
            assertThat(result.asset().getStatus()).isEqualTo(AssetStatus.VERIFIED);
            assertThat(result.asset().getWorkspaceId()).isEqualTo(10L);
        }

        @Test
        @DisplayName("객체가 없으면 ASSET-001 거부 — 자산 행은 만들지 않는다")
        void missingObject() {
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.empty());
            given(fileStorageService.head(KEY)).willReturn(Optional.empty());

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.OBJECT_NOT_UPLOADED);
            then(assetRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("Content-Type 이 없으면 확장자로 형식을 정해 검증한다")
        void mimeFromExtension() throws Exception {
            byte[] png = png(4, 4);
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.empty());
            given(fileStorageService.head(KEY)).willReturn(Optional.of(new StoredObject(png.length, null)));
            given(fileStorageService.downloadBytes(KEY)).willReturn(png);

            assertThat(service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L).asset().getContentType())
                    .isEqualTo("image/png");
        }

        @Test
        @DisplayName("이미 REJECTED 자산이면 S3 를 다시 보지 않고 그때의 사유로 거부한다")
        void existingRejected() {
            Asset rejected = Asset.pendingUpload("As1", 10L, AssetPurpose.FRAME_ASSET, KEY, "image/png", 1L, 1L);
            rejected.reject("ASSET-004");
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.of(rejected));

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.TOO_MANY_PIXELS);
            assertThat(result.asset()).isSameAs(rejected);
            then(fileStorageService).should(never()).head(anyString());
        }

        @Test
        @DisplayName("아직 판정 전인 자산 행이 있으면 새로 만들지 않고 그 행을 검증한다 — 객체가 없으면 그 행과 함께 ASSET-001")
        void existingPendingIsJudgedInPlace() throws Exception {
            byte[] png = png(20, 10);
            Asset pending = Asset.pendingUpload("As1", 10L, AssetPurpose.FRAME_ASSET, KEY, "image/png", png.length, 1L);
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.of(pending));
            given(fileStorageService.head(KEY)).willReturn(Optional.empty());

            AssetService.AdoptResult missing = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(missing.rejection()).isEqualTo(AssetErrorCode.OBJECT_NOT_UPLOADED);
            assertThat(missing.asset()).isSameAs(pending);
            assertThat(pending.getStatus()).isEqualTo(AssetStatus.PENDING_UPLOAD);

            given(fileStorageService.head(KEY)).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
            given(fileStorageService.downloadBytes(KEY)).willReturn(png);

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isNull();
            assertThat(result.asset()).isSameAs(pending);
            assertThat(pending.isVerified()).isTrue();
            assertThat(pending.getWidth()).isEqualTo(20);
            assertThat(pending.getHeight()).isEqualTo(10);
            assertThat(pending.getActualSize()).isEqualTo(png.length);
            then(assetRepository).should().save(pending);   // 트랜잭션 밖에서 불려 스스로 저장한다
        }

        @Test
        @DisplayName("새 편입 자산은 편입 용도·올린 사람·실제 크기를 남기고, 거부되면 사유를 돌려주고 행은 저장하지 않는다")
        void newAdoptionRecordsVerdict() {
            byte[] junk = "not an image".getBytes();
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.empty());
            given(fileStorageService.head(KEY)).willReturn(Optional.of(new StoredObject(junk.length, "image/png")));
            given(fileStorageService.downloadBytes(KEY)).willReturn(junk);

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.TEXT_RENDER, 10L, 7L);

            assertThat(result.rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);
            assertThat(result.asset().getStatus()).isEqualTo(AssetStatus.REJECTED);
            assertThat(result.asset().getRejectReason()).isEqualTo("ASSET-003");
            assertThat(result.asset().getPurpose()).isEqualTo(AssetPurpose.TEXT_RENDER);
            assertThat(result.asset().getUploadedByUserId()).isEqualTo(7L);
            assertThat(result.asset().getDeclaredSize()).isEqualTo(junk.length);
            then(assetRepository).should(never()).save(any());
        }

        @Test
        @DisplayName("같은 key 를 다른 발행이 동시에 편입했으면(s3_key 유니크) 먼저 저장된 자산을 쓴다")
        void concurrentAdoptionUsesWinner() throws Exception {
            byte[] png = png(20, 10);
            Asset winner = Asset.pendingUpload("As1", 10L, AssetPurpose.FRAME_ASSET, KEY, "image/png", png.length, 1L);
            winner.verify(png.length, 20, 10, LocalDateTime.of(2026, 10, 26, 10, 0));
            given(assetRepository.findByS3Key(KEY)).willReturn(Optional.empty(), Optional.of(winner));
            given(fileStorageService.head(KEY)).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
            given(fileStorageService.downloadBytes(KEY)).willReturn(png);
            given(assetRepository.save(any())).willThrow(new DataIntegrityViolationException("s3_key"));

            AssetService.AdoptResult result = service.adopt(KEY, AssetPurpose.FRAME_ASSET, 10L, 1L);

            assertThat(result.rejection()).isNull();
            assertThat(result.asset()).isSameAs(winner);
        }

        @Test
        @DisplayName("형식 정하기: S3 의 Content-Type 이 image/* 면 그것, 아니면(없음·octet-stream) 확장자(대소문자 무시), 그것도 모르면 octet-stream 으로 두고 거부")
        void mimeResolution() throws Exception {
            byte[] png = png(4, 4);
            given(assetRepository.findByS3Key(anyString())).willReturn(Optional.empty());
            given(fileStorageService.downloadBytes(anyString())).willReturn(png);

            // image/* 는 확장자보다 먼저다 — 실제 바이트(PNG)와 달라 거부된다
            given(fileStorageService.head("uploads/a.png")).willReturn(Optional.of(new StoredObject(png.length, "image/jpeg")));
            AssetService.AdoptResult declaredJpeg = service.adopt("uploads/a.png", AssetPurpose.FRAME_ASSET, 10L, 1L);
            assertThat(declaredJpeg.asset().getContentType()).isEqualTo("image/jpeg");
            assertThat(declaredJpeg.rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);

            given(fileStorageService.head("uploads/b.PNG")).willReturn(Optional.of(new StoredObject(png.length, "application/octet-stream")));
            AssetService.AdoptResult byExtension = service.adopt("uploads/b.PNG", AssetPurpose.FRAME_ASSET, 10L, 1L);
            assertThat(byExtension.asset().getContentType()).isEqualTo("image/png");
            assertThat(byExtension.rejection()).isNull();

            given(fileStorageService.head("uploads/c.bin")).willReturn(Optional.of(new StoredObject(png.length, null)));
            AssetService.AdoptResult unknown = service.adopt("uploads/c.bin", AssetPurpose.FRAME_ASSET, 10L, 1L);
            assertThat(unknown.asset().getContentType()).isEqualTo("application/octet-stream");
            assertThat(unknown.rejection()).isEqualTo(AssetErrorCode.INVALID_IMAGE);
        }
    }

    @Test
    @DisplayName("get: PENDING 이면 URL 없이 상태만")
    void getPendingHasNoUrl() {
        Asset pending = Asset.pendingUpload("As1", 10L, AssetPurpose.FRAME_ASSET, "k", "image/png", 1L, 1L);
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(pending));

        AssetResponse response = service.get(user.getPublicId(), "As1");

        assertThat(response.status()).isEqualTo(AssetStatus.PENDING_UPLOAD);
        assertThat(response.url()).isNull();
        then(fileStorageService).should(never()).shortGetUrl(anyString());
    }

    private static byte[] png(int width, int height) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", out);
        return out.toByteArray();
    }
}
