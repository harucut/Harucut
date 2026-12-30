package com.harucut.frame.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.asset.service.AssetService;
import com.harucut.audit.service.AuditLogService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.cell.PhotoCell;
import com.harucut.frame.cell.PhotoCells;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.frame.dto.PickableFrameVersion;
import com.harucut.frame.entity.Frame;
import com.harucut.frame.entity.FrameComponent;
import com.harucut.frame.entity.FrameVersion;
import com.harucut.frame.entity.FrameVersionAsset;
import com.harucut.frame.enums.ComponentType;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.frame.layout.FrameLayout;
import com.harucut.frame.repository.FrameRepository;
import com.harucut.frame.repository.FrameVersionAssetRepository;
import com.harucut.frame.repository.FrameVersionRepository;
import com.harucut.frame.version.FrameSpecV2;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.service.WorkspaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 프레임의 현재 상태를 불변 발행본(FrameSpec v2)으로 고정한다 (ADR-0006 §4).
 *
 * <p>발행본은 자산만 참조한다. key 문자열로만 저장된 예전 이미지는 발행할 때 자산으로 편입하고 같은 검증을 돌린다 —
 * 프레임 자체는 고치지 않는다(프레임 version 이 바뀌면 편집기의 다음 저장이 409 가 된다). 편입된 key 는 자산 행이
 * 생겼으므로 이후 프레임 정리에서 지워지지 않는다(FrameComponentAssembler.scheduleDeletion).
 */
@Service
@RequiredArgsConstructor
public class FrameVersionService {

    private static final String LAYER_ROLE = "FOREGROUND";

    private final FrameRepository frameRepository;
    private final FrameVersionRepository frameVersionRepository;
    private final FrameVersionAssetRepository frameVersionAssetRepository;
    private final FrameService frameService;
    private final FrameComponentAssembler frameComponentAssembler;
    private final AssetService assetService;
    private final AssetRepository assetRepository;
    private final WorkspaceService workspaceService;
    private final UserRepository userRepository;
    private final FileStorageService fileStorageService;
    private final ObjectMapper objectMapper;
    private final AuditLogService auditLogService;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public FrameVersionResponse publish(String publicId, Long frameId) {
        return publish(() -> {
            User user = userRepository.getByPublicId(publicId);
            frameService.getEditableFrame(user, frameId);
            return user;
        }, frameId, this::publisherOf);
    }

    // 시스템 프레임: 소유자·공간이 없다. 편입 자산은 SYSTEM 범위(workspace NULL)
    public FrameVersionResponse publishSystem(String adminPublicId, Long frameId) {
        return publish(() -> userRepository.getByPublicId(adminPublicId), frameId, (admin, frame) -> {
            if (!frame.isSystem()) {
                throw new BusinessException(FrameErrorCode.SYSTEM_FRAME_NOT_FOUND);
            }
            return new Publisher(admin.getId(), null, null);
        });
    }

    // 예전 key 의 편입은 S3 에서 내려받아 디코드한다 — 프레임 행을 잠그기 전에 끝내, 그동안 다른 저장·발행과 DB 커넥션이 기다리지 않게 한다.
    // 잠근 뒤에는 이미 편입된 자산을 DB 에서 찾기만 한다(그사이 프레임이 바뀌어 새 key 가 생겼을 때만 그 자리에서 편입한다)
    private FrameVersionResponse publish(Supplier<User> authorizedActor, Long frameId, BiFunction<User, Frame, Publisher> publisherOf) {
        List<Runnable> adoptions = transactions.execute(status -> {
            User user = authorizedActor.get();
            Frame frame = frameRepository.findById(frameId).orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
            Publisher publisher = publisherOf.apply(user, frame);
            frameComponentAssembler.assertComposable(frame);
            return adoptions(frame, publisher);
        });
        adoptions.forEach(Runnable::run);
        return transactions.execute(status -> {
            // 편입하는 동안 공간에서 빠졌거나 역할이 내려갔을 수 있다 — 편집 권한부터 다시 본다
            User user = authorizedActor.get();
            Frame frame = lock(frameId);
            return doPublish(frame, publisherOf.apply(user, frame));
        });
    }

    private Publisher publisherOf(User user, Frame frame) {
        if (workspaceService.organization(frame.getWorkspaceId()).isPresent()) {
            // 조직 공간 프레임은 여러 멤버의 이미지가 섞인다 — 발행하는 사람 폴더로 다시 묻지 않는다.
            // 조직 프레임은 저장 소유권 검사가 생긴 뒤에 생겼으므로 들어 있는 key 는 전부 저장 때 검사를 통과했다
            return new Publisher(user.getId(), null, frame.getWorkspaceId());
        }
        Long workspaceId = frame.getWorkspaceId() != null
                ? frame.getWorkspaceId()
                : workspaceService.personalWorkspaceOf(user.getId()).getId();
        return new Publisher(user.getId(), user.getPublicId(), workspaceId);
    }

    // 자산 참조 없이 key 로만 저장된 이미지들. 발행할 수 없는 컴포넌트(굽지 않은 글자·S3 밖 이미지)는 doPublish 가 거절한다
    private List<Runnable> adoptions(Frame frame, Publisher publisher) {
        List<Runnable> adoptions = new ArrayList<>();
        if (frame.getBackground() instanceof BackgroundAttributes.Image image && image.assetId() == null) {
            adoptions.add(() -> adopt(image.key(), AssetPurpose.FRAME_ASSET, publisher));
        }
        for (FrameComponent component : frame.getComponents()) {
            boolean text = component.getType() == ComponentType.TEXT;
            Long assetId = text ? component.getRenderedAssetId() : component.getAssetId();
            String key = text ? component.getRenderedKey() : component.getSource();
            if (assetId == null && S3Keys.isManagedKey(key)) {
                adoptions.add(() -> adopt(key, text ? AssetPurpose.TEXT_RENDER : AssetPurpose.FRAME_ASSET, publisher));
            }
        }
        return adoptions;
    }

    @Transactional(readOnly = true)
    public List<FrameVersionResponse> list(String publicId, Long frameId) {
        frameService.getReadableFrame(userRepository.getByPublicId(publicId), frameId);
        return summaries(frameId);
    }

    /** 시스템 프레임의 발행본 목록(CMS) — 사용자 경로로는 시스템 프레임을 읽지 못한다 */
    @Transactional(readOnly = true)
    public List<FrameVersionResponse> listSystem(Long frameId) {
        frameRepository.findById(frameId).filter(Frame::isSystem)
                .orElseThrow(() -> new BusinessException(FrameErrorCode.SYSTEM_FRAME_NOT_FOUND));
        return summaries(frameId);
    }

    private List<FrameVersionResponse> summaries(Long frameId) {
        return frameVersionRepository.findAllByFrameIdOrderByVersionNoDesc(frameId).stream()
                .map(FrameVersionResponse::summary)
                .toList();
    }

    /**
     * 긴급 회수 — 공개 목록·고르기·게시·합성 접수에서 막는다. 이미 접수한 작업과 결과는 그대로 두고, 다른 프레임으로 대체하지 않는다(R5 L302, F32).
     * 프레임을 고칠 수 있는 사람만(조직 공간이면 OWNER·ADMIN·DESIGNER). 이미 회수했으면 처음 사유가 남는다
     */
    @Transactional
    public FrameVersionResponse revoke(String publicId, Long frameId, int versionNo, String reason) {
        User user = userRepository.getByPublicId(publicId);
        Frame frame = frameService.getEditableFrame(user, frameId);
        return revoke(user.getId(), frame, versionOf(frameId, versionNo), reason);
    }

    @Transactional
    public FrameVersionResponse restore(String publicId, Long frameId, int versionNo) {
        User user = userRepository.getByPublicId(publicId);
        Frame frame = frameService.getEditableFrame(user, frameId);
        return restore(user.getId(), frame, versionOf(frameId, versionNo));
    }

    /** 플랫폼 관리자 — 시스템 프레임과 어느 공간의 프레임이든 발행본 id 로 */
    @Transactional
    public FrameVersionResponse revokeByAdmin(String adminPublicId, Long frameVersionId, String reason) {
        FrameVersion version = versionById(frameVersionId);
        return revoke(userRepository.getByPublicId(adminPublicId).getId(), frameOf(version), version, reason);
    }

    @Transactional
    public FrameVersionResponse restoreByAdmin(String adminPublicId, Long frameVersionId) {
        FrameVersion version = versionById(frameVersionId);
        return restore(userRepository.getByPublicId(adminPublicId).getId(), frameOf(version), version);
    }

    private FrameVersionResponse revoke(Long actorId, Frame frame, FrameVersion version, String reason) {
        if (frameVersionRepository.revoke(version.getId(), reason, LocalDateTime.now(clock)) == 1) {
            auditLogService.record(actorId, frame.getWorkspaceId(), null, "FRAME_VERSION_REVOKED", "FRAME_VERSION",
                    version.getId().toString(), Map.of("reason", reason));
        }
        return FrameVersionResponse.summary(versionById(version.getId()));
    }

    private FrameVersionResponse restore(Long actorId, Frame frame, FrameVersion version) {
        if (frameVersionRepository.restore(version.getId(), LocalDateTime.now(clock)) == 1) {
            auditLogService.record(actorId, frame.getWorkspaceId(), null, "FRAME_VERSION_RESTORED", "FRAME_VERSION",
                    version.getId().toString(), null);
        }
        return FrameVersionResponse.summary(versionById(version.getId()));
    }

    private FrameVersion versionOf(Long frameId, int versionNo) {
        return frameVersionRepository.findByFrameIdAndVersionNo(frameId, versionNo)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    private FrameVersion versionById(Long frameVersionId) {
        return frameVersionRepository.findById(frameVersionId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    private Frame frameOf(FrameVersion version) {
        return frameRepository.findById(version.getFrameId())
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    /**
     * 운영자가 행사에 연결할 발행본을 고르는 목록 — 시스템 프레임과 이 공간 프레임의 최신 발행본. 발행 안 된 프레임과
     * 최신 발행본이 회수된 프레임은 없다(이전 발행본으로 몰래 내려가지 않는다 — 다시 발행하면 돌아온다).
     * 공간 멤버면 누구나(설정 PATCH 권한은 행사 API 가 따로 본다)
     */
    @Transactional(readOnly = true)
    public List<PickableFrameVersion> pickable(String publicId, String workspacePublicId) {
        User user = userRepository.getByPublicId(publicId);
        Long workspaceId = workspaceService.requireRole(workspacePublicId, user.getId(),
                WorkspaceRole.ALL).getId();
        Map<Long, Frame> frames = new LinkedHashMap<>();
        frameRepository.findSystemOrWorkspace(workspaceId).forEach(frame -> frames.put(frame.getId(), frame));
        if (frames.isEmpty()) {
            return List.of();
        }
        Map<Long, FrameVersion> latest = new HashMap<>();
        frameVersionRepository.findLatestByFrameIdIn(frames.keySet()).forEach(v -> latest.put(v.getFrameId(), v));
        return frames.values().stream()
                .filter(frame -> latest.containsKey(frame.getId()) && !latest.get(frame.getId()).revoked())
                .map(frame -> {
                    FrameVersion version = latest.get(frame.getId());
                    return new PickableFrameVersion(version.getId(), frame.getId(), version.getVersionNo(),
                            version.getFrameType(), frame.getTitle(),
                            fileStorageService.generatePresignedGetUrl(frame.getPreviewKey()),
                            frame.isSystem() ? PickableFrameVersion.Source.SYSTEM : PickableFrameVersion.Source.WORKSPACE,
                            version.getCreatedAt());
                })
                .toList();
    }

    private FrameVersionResponse doPublish(Frame frame, Publisher publisher) {
        frameComponentAssembler.assertComposable(frame);
        Map<Long, Asset> referenced = new LinkedHashMap<>();

        BackgroundAttributes background = frame.getBackground();
        if (background instanceof BackgroundAttributes.Image image) {
            Asset asset = image.assetId() != null
                    ? requireStored(assetRepository.findByPublicId(image.assetId()).orElse(null), AssetPurpose.FRAME_ASSET)
                    : adopt(image.key(), AssetPurpose.FRAME_ASSET, publisher);
            referenced.put(asset.getId(), asset);
            background = image.withKey(asset.getS3Key(), asset.getPublicId()).withUrl(null);
        }

        Map<Long, Asset> stored = assetRepository.findAllById(frame.getComponents().stream()
                        .flatMap(c -> Stream.of(c.getAssetId(), c.getRenderedAssetId()))
                        .filter(Objects::nonNull).toList())
                .stream().collect(Collectors.toMap(Asset::getId, Function.identity()));

        List<FrameSpecV2.Layer> layers = new ArrayList<>();
        for (FrameComponent component : frame.getComponents().stream()
                .sorted(Comparator.comparingInt(FrameComponent::getZIndex)).toList()) {
            Asset asset = layerAsset(component, stored, publisher);
            referenced.put(asset.getId(), asset);
            layers.add(new FrameSpecV2.Layer(
                    LAYER_ROLE,
                    component.getType() == ComponentType.TEXT ? "TEXT" : "IMAGE",
                    asset.getPublicId(), null,
                    component.getX(), component.getY(),
                    component.effectiveWidth(), component.effectiveHeight(), component.effectiveScale(),
                    component.getRotation(), component.getZIndex(), component.opacity(),
                    component.getType() == ComponentType.TEXT
                            ? new FrameSpecV2.Text(component.getSource(), component.getStyle())
                            : null));
        }

        FrameLayout layout = frame.getFrameType().getLayout();
        // 자유 칸이면 slots 는 각 칸의 회전 전 사각형, 입력 순서는 칸마다의 shotIndex(ADR-0012). 아니면 고정 레이아웃 그대로
        List<PhotoCell> photoCells = frame.getPhotoCells();
        List<FrameLayout.Slot> rects = photoCells != null ? PhotoCells.slots(photoCells) : layout.slots();
        List<FrameSpecV2.Slot> slots = new ArrayList<>();
        List<FrameSpecV2.Cell> cells = photoCells == null ? null : new ArrayList<>();
        List<FrameSpecV2.SlotBinding> bindings = new ArrayList<>();
        for (int i = 0; i < rects.size(); i++) {
            String slotId = "s" + (i + 1);
            FrameLayout.Slot slot = rects.get(i);
            slots.add(new FrameSpecV2.Slot(slotId, slot.x(), slot.y(), slot.width(), slot.height()));
            if (photoCells != null) {
                PhotoCell cell = photoCells.get(i);
                cells.add(new FrameSpecV2.Cell(slotId, cell.x(), cell.y(), cell.width(), cell.height(), cell.rotation(),
                        cell.shape(), cell.shotIndex()));
            }
            bindings.add(new FrameSpecV2.SlotBinding(slotId, photoCells == null ? i : photoCells.get(i).shotIndex()));
        }
        FrameSpecV2 spec = new FrameSpecV2(
                FrameSpecV2.SCHEMA_VERSION,
                new FrameSpecV2.Canvas(layout.canvasWidth(), layout.canvasHeight()),
                background,
                new FrameSpecV2.Layout(frame.getFrameType(), slots, cells),
                frame.getCellCutouts(),
                bindings,
                layers,
                FrameSpecV2.EditPolicy.FIXED);

        int versionNo = nextVersionNo(frame.getId());
        FrameVersion version = frameVersionRepository.save(FrameVersion.publish(
                frame.getId(), versionNo, frame.getFrameType(), objectMapper.writeValueAsString(spec), publisher.userId()));
        referenced.keySet().forEach(assetId ->
                frameVersionAssetRepository.save(new FrameVersionAsset(version.getId(), assetId)));
        return FrameVersionResponse.full(version, withUrls(spec, referenced.values()));
    }

    private Asset layerAsset(FrameComponent component, Map<Long, Asset> stored, Publisher publisher) {
        if (component.getType() == ComponentType.TEXT) {
            if (component.getRenderedKey() == null || component.getRenderedKey().isBlank()) {
                throw new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE,
                        "구운 텍스트 이미지(renderedKey)가 없는 프레임은 발행할 수 없다.");
            }
            return component.getRenderedAssetId() != null
                    ? requireStored(stored.get(component.getRenderedAssetId()), AssetPurpose.TEXT_RENDER)
                    : adopt(component.getRenderedKey(), AssetPurpose.TEXT_RENDER, publisher);
        }
        if (component.getAssetId() != null) {
            return requireStored(stored.get(component.getAssetId()), AssetPurpose.FRAME_ASSET);
        }
        if (!S3Keys.isManagedKey(component.getSource())) {
            // 정적 스티커 경로·외부 URL — 합성기가 읽을 수 없다(합성 API 와 같은 규칙)
            throw new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE,
                    "S3에 없는 자산은 발행할 수 없다: " + component.getSource());
        }
        return adopt(component.getSource(), AssetPurpose.FRAME_ASSET, publisher);
    }

    // 예전 key 를 자산으로 편입. 사용자 프레임이면 그 사용자 폴더의 key 여야 한다(저장·합성과 같은 소유권 규칙)
    private Asset adopt(String key, AssetPurpose purpose, Publisher publisher) {
        if (publisher.ownerPublicId() != null) {
            S3Keys.assertOwnedBy(key, publisher.ownerPublicId());
        }
        AssetService.AdoptResult result = assetService.adopt(key, purpose, publisher.workspaceId(), publisher.userId());
        if (result.rejection() != null) {
            throw new BusinessException(FrameErrorCode.ASSET_NOT_USABLE,
                    "자산 편입 실패 " + key + ": " + result.rejection().getCode());
        }
        return result.asset();
    }

    // 저장 시점에 이미 검사한 자산 참조 — 그사이 상태가 바뀌었을 수 있어 검증 상태와 용도만 다시 본다
    private static Asset requireStored(Asset asset, AssetPurpose purpose) {
        if (asset == null || !asset.isVerified() || asset.getPurpose() != purpose) {
            throw new BusinessException(FrameErrorCode.ASSET_NOT_USABLE, "발행할 수 없는 자산 참조");
        }
        return asset;
    }

    private FrameSpecV2 withUrls(FrameSpecV2 spec, Collection<Asset> assets) {
        Map<String, String> keyByPublicId = assets.stream()
                .collect(Collectors.toMap(Asset::getPublicId, Asset::getS3Key));
        BackgroundAttributes background = spec.background() instanceof BackgroundAttributes.Image image
                ? image.withUrl(presign(image.key()))
                : spec.background();
        List<FrameSpecV2.Layer> layers = spec.layers().stream()
                .map(layer -> layer.withUrl(presign(keyByPublicId.get(layer.assetId()))))
                .toList();
        return spec.withUrls(background, layers);
    }

    private String presign(String key) {
        return key == null ? null : fileStorageService.shortGetUrl(key);
    }

    // 프레임 행의 카운터를 +1 한 값. 카운터가 생기기 전(배포 전후)에 매긴 번호가 더 크면 그 다음 번호로 카운터를 올린다
    private int nextVersionNo(Long frameId) {
        frameRepository.bumpVersionNo(frameId);
        int counter = frameRepository.lockedVersionNo(frameId);
        int floor = frameVersionRepository.findMaxVersionNo(frameId) + 1;
        if (floor > counter) {
            frameRepository.raiseVersionNo(frameId, floor);
            return floor;
        }
        return counter;
    }

    private Frame lock(Long frameId) {
        return frameRepository.findByIdForUpdate(frameId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    // 발행 주체. 시스템 프레임이면 ownerPublicId·workspaceId 가 null, 조직 공간 프레임이면 ownerPublicId 만 null
    private record Publisher(Long userId, String ownerPublicId, Long workspaceId) {
    }
}
