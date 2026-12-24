package com.harucut.export.service;

import com.harucut.audit.service.AuditLogService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.entitlement.enums.Feature;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.event.entity.Event;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.event.service.EventAccessPolicy;
import com.harucut.export.dto.ExportDtos;
import com.harucut.export.entity.ExportJob;
import com.harucut.export.entity.ExportJobItem;
import com.harucut.export.enums.ExportStatus;
import com.harucut.export.exception.ExportErrorCode;
import com.harucut.export.repository.ExportJobItemRepository;
import com.harucut.export.repository.ExportJobRepository;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.result.dto.DownloadUrlResponse;
import com.harucut.storage.config.StorageProperties;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import com.harucut.user.repository.UserRepository;
import com.harucut.common.utils.Times;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 행사 사진 묶음 다운로드 (ADR-0008 §4). 접수만 하고 압축은 {@link ExportWorker} 가 커밋 뒤 따로 한다 —
 * API 요청 하나가 긴 압축을 맡지 않는다. 수령할 때마다 권한·담긴 사진을 다시 본다.
 */
@Service
@Transactional
public class ExportService {

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    // 묶음 하나에 담는 최대 장수 — 설정으로 바꾼 적이 없어 상수다
    static final int MAX_PHOTOS = 2000;

    private final EventAccessPolicy policy;
    private final ExportJobRepository exportJobRepository;
    private final ExportJobItemRepository itemRepository;
    private final ComposeJobRepository composeJobRepository;
    private final FileStorageService fileStorageService;
    private final S3Deleter s3Deleter;
    private final StorageProperties storageProperties;
    private final UserRepository userRepository;
    private final AuditLogService auditLogService;
    private final ApplicationEventPublisher eventPublisher;
    private final EntitlementService entitlementService;
    private final Clock clock;

    public ExportService(EventAccessPolicy policy, ExportJobRepository exportJobRepository,
                         ExportJobItemRepository itemRepository, ComposeJobRepository composeJobRepository,
                         FileStorageService fileStorageService, S3Deleter s3Deleter, StorageProperties storageProperties,
                         UserRepository userRepository, AuditLogService auditLogService,
                         ApplicationEventPublisher eventPublisher, EntitlementService entitlementService, Clock clock) {
        this.policy = policy;
        this.exportJobRepository = exportJobRepository;
        this.itemRepository = itemRepository;
        this.composeJobRepository = composeJobRepository;
        this.fileStorageService = fileStorageService;
        this.s3Deleter = s3Deleter;
        this.storageProperties = storageProperties;
        this.userRepository = userRepository;
        this.auditLogService = auditLogService;
        this.eventPublisher = eventPublisher;
        this.entitlementService = entitlementService;
        this.clock = clock;
    }

    public ExportDtos.Export create(String actorPublicId, String eventPublicId, ExportDtos.ExportRequest request) {
        Long actorId = userRepository.getByPublicId(actorPublicId).getId();
        Event event = policy.requirePhoto(actorId, eventPublicId, PhotoPermission.BULK_DOWNLOAD);
        entitlementService.requireFeature(event, Feature.BULK_DOWNLOAD);   // 계약 기능 — 없으면 403 ENT-004
        List<ComposeJob> targets = targets(event, request);
        return view(accept(ExportJob.pending(event.getWorkspaceId(), event.getId(), event.getPublicId(), actorId, targets.size()),
                targets, Map.of("photoCount", targets.size())));
    }

    @Transactional(readOnly = true)
    public ExportDtos.Export get(String actorPublicId, String eventPublicId, String exportPublicId) {
        Long actorId = userRepository.getByPublicId(actorPublicId).getId();
        Event event = policy.requirePhoto(actorId, eventPublicId, PhotoPermission.BULK_DOWNLOAD);
        return view(own(event, actorId, exportPublicId));
    }

    @Transactional(readOnly = true)
    public List<ExportDtos.Export> mine(String actorPublicId, String eventPublicId) {
        Long actorId = userRepository.getByPublicId(actorPublicId).getId();
        Event event = policy.requirePhoto(actorId, eventPublicId, PhotoPermission.BULK_DOWNLOAD);
        return exportJobRepository.findByEventIdAndRequestedByUserIdOrderByIdDesc(event.getId(), actorId, PageRequest.of(0, 20))
                .stream().map(this::view).toList();
    }

    /**
     * 수령 — 권한·상태·기한·담긴 사진을 다시 본다. 무효면 그 자리에서 EXPIRED 로 바꾸고 객체를 지운 뒤 410.
     * 그 변경이 예외로 롤백되지 않게 BusinessException 으로 롤백하지 않는다(판정 전에는 아무것도 쓰지 않는다).
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public DownloadUrlResponse download(String actorPublicId, String eventPublicId, String exportPublicId) {
        Long actorId = userRepository.getByPublicId(actorPublicId).getId();
        Event event = policy.requirePhoto(actorId, eventPublicId, PhotoPermission.BULK_DOWNLOAD);
        ExportJob export = own(event, actorId, exportPublicId);
        requireDone(export);
        return receive(export, event.getName());
    }

    /** 사진 삭제 — 그 사진을 담은 살아 있는 묶음을 무효로 하고 객체를 지운다(진행 중이면 워커가 완료하지 못하고 스스로 지운다) */
    public void invalidateContaining(Long composeJobId) {
        exportJobRepository.findLiveContaining(composeJobId).forEach(this::expire);
    }

    void expire(ExportJob export) {
        if (exportJobRepository.expire(export.getId(), LocalDateTime.now(clock)) == 1) {
            s3Deleter.deleteAfterCommit(List.of(export.getS3Key()));
        }
    }

    // ── 행사 묶음과 여러 행사 묶음(MultiExportService)이 함께 쓰는 접수·수령 규칙 ──

    /**
     * 접수 — 1장 이상 MAX_PHOTOS 장 이하(아니면 EXPORT-003)인 묶음을 저장하고, 담을 사진을 고른 순서대로 남기고, 감사에 적고,
     * 커밋 뒤 압축을 시작시킨다. 범위(행사·프로젝트·공간)는 넘겨받은 작업 행에 이미 들어 있다
     */
    ExportJob accept(ExportJob pending, List<ComposeJob> targets, Map<String, ?> auditDetail) {
        if (targets.isEmpty() || targets.size() > MAX_PHOTOS) {
            throw new BusinessException(ExportErrorCode.INVALID_SELECTION,
                    "묶을 사진 " + targets.size() + "장 — 1장 이상 " + MAX_PHOTOS + "장 이하여야 합니다.");
        }
        ExportJob export = exportJobRepository.save(pending);
        for (int i = 0; i < targets.size(); i++) {
            itemRepository.save(new ExportJobItem(export.getId(), targets.get(i).getId(), i));
        }
        auditLogService.record(export.getRequestedByUserId(), export.getWorkspaceId(), export.getEventId(), "EXPORT_CREATED", "EXPORT",
                export.getPublicId(), auditDetail);
        eventPublisher.publishEvent(new ExportRequestedEvent(export.getId()));
        return export;
    }

    // 다 만든 묶음만 받을 수 있다 — 만드는 중이면 EXPORT-001, 실패·만료면 410 EXPORT-002
    static void requireDone(ExportJob export) {
        switch (export.getStatus()) {
            case PENDING, RUNNING -> throw new BusinessException(ExportErrorCode.NOT_READY);
            case FAILED, EXPIRED -> throw new BusinessException(ExportErrorCode.GONE);
            case DONE -> {
            }
        }
    }

    /**
     * 수령의 뒷부분 — 기한·담긴 사진을 다시 보고(무효면 EXPIRED 로 바꾸고 410), 「{이름}-{만든 날 YYYYMMDD}.zip」 으로 받을 URL 을
     * 내주고 감사에 적는다. 부르는 쪽 트랜잭션에 참여하므로 여기서도 BusinessException 으로 롤백을 표시하지 않는다(EXPIRED 가 남아야 한다)
     */
    @Transactional(noRollbackFor = BusinessException.class)
    DownloadUrlResponse receive(ExportJob export, String name) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (!now.isBefore(export.getExpiresAt()) || itemRepository.containsUnavailable(export.getId(), now)) {
            expire(export);
            throw new BusinessException(ExportErrorCode.GONE);
        }
        String filename = name + "-" + export.getCreatedAt().atZone(clock.getZone()).format(FILE_DATE) + ".zip";
        String url = fileStorageService.generatePresignedDownloadUrl(export.getS3Key(), filename,
                storageProperties.download().getTtl());
        auditLogService.record(export.getRequestedByUserId(), export.getWorkspaceId(), export.getEventId(), "EXPORT_DOWNLOADED", "EXPORT",
                export.getPublicId(), null);
        return new DownloadUrlResponse(url, Times.offset(LocalDateTime.now(clock).plus(storageProperties.download().getTtl()), clock));
    }

    private List<ComposeJob> targets(Event event, ExportDtos.ExportRequest request) {
        // photoIds 를 보냈으면(빈 목록 포함) 명시 선택이다 — 빈 목록이 필터·전체로 떨어지면 안 된다(빈 선택은 EXPORT-003)
        if (request.photoIds() != null) {
            Map<Long, ComposeJob> found = composeJobRepository.findAllById(request.photoIds()).stream()
                    .filter(job -> event.getId().equals(job.getEventId()) && usable(job, LocalDateTime.now(clock)))
                    .collect(Collectors.toMap(ComposeJob::getId, Function.identity()));
            // 요청 순서를 지키고, 이 행사의 완성 사진이 아닌 id 는 조용히 뺀다
            return request.photoIds().stream().distinct().map(found::get).filter(Objects::nonNull).toList();
        }
        ExportDtos.ExportFilter filter = request.filter();
        List<Object[]> rows = composeJobRepository.findEventPhotos(event.getId(), LocalDateTime.now(clock), ComposeStatus.DONE,
                filter == null ? null : filter.channel(), filter == null ? null : filter.frameVersionId(),
                filter == null ? null : Times.local(filter.from(), clock), filter == null ? null : Times.local(filter.to(), clock),
                null, null, PageRequest.of(0, MAX_PHOTOS + 1));
        List<ComposeJob> jobs = new ArrayList<>();
        rows.forEach(row -> jobs.add((ComposeJob) row[0]));
        return jobs.stream().filter(job -> usable(job, LocalDateTime.now(clock))).toList();
    }

    // 묶을 수 있는 사진 — 완성됐고, 지워지지 않았고, 보관 기한이 남았다(정리 배치 전이어도 기한이 지나면 묶지 않는다 —
    // 사진함·결과 링크와 같은 판정). 접수(여기)와 압축(ExportWorker)이 같은 규칙을 쓴다. 수령 때의 재검사는
    // ExportJobItemRepository.containsUnavailable 이 같은 「지워짐·기한」 조건을 JPQL 로 본다
    static boolean usable(ComposeJob job, LocalDateTime now) {
        return job.getStatus() == ComposeStatus.DONE && !job.isDeleted() && job.getResultKey() != null
                && !job.retentionEndedAt(now);
    }

    // 다른 사람이 만든 묶음은 없는 것처럼 — 404
    private ExportJob own(Event event, Long actorId, String exportPublicId) {
        return exportJobRepository.findByPublicId(exportPublicId)
                .filter(found -> event.getId().equals(found.getEventId()) && found.getRequestedByUserId().equals(actorId))
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    ExportDtos.Export view(ExportJob export) {
        return view(export, null);
    }

    // 여러 행사 묶음이면 scope 와 담긴 행사들을 싣는다(행사 묶음에서는 둘 다 없다)
    ExportDtos.Export view(ExportJob export, List<ExportDtos.ExportEvent> events) {
        return new ExportDtos.Export(export.getPublicId(), export.getStatus(), export.getPhotoCount(), export.getSizeBytes(),
                export.getStatus() == ExportStatus.DONE ? Times.offset(export.getExpiresAt(), clock) : null, Times.offset(export.getCreatedAt(), clock),
                events == null ? null : export.getScope(), events);
    }

    /** 행사의 묶을 수 있는 완성 사진 전부(최대 MAX_PHOTOS + 1 장) — 여러 행사 묶음이 행사마다 부른다 */
    List<ComposeJob> visiblePhotos(Event event) {
        return targets(event, new ExportDtos.ExportRequest(null, null));
    }
}
