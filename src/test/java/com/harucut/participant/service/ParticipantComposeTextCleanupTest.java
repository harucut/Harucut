package com.harucut.participant.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.config.RateLimiter;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.event.entity.Event;
import com.harucut.frame.entity.FrameVersion;
import com.harucut.frame.repository.FrameVersionRepository;
import com.harucut.frame.version.FrameSpecComposer;
import com.harucut.frame.cell.FreeCellsGate;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.service.ComposeService;
import com.harucut.participant.dto.ParticipantDtos;
import com.harucut.participant.entity.CaptureRun;
import com.harucut.participant.enums.ParticipantChannel;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.result.dto.ResultTokenResponse;
import com.harucut.result.service.ResultService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.support.ComposeFixtures;
import com.harucut.text.TextRenderer;
import com.harucut.text.TextStyle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/*
 * 자유 문구 합성 접수가 올린 PNG 의 뒷정리 — 접수 트랜잭션이 커밋되면 작업이 PNG 를 가져가고(지우지 않는다), 롤백되면 바로 지운다.
 * 통합 시험은 시험 트랜잭션을 롤백하므로 커밋 쪽을 볼 수 없어, 트랜잭션 동기화를 직접 돌려 고정한다.
 */
@DisplayName("ParticipantComposeService — 자유 문구 PNG 의 커밋·롤백 뒷정리")
class ParticipantComposeTextCleanupTest {

    private final ParticipantService participantService = mock(ParticipantService.class);
    private final ComposeJobRepository composeJobRepository = mock(ComposeJobRepository.class);
    private final AssetRepository assetRepository = mock(AssetRepository.class);
    private final FrameVersionRepository frameVersionRepository = mock(FrameVersionRepository.class);
    private final ComposeService composeService = mock(ComposeService.class);
    private final ResultService resultService = mock(ResultService.class);
    private final EntitlementService entitlementService = mock(EntitlementService.class);
    private final ParticipantFreeTextService freeTextService = mock(ParticipantFreeTextService.class);
    private final OutputLogoPlacer outputLogoPlacer = mock(OutputLogoPlacer.class);
    private final FileStorageService fileStorageService = mock(FileStorageService.class);
    private final ParticipantComposeService service = new ParticipantComposeService(participantService, composeJobRepository, assetRepository,
            frameVersionRepository, mock(FrameSpecComposer.class), mock(FreeCellsGate.class), composeService, resultService, entitlementService,
            freeTextService, outputLogoPlacer, fileStorageService, mock(RateLimiter.class), Clock.systemUTC());

    private final ParticipantPrincipal principal = new ParticipantPrincipal(1L, 2L, "Participant1", 3L, ParticipantChannel.BYOD, null);
    private final List<String> assetIds = List.of("a0", "a1", "a2", "a3");
    private final ParticipantDtos.ComposeRequest request = new ParticipantDtos.ComposeRequest("Run1", 41L, assetIds, "key-1",
            new ParticipantDtos.FreeText("안녕", "pretendard-bold-dark"));
    private CaptureRun run;

    @BeforeEach
    void setUp() {
        TransactionSynchronizationManager.initSynchronization();
        Event event = mock(Event.class);
        given(event.getId()).willReturn(3L);
        given(event.getPublicId()).willReturn("Event1");
        given(event.getResultRetentionDays()).willReturn(30);
        given(participantService.requireOwnEvent(principal, "Event1")).willReturn(event);
        given(composeJobRepository.findByIdempotencyScopeAndIdempotencyKey(anyString(), anyString())).willReturn(Optional.empty());
        run = CaptureRun.start(2L, 3L, 5L, null, LocalDateTime.now().plusMinutes(30));
        ReflectionTestUtils.setField(run, "id", 9L);
        given(participantService.activeRun(principal, "Run1")).willReturn(run);
        given(participantService.offers(5L, 41L)).willReturn(true);
        FrameVersion version = mock(FrameVersion.class);
        given(version.getId()).willReturn(41L);
        given(version.getFrameId()).willReturn(4L);
        given(frameVersionRepository.findById(41L)).willReturn(Optional.of(version));
        List<Asset> inputs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            inputs.add(input("a" + i, 100L + i));
        }
        given(assetRepository.findAllByPublicIdIn(assetIds)).willReturn(inputs);
        given(fileStorageService.head(anyString())).willAnswer(invocation -> Optional.of(new com.harucut.storage.dto.StoredObject(3L, "image/png")));
        given(freeTextService.prepare(eq(5L), eq(version), any())).willReturn(new ParticipantFreeTextService.Prepared(
                new TextRenderer.Normalized("안녕", List.of("안녕")), TextStyle.PRETENDARD_BOLD_DARK,
                new TextRenderer.Rendered(new byte[]{1, 2, 3}, 80, 20, 14), 10, 20, ComposeFixtures.spec()));
        given(assetRepository.save(any())).willAnswer(invocation -> {
            Asset rendered = invocation.getArgument(0);
            ReflectionTestUtils.setField(rendered, "id", 500L);
            return rendered;
        });
        given(outputLogoPlacer.apply(eq(5L), any())).willAnswer(invocation -> invocation.getArgument(1));
        ComposeJob job = mock(ComposeJob.class);
        given(job.getId()).willReturn(77L);
        given(composeService.accept(any())).willReturn(job);
        given(assetRepository.bindToJob(any(), eq(77L))).willReturn(5);
        given(resultService.issue(eq(job), any())).willReturn(new ResultTokenResponse("token", OffsetDateTime.now().plusDays(30)));
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    @DisplayName("접수: 구운 PNG 를 작업 폴더의 비공개 자리에 올리고, 문구 자산을 입력 4장과 함께 그 작업에 묶는다")
    void uploadsAndBindsTextRender() {
        ParticipantDtos.ComposeAccepted accepted = service.submit(principal, "Event1", request);

        assertThat(accepted.jobId()).isEqualTo(77L);
        assertThat(accepted.resultToken()).isEqualTo("token");
        String key = uploadedKey();
        assertThat(key).startsWith("uploads/events/Event1/runs/" + run.getPublicId() + "/" + ComposeJob.PRIVATE_TEXT_DIR).endsWith(".png");
        then(assetRepository).should().bindToJob(List.of(100L, 101L, 102L, 103L, 500L), 77L);
        ArgumentCaptor<Asset> saved = ArgumentCaptor.forClass(Asset.class);
        then(assetRepository).should().save(saved.capture());
        assertThat(saved.getValue().getS3Key()).isEqualTo(key);
        assertThat(saved.getValue().getPurpose()).isEqualTo(AssetPurpose.TEXT_RENDER);
        assertThat(saved.getValue().getTextSnapshot()).isEqualTo("안녕");
        assertThat(saved.getValue().getTextStyleId()).isEqualTo("pretendard-bold-dark");
        // 맨 위 레이어로 얹은 스펙이 작업에 들어간다
        ArgumentCaptor<ComposeJob> prepared = ArgumentCaptor.forClass(ComposeJob.class);
        then(composeService).should().accept(prepared.capture());
        assertThat(prepared.getValue().getSpec().toString()).contains(key);
        then(entitlementService).should().reserve(eq(77L), any());
    }

    @Test
    @DisplayName("커밋되면 PNG 를 지우지 않는다 — 작업이 가져가 확정 때 원본과 함께 지운다")
    void keepsPngOnCommit() {
        service.submit(principal, "Event1", request);

        complete(TransactionSynchronization.STATUS_COMMITTED);

        then(fileStorageService).should(never()).delete(anyString());
    }

    @Test
    @DisplayName("롤백되면(입력 경합·한도 초과 등) 올린 PNG 를 바로 지운다 — 결과를 알 수 없는 끝(UNKNOWN)도 지운다")
    void deletesPngOnRollback() {
        given(assetRepository.bindToJob(any(), eq(77L))).willReturn(4);   // 다른 접수가 입력 하나를 먼저 묶었다
        assertCode(() -> service.submit(principal, "Event1", request), ParticipantErrorCode.INPUT_NOT_USABLE);
        String key = uploadedKey();
        then(entitlementService).shouldHaveNoInteractions();

        complete(TransactionSynchronization.STATUS_ROLLED_BACK);
        then(fileStorageService).should().delete(key);

        complete(TransactionSynchronization.STATUS_UNKNOWN);
        then(fileStorageService).should(org.mockito.Mockito.times(2)).delete(key);
    }

    @Test
    @DisplayName("롤백 뒤 PNG 삭제가 실패해도 예외를 밖으로 내지 않는다 — 원래의 실패 응답을 가리지 않는다")
    void swallowsDeleteFailure() {
        service.submit(principal, "Event1", request);
        willThrow(new IllegalStateException("s3 down")).given(fileStorageService).delete(anyString());

        assertThatCode(() -> complete(TransactionSynchronization.STATUS_ROLLED_BACK)).doesNotThrowAnyException();
        String key = uploadedKey();
        then(fileStorageService).should().delete(key);
    }

    // ── helpers ──────────────────────────────

    private void complete(int status) {
        TransactionSynchronizationManager.getSynchronizations().forEach(synchronization -> synchronization.afterCompletion(status));
    }

    private String uploadedKey() {
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        then(fileStorageService).should().uploadBytes(key.capture(), eq(new byte[]{1, 2, 3}), eq("image/png"));
        return key.getValue();
    }

    private Asset input(String publicId, Long id) {
        Asset asset = mock(Asset.class);
        given(asset.getId()).willReturn(id);
        given(asset.getPublicId()).willReturn(publicId);
        given(asset.getPurpose()).willReturn(AssetPurpose.CAPTURE_INPUT);
        given(asset.isVerified()).willReturn(true);
        given(asset.getParticipantId()).willReturn(2L);
        given(asset.getCaptureRunId()).willReturn(9L);
        given(asset.getBoundComposeJobId()).willReturn(null);   // 목의 기본값은 0 이다 — 아직 어느 작업에도 묶이지 않았다
        given(asset.getS3Key()).willReturn("uploads/events/Event1/runs/r/" + publicId + ".png");
        return asset;
    }
}
