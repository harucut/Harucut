package com.harucut.participant.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.RateLimiter;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.event.entity.Event;
import com.harucut.frame.cell.FreeCellsGate;
import com.harucut.frame.entity.FrameVersion;
import com.harucut.frame.repository.FrameVersionRepository;
import com.harucut.frame.version.FrameSpecComposer;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.exception.MediaErrorCode;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.service.ComposeService;
import com.harucut.participant.dto.ParticipantDtos;
import com.harucut.participant.entity.CaptureRun;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.participant.repository.CaptureRunRepository;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.result.dto.ResultTokenResponse;
import com.harucut.result.service.ResultService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 행사 합성 접수 (ADR-0007 §5-8). 기존 합성 파이프라인(ComposeService.accept → Lambda)에 그대로 싣는다.
 *
 * <p>순서: 같은 scope·키의 기존 작업이 있으면 지문을 대조해 돌려준다(새 검사·새 귀속 없이 — 이미 성공해 원본이
 * 정리된 정상 재요청도 성공해야 한다). 새 작업일 때만 세션·회차·행사·프레임·입력을 검사하고, 회차에 합성이 이미 있으면
 * 거절한다. 입력 귀속·작업·결과 토큰을 한 트랜잭션에 저장한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParticipantComposeService {

    private final ParticipantService participantService;
    private final ComposeJobRepository composeJobRepository;
    private final AssetRepository assetRepository;
    private final FrameVersionRepository frameVersionRepository;
    private final FrameSpecComposer frameSpecComposer;
    private final FreeCellsGate freeCellsGate;
    private final ComposeService composeService;
    private final ResultService resultService;
    private final EntitlementService entitlementService;
    private final ParticipantFreeTextService freeTextService;
    private final OutputLogoPlacer outputLogoPlacer;
    private final FileStorageService fileStorageService;
    private final RateLimiter rateLimiter;
    private final Clock clock;
    private final CaptureRunRepository captureRunRepository;
    private final TransactionTemplate transactions;

    // 검사를 마친 요청 — replayed 가 있으면 새 작업이 아니다. text 는 자유 문구를 보냈을 때만
    private record Checked(ParticipantDtos.ComposeAccepted replayed, String storageRoot, List<String> inputKeys,
                           ParticipantFreeTextService.Prepared text) {

        static Checked replayed(ParticipantDtos.ComposeAccepted accepted) {
            return new Checked(accepted, null, List.of(), null);
        }
    }

    // 올려 둔 문구 PNG. 저장이 이 PNG 를 작업에 담았는지(used)로 지울지 정한다
    @RequiredArgsConstructor
    private static final class TextUpload {
        private final String assetId;
        private final String key;
        private boolean used;

        String key() {
            return key;
        }
    }

    /** 자유 문구 미리보기 — 참가자당 분당 상한(GEN-061). 렌더가 CPU 를 쓰므로 공개 요청 상한과 따로 둔다 */
    static final int PREVIEWS_PER_MINUTE = 30;

    /**
     * 접수를 세 토막으로 나눈다 — ① 검사(잠금 없음) ② S3(입력 HEAD 4번·문구 PNG 올리기, 트랜잭션 밖) ③ 저장.
     * S3 를 기다리는 동안 행사 행 잠금과 DB 커넥션을 쥐지 않게. 그사이 바뀌었을 수 있는 것은 ③이 잠근 뒤 다시 본다.
     */
    public ParticipantDtos.ComposeAccepted submit(ParticipantPrincipal principal, String eventPublicId,
                                                  ParticipantDtos.ComposeRequest request) {
        Checked checked = transactions.execute(status -> check(principal, eventPublicId, request));
        if (checked.replayed() != null) {
            return checked.replayed();
        }
        checked.inputKeys().forEach(this::requireStored);
        if (checked.text() == null) {
            return transactions.execute(status -> store(principal, eventPublicId, request, checked, null));
        }

        // 자유 문구 — 서버가 구운 PNG 를 이 작업 폴더에 올리고 맨 위 레이어로 얹는다(R5 D06). 문구 스냅샷은 자산 행에 남는다.
        // 저장이 커밋되면 작업이 PNG 를 가져가고, 확정될 때 원본과 함께 지운다(ComposeJob.inputKeys). 저장하지 못했으면 여기서 지운다.
        // 업로드와 커밋 사이 프로세스가 죽으면 작업 폴더에 PNG 하나가 남는다(작업·자산 행이 없어 보이지 않는다) — 그 드문 고아는 감수한다
        String assetId = Asset.newPublicId();
        TextUpload upload = new TextUpload(assetId, checked.storageRoot() + ComposeJob.PRIVATE_TEXT_DIR + assetId + ".png");
        fileStorageService.uploadBytes(upload.key(), checked.text().rendered().png(), "image/png");
        boolean stored = false;
        try {
            ParticipantDtos.ComposeAccepted accepted = transactions.execute(status -> store(principal, eventPublicId, request, checked, upload));
            stored = upload.used;
            return accepted;
        } finally {
            if (!stored) {
                discard(upload.key());
            }
        }
    }

    // ① 새 작업을 받을 수 있는가. 같은 키의 기존 작업이 있으면 여기서 끝난다
    private Checked check(ParticipantPrincipal principal, String eventPublicId, ParticipantDtos.ComposeRequest request) {
        Event event = participantService.requireOwnEvent(principal, eventPublicId);
        Optional<ComposeJob> existing = sameKey(principal, request);
        if (existing.isPresent()) {
            return Checked.replayed(replay(existing.get(), event, request));
        }
        participantService.requireActive(principal);
        CaptureRun run = participantService.activeRun(principal, request.captureRunId());
        participantService.requireCaptureOpen(event);
        FrameVersion version = offeredVersion(run, request.frameVersionId());
        freeCellsGate.requireRenderable(version);   // 자유 사진 칸 — 렌더 스위치 전에는 409 FRAME-008
        List<Asset> inputs = inputs(principal, run, request.sourceAssetIds());
        requireNoJob(run);
        ParticipantFreeTextService.Prepared text = request.freeText() == null ? null
                : freeTextService.prepare(run.getExperienceVersionId(), version, request.freeText());
        String storageRoot = S3Keys.UPLOAD_ROOT + "events/" + event.getPublicId() + "/runs/" + run.getPublicId() + "/";
        return new Checked(null, storageRoot, inputs.stream().map(Asset::getS3Key).toList(), text);
    }

    // ③ 저장. 회차 행을 맨 먼저 잠근다 — 앞의 문장이 스냅샷을 만들면(REPEATABLE READ) 줄을 선 뒤에도 방금 커밋된 작업이 보이지 않는다
    private ParticipantDtos.ComposeAccepted store(ParticipantPrincipal principal, String eventPublicId,
                                                  ParticipantDtos.ComposeRequest request, Checked checked, TextUpload upload) {
        captureRunRepository.lockByPublicId(request.captureRunId());
        Event event = participantService.requireOwnEvent(principal, eventPublicId);
        Optional<ComposeJob> existing = sameKey(principal, request);
        if (existing.isPresent()) {
            return replay(existing.get(), event, request);   // 기다리는 사이 같은 키의 요청이 먼저 접수됐다
        }
        participantService.requireActive(principal);
        CaptureRun run = participantService.activeRun(principal, request.captureRunId());
        // 보관 종료와 같은 행사 행 잠금으로 줄을 선다 — 검사를 통과한 접수가 커밋 전에 보관 종료되지 않게
        participantService.requireCaptureOpenLocked(event);
        FrameVersion version = offeredVersion(run, request.frameVersionId());   // 그사이 긴급 회수됐을 수 있다
        List<Asset> inputs = inputs(principal, run, request.sourceAssetIds());
        requireNoJob(run);

        ComposeSpec spec;
        List<Long> bound = new ArrayList<>(inputs.stream().map(Asset::getId).toList());
        if (upload == null) {
            spec = frameSpecComposer.compose(version);
        } else {
            ParticipantFreeTextService.Prepared text = checked.text();
            bound.add(assetRepository.save(Asset.serverTextRender(upload.assetId, event.getId(), principal.participantId(), run.getId(),
                    upload.key(), text.rendered().png().length, text.rendered().width(), text.rendered().height(),
                    text.text().text(), text.style().id(), LocalDateTime.now(clock))).getId());
            spec = OutputLogoPlacer.withTopLayer(text.spec(), upload.key(), text.x(), text.y(),
                    text.rendered().width(), text.rendered().height());
            upload.used = true;
        }
        // 출력 로고 — 경험 발행본이 ORGANIZER_LOGO 면 주최자 로고를 맨 위에(문구보다 위)
        spec = outputLogoPlacer.apply(run.getExperienceVersionId(), spec);

        ComposeJob prepared = ComposeJob.forParticipant(principal.participantId(), checked.storageRoot(),
                version.getFrameId(), request.idempotencyKey(), inputs.stream().map(Asset::getS3Key).toList(),
                spec, event.getId(), run.getId(), run.getExperienceVersionId(), version.getId());
        prepared.fixRetention(LocalDateTime.now(clock).plusDays(event.getResultRetentionDays()));
        ComposeJob job = composeService.accept(prepared);
        // 입력은 한 작업에만 — 동시에 다른 작업이 같은 입력을 묶었으면 여기서 진다(트랜잭션 전체가 롤백된다)
        if (assetRepository.bindToJob(bound, job.getId()) != bound.size()) {
            throw new BusinessException(ParticipantErrorCode.INPUT_NOT_USABLE, "다른 작업에 이미 묶인 입력이 있다");
        }
        // 사용량 예약 — 작업 저장과 같은 트랜잭션. 한도가 없으면 ENT-002 로 작업·입력 귀속까지 함께 롤백된다
        entitlementService.reserve(job.getId(), event);
        return accepted(job, resultService.issue(job, event));
    }

    private Optional<ComposeJob> sameKey(ParticipantPrincipal principal, ParticipantDtos.ComposeRequest request) {
        return composeJobRepository.findByIdempotencyScopeAndIdempotencyKey(
                ComposeJob.participantScope(principal.participantId()), request.idempotencyKey());
    }

    // 회차 하나는 결과 하나(CaptureRun). 멱등키를 잃은 화면이 다시 올려 두 벌을 만들고 사용량을 두 번 쓰지 않게.
    // 기존 작업을 돌려주지 않는다 — 새 키는 새 요청이라 프레임·사진이 다를 수 있고, 그러면 옛 사진을 조용히 내주게 된다
    private void requireNoJob(CaptureRun run) {
        composeJobRepository.findFirstByCaptureRunIdAndStatusInAndDeletedAtIsNullOrderByIdDesc(run.getId(),
                List.of(ComposeStatus.PENDING, ComposeStatus.DONE)).ifPresent(job -> {
            throw new BusinessException(ParticipantErrorCode.RUN_ALREADY_COMPOSED, "이미 합성이 있는 회차: " + run.getPublicId(),
                    Map.of("jobId", job.getId(), "status", job.getStatus()));
        });
    }

    // 정확히 동시에 온 같은 키의 패자 — 승자를 새 트랜잭션에서 다시 읽는다(개인 합성과 같은 처리).
    // 승자가 없으면 null — 다른 제약 위반이라 호출자가 원래 예외를 던진다
    @Transactional
    public ParticipantDtos.ComposeAccepted replayAfterConflict(ParticipantPrincipal principal, String eventPublicId,
                                                               ParticipantDtos.ComposeRequest request) {
        Event event = participantService.requireOwnEvent(principal, eventPublicId);
        return composeJobRepository.findByIdempotencyScopeAndIdempotencyKey(
                        ComposeJob.participantScope(principal.participantId()), request.idempotencyKey())
                .map(job -> replay(job, event, request))
                .orElse(null);
    }

    // 같은 키 = 같은 요청. 프레임·입력(칸 순서까지)이 같으면 기존 작업 + 새 결과 토큰 —
    // 토큰 원문을 저장하지 않으므로 이전 것을 다시 줄 수 없다. 이전 토큰도 계속 유효하다
    private ParticipantDtos.ComposeAccepted replay(ComposeJob job, Event event, ParticipantDtos.ComposeRequest request) {
        Map<String, String> keyById = assetRepository.findAllByPublicIdIn(request.sourceAssetIds()).stream()
                .collect(Collectors.toMap(Asset::getPublicId, Asset::getS3Key));
        List<String> requestedKeys = request.sourceAssetIds().stream().map(keyById::get).toList();
        if (!request.frameVersionId().equals(job.getFrameVersionId()) || !job.sourceKeys().equals(requestedKeys)
                || !freeTextService.matches(assetRepository.findServerTextRenderByJob(job.getId()), request.freeText())) {
            throw new BusinessException(MediaErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        return accepted(job, resultService.issue(job, event));
    }

    // 회차에 고정된 경험 발행본이 내놓는 프레임 발행본만 — 아니면 PART-004. 합성과 미리보기가 같은 판정을 쓴다
    private FrameVersion offeredVersion(CaptureRun run, Long frameVersionId) {
        if (!participantService.offers(run.getExperienceVersionId(), frameVersionId)) {
            throw new BusinessException(ParticipantErrorCode.FRAME_NOT_OFFERED);
        }
        return frameVersionRepository.findById(frameVersionId)
                .orElseThrow(() -> new BusinessException(ParticipantErrorCode.FRAME_NOT_OFFERED));
    }

    // 칸 순서대로 4개 — 이 회차·이 참가자의 VERIFIED 촬영 입력이고 아직 어느 작업에도 묶이지 않았어야 한다
    private List<Asset> inputs(ParticipantPrincipal principal, CaptureRun run, List<String> assetIds) {
        if (assetIds.stream().distinct().count() != assetIds.size()) {
            throw new BusinessException(ParticipantErrorCode.INPUT_NOT_USABLE, "같은 입력을 두 칸에 넣었다");
        }
        Map<String, Asset> found = assetRepository.findAllByPublicIdIn(assetIds).stream()
                .collect(Collectors.toMap(Asset::getPublicId, Function.identity()));
        return assetIds.stream().map(id -> {
            Asset asset = found.get(id);
            if (asset == null || asset.getPurpose() != AssetPurpose.CAPTURE_INPUT || !asset.isVerified()
                    || !principal.participantId().equals(asset.getParticipantId())
                    || !run.getId().equals(asset.getCaptureRunId())
                    || asset.getBoundComposeJobId() != null) {
                throw new BusinessException(ParticipantErrorCode.INPUT_NOT_USABLE, "쓸 수 없는 입력: " + id);
            }
            return asset;
        }).toList();
    }

    // 완료 뒤 사라졌을 수 있다(정리·삭제). HEAD 오류는 미업로드로 단정하지 않고 그대로 올린다(R5 L552·L680)
    private void requireStored(String key) {
        if (fileStorageService.head(key).isEmpty()) {
            throw new BusinessException(ParticipantErrorCode.INPUT_NOT_USABLE, "저장소에 없는 입력: " + key);
        }
    }

    /** 자유 문구 미리보기 — 합성과 같은 서버 렌더. 상태를 남기지 않는다(올리지도, 기록하지도 않는다) */
    @Transactional(readOnly = true)
    public ParticipantDtos.TextPreviewResponse preview(ParticipantPrincipal principal, String eventPublicId,
                                                       ParticipantDtos.TextPreviewRequest request) {
        participantService.requireOwnEvent(principal, eventPublicId);
        participantService.requireActive(principal);
        if (!rateLimiter.tryAcquire("free-text-preview", String.valueOf(principal.participantId()), PREVIEWS_PER_MINUTE,
                Duration.ofMinutes(1))) {
            throw new BusinessException(GlobalErrorCode.TOO_MANY_REQUESTS);
        }
        // 회차에 고정된 경험 발행본으로 — 촬영 중 행사를 다시 게시해도 합성(submit)과 같은 정책·프레임으로 굽는다(#45 Codex)
        CaptureRun run = participantService.activeRun(principal, request.captureRunId());
        FrameVersion version = offeredVersion(run, request.frameVersionId());
        ParticipantFreeTextService.Prepared text = freeTextService.prepare(run.getExperienceVersionId(), version,
                new ParticipantDtos.FreeText(request.text(), request.styleId()));
        return new ParticipantDtos.TextPreviewResponse(request.text(), request.styleId(),
                "data:image/png;base64," + Base64.getEncoder().encodeToString(text.rendered().png()),
                text.x(), text.y(), text.rendered().width(), text.rendered().height(),
                text.spec().canvasWidth(), text.spec().canvasHeight());
    }

    private void discard(String key) {
        try {
            fileStorageService.delete(key);
        } catch (RuntimeException e) {
            log.warn("[자유 문구] 접수하지 못한 요청의 PNG 를 지우지 못했다 key={}", key, e);
        }
    }

    private static ParticipantDtos.ComposeAccepted accepted(ComposeJob job, ResultTokenResponse token) {
        return new ParticipantDtos.ComposeAccepted(job.getId(), job.getStatus(), token.resultToken(), token.resultExpiresAt());
    }
}
