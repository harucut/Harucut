package com.harucut.frame.version;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.enums.AssetStatus;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.cell.PhotoCell;
import com.harucut.frame.entity.Frame;
import com.harucut.frame.entity.FrameComponent;
import com.harucut.frame.version.FrameSpecV2;
import com.harucut.frame.dto.FrameCreateRequest;
import com.harucut.frame.dto.FrameResponse;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.frame.entity.FrameVersion;
import com.harucut.frame.entity.FrameVersionAsset;
import com.harucut.frame.enums.ComponentType;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.frame.repository.FrameRepository;
import com.harucut.frame.repository.FrameVersionAssetRepository;
import com.harucut.frame.repository.FrameVersionRepository;
import com.harucut.frame.service.FrameService;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import com.harucut.support.FrameFixtures;
import com.harucut.support.Images;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.service.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

/*
 * 자산으로 참조한 프레임(지금 편집기가 저장하는 모양)의 발행 — 편입 없이 저장된 참조를 그대로 고정하는지,
 * 그사이 자산이 달라졌으면 막는지, 발행본을 다시 읽을 때와 합성기 입력으로 바꿀 때 같은 자산 key 를 쓰는지.
 * 발행 번호의 바닥값 보정과 시스템 프레임 관문도 여기서 본다. S3 만 가짜다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("프레임 발행 — 자산 참조·번호·관문 통합")
class FrameVersionAssetReferenceIntegrationTest {

    @Autowired private FrameService frameService;
    @Autowired private FrameVersionService frameVersionService;
    @Autowired private FrameSpecComposer frameSpecComposer;
    @Autowired private FrameRepository frameRepository;
    @Autowired private FrameVersionRepository frameVersionRepository;
    @Autowired private FrameVersionAssetRepository frameVersionAssetRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceService workspaceService;

    @MockitoBean
    private FileStorageService fileStorageService;

    private User user;
    private String root;
    private Asset background;
    private Asset sticker;
    private Asset text;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.localUser("asset-publisher@harucut.com", "encoded", "발행자"));
        root = S3Keys.userRoot(user.getPublicId());
        given(fileStorageService.shortGetUrl(anyString())).willAnswer(invocation -> "https://s3/short/" + invocation.getArgument(0));
        given(fileStorageService.generatePresignedGetUrl(anyString())).willAnswer(invocation -> "https://s3/" + invocation.getArgument(0));
        background = verified(AssetPurpose.FRAME_ASSET, root + "assets/bg.png");
        sticker = verified(AssetPurpose.FRAME_ASSET, root + "assets/heart.png");
        text = verified(AssetPurpose.TEXT_RENDER, root + "assets/text.png");
    }

    @Test
    @DisplayName("자산으로 참조한 배경·스티커·글자는 편입 없이 그 자산 그대로 발행본이 된다 — 레이어는 zIndex 순, 응답에만 짧은 URL")
    void publishesStoredAssetReferences() {
        FrameResponse frame = createFrameWithAssets();

        FrameVersionResponse published = frameVersionService.publish(user.getPublicId(), frame.frameId());

        // 이미 자산이다 — S3 를 다시 보지 않고(편입 없음) 자산 행도 늘지 않는다
        then(fileStorageService).should(never()).head(anyString());
        then(fileStorageService).should(never()).downloadBytes(anyString());
        assertThat(assetRepository.findAll()).hasSize(3);

        FrameSpecV2 spec = published.spec();
        assertThat(spec.background()).isEqualTo(new BackgroundAttributes.Image(background.getS3Key(), 0.8,
                "https://s3/short/" + background.getS3Key(), background.getPublicId(), null, null, null, null));
        assertThat(spec.layers()).extracting(FrameSpecV2.Layer::kind).containsExactly("TEXT", "IMAGE");
        assertThat(spec.layers()).extracting(FrameSpecV2.Layer::assetId)
                .containsExactly(text.getPublicId(), sticker.getPublicId());
        assertThat(spec.layers()).extracting(FrameSpecV2.Layer::url)
                .containsExactly("https://s3/short/" + text.getS3Key(), "https://s3/short/" + sticker.getS3Key());
        assertThat(spec.layers()).extracting(FrameSpecV2.Layer::zIndex).containsExactly(1, 2);
        assertThat(spec.layers()).extracting(FrameSpecV2.Layer::opacity).containsExactly(1.0, 0.5);
        assertThat(spec.layers().get(0).text()).isEqualTo(new FrameSpecV2.Text("우리 결혼해요", Map.of()));
        assertThat(spec.layers().get(1).text()).isNull();
        assertThat(spec.layers().get(1)).extracting(FrameSpecV2.Layer::x, FrameSpecV2.Layer::y, FrameSpecV2.Layer::width,
                        FrameSpecV2.Layer::height, FrameSpecV2.Layer::scale, FrameSpecV2.Layer::rotation, FrameSpecV2.Layer::role)
                .containsExactly(10.0, 20.0, 100.0, 50.0, 2.0, 15.0, "FOREGROUND");

        assertThat(frameVersionAssetRepository.findAll()).extracting(FrameVersionAsset::getAssetId)
                .containsExactlyInAnyOrder(background.getId(), sticker.getId(), text.getId());
        // 저장된 문서에는 URL 이 없다 — URL 은 읽을 때마다 새로 서명한다
        assertThat(frameVersionRepository.findById(published.frameVersionId()).orElseThrow().getSpecJson())
                .doesNotContain("https://s3/");
    }

    @Test
    @DisplayName("합성기 입력: 레이어는 자산 key 로, 배경은 key 만(자산 id·URL 없음), 칸은 고정 레이아웃 그대로")
    void composerUsesAssetKeys() {
        Long versionId = frameVersionService.publish(user.getPublicId(), createFrameWithAssets().frameId()).frameVersionId();

        ComposeSpec spec = frameSpecComposer.compose(frameVersionRepository.findById(versionId).orElseThrow());

        assertThat(spec.layers()).extracting(ComposeSpec.Layer::source).containsExactly(text.getS3Key(), sticker.getS3Key());
        assertThat(spec.layers()).extracting(ComposeSpec.Layer::opacity).containsExactly(1.0, 0.5);
        assertThat(spec.layers().get(1)).isEqualTo(
                new ComposeSpec.Layer(sticker.getS3Key(), 10.0, 20.0, 100.0, 50.0, 2.0, 15.0, 2, 0.5));
        assertThat(spec.background()).isEqualTo(
                new BackgroundAttributes.Image(background.getS3Key(), 0.8, null, null, null, null, null, null));
        assertThat(spec.slots()).isEqualTo(FrameType.CLASSIC.getLayout().slots());
        assertThat(spec.cells()).isNull();
    }

    @Test
    @DisplayName("합성기 입력: 발행본의 자산 행이 없으면 FRAME-005")
    void composerRejectsMissingAsset() {
        FrameVersion version = frameVersionRepository.findById(
                frameVersionService.publish(user.getPublicId(), createFrameWithAssets().frameId()).frameVersionId()).orElseThrow();
        assetRepository.delete(text);
        assetRepository.flush();

        assertCode(() -> frameSpecComposer.compose(version), FrameErrorCode.ASSET_NOT_USABLE);
    }

    @Test
    @DisplayName("저장 뒤 스티커 자산이 사라졌거나, 검증 상태가 아니거나, 용도가 달라졌으면 발행은 FRAME-005")
    void storedStickerReferenceMustStillBeUsable() {
        Long frameId = createFrameWithAssets().frameId();

        ReflectionTestUtils.setField(sticker, "purpose", AssetPurpose.TEXT_RENDER);
        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
        ReflectionTestUtils.setField(sticker, "purpose", AssetPurpose.FRAME_ASSET);

        ReflectionTestUtils.setField(sticker, "status", AssetStatus.REJECTED);
        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
        ReflectionTestUtils.setField(sticker, "status", AssetStatus.VERIFIED);

        // 되돌리면 다시 발행된다 — 위 두 거절이 다른 까닭이 아니다
        assertThat(frameVersionService.publish(user.getPublicId(), frameId).versionNo()).isEqualTo(1);

        assetRepository.delete(sticker);
        assetRepository.flush();
        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
    }

    @Test
    @DisplayName("구운 글자 자산의 용도가 TEXT_RENDER 가 아니게 됐으면 발행은 FRAME-005")
    void storedTextReferenceMustBeTextRender() {
        Long frameId = createFrameWithAssets().frameId();
        ReflectionTestUtils.setField(text, "purpose", AssetPurpose.FRAME_ASSET);

        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
    }

    @Test
    @DisplayName("배경 자산이 사라졌거나 용도가 FRAME_ASSET 이 아니게 됐으면 발행은 FRAME-005")
    void storedBackgroundReferenceMustStillBeUsable() {
        Long frameId = createFrameWithAssets().frameId();

        ReflectionTestUtils.setField(background, "purpose", AssetPurpose.PAGE_THEME_ASSET);
        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
        ReflectionTestUtils.setField(background, "purpose", AssetPurpose.FRAME_ASSET);

        assetRepository.delete(background);
        assetRepository.flush();
        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), FrameErrorCode.ASSET_NOT_USABLE);
    }

    @Test
    @DisplayName("구운 PNG 없는 TEXT 가 있으면 발행은 GEN-002")
    void textWithoutRenderedKeyCannotBePublished() {
        FrameResponse frame = frameService.createFrame(user.getPublicId(), new FrameCreateRequest(
                "글자만", null, root + "frames/p.png", FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null,
                List.of(component(ComponentType.TEXT, "굽지 않은 글자", 1, null, null, null))));

        assertCode(() -> frameVersionService.publish(user.getPublicId(), frame.frameId()), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    @Test
    @DisplayName("발행 번호: 카운터보다 큰 번호의 발행본이 이미 있으면 그 다음 번호부터 이어 매긴다")
    void versionNoContinuesAfterExistingMaximum() {
        Long frameId = frameService.createFrame(user.getPublicId(), FrameFixtures.classic("번호", root + "frames/p.png")).frameId();
        frameVersionRepository.saveAndFlush(FrameVersion.publish(frameId, 5, FrameType.CLASSIC, "{}", user.getId()));

        assertThat(frameVersionService.publish(user.getPublicId(), frameId).versionNo()).isEqualTo(6);
        assertThat(frameVersionService.publish(user.getPublicId(), frameId).versionNo()).isEqualTo(7);
        assertThat(frameVersionService.list(user.getPublicId(), frameId)).extracting(FrameVersionResponse::versionNo)
                .containsExactly(7, 6, 5);
    }

    @Test
    @DisplayName("공간이 비어 있는 옛 개인 프레임은 발행하는 사람의 개인 공간 자산으로 편입한다")
    void legacyFrameWithoutWorkspaceAdoptsIntoPersonalWorkspace() {
        Images.stubStored(fileStorageService, Images.png());
        Long frameId = frameService.createFrame(user.getPublicId(), new FrameCreateRequest(
                "옛 프레임", null, root + "frames/p.png", FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null,
                List.of(component(ComponentType.PHOTO, root + "components/legacy.png", 1, null, null, null)))).frameId();
        ReflectionTestUtils.setField(frameRepository.findById(frameId).orElseThrow(), "workspaceId", null);

        frameVersionService.publish(user.getPublicId(), frameId);

        Asset adopted = assetRepository.findByS3Key(root + "components/legacy.png").orElseThrow();
        assertThat(adopted.getWorkspaceId()).isEqualTo(workspaceService.personalWorkspaceOf(user.getId()).getId());
        assertThat(adopted.getUploadedByUserId()).isEqualTo(user.getId());
        assertThat(adopted.getPurpose()).isEqualTo(AssetPurpose.FRAME_ASSET);
        assertThat(adopted.isVerified()).isTrue();
    }

    @Test
    @DisplayName("시스템 발행·목록은 시스템 프레임만 — 사용자 프레임이면 FRAME-001, 없는 프레임의 발행은 GEN-031")
    void systemGateRejectsUserFrames() {
        Long userFrameId = frameService.createFrame(user.getPublicId(), FrameFixtures.classic("내 것", root + "frames/p.png")).frameId();

        assertCode(() -> frameVersionService.publishSystem(user.getPublicId(), userFrameId), FrameErrorCode.SYSTEM_FRAME_NOT_FOUND);
        assertCode(() -> frameVersionService.listSystem(userFrameId), FrameErrorCode.SYSTEM_FRAME_NOT_FOUND);
        assertCode(() -> frameVersionService.listSystem(Long.MAX_VALUE), FrameErrorCode.SYSTEM_FRAME_NOT_FOUND);
        assertCode(() -> frameVersionService.publishSystem(user.getPublicId(), Long.MAX_VALUE), GlobalErrorCode.NOT_FOUND);
        assertThat(frameVersionRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("관리자 회수·해제: 없는 발행본도, 프레임이 사라진 발행본도 GEN-031")
    void adminRevokeOfMissingVersionOrFrame() {
        FrameVersion orphan = frameVersionRepository.saveAndFlush(
                FrameVersion.publish(Long.MAX_VALUE, 1, FrameType.CLASSIC, "{}", user.getId()));

        assertCode(() -> frameVersionService.revokeByAdmin(user.getPublicId(), Long.MAX_VALUE, "사유"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> frameVersionService.revokeByAdmin(user.getPublicId(), orphan.getId(), "사유"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> frameVersionService.restoreByAdmin(user.getPublicId(), orphan.getId()), GlobalErrorCode.NOT_FOUND);
        assertThat(frameVersionRepository.findById(orphan.getId()).orElseThrow().revoked()).isFalse();
    }

    @Test
    @DisplayName("고르기 목록: 시스템 프레임도 공간 프레임도 없으면 빈 목록")
    void pickableIsEmptyWithoutFrames() {
        frameRepository.deleteAll(frameRepository.findAllWithComponentsBySystem());
        frameRepository.flush();
        String workspace = workspaceService.createOrganization(user.getPublicId(), "빈 공간").workspaceId();

        assertThat(frameVersionService.pickable(user.getPublicId(), workspace)).isEmpty();
    }

    @Test
    @DisplayName("발행도 합성 상한을 다시 본다 — 저장 뒤 그 key 가 큰 자산으로 판명되면 FRAME-004 이고 발행본이 생기지 않는다")
    void publishRechecksComposableLimits() {
        String bigKey = root + "components/big.png";
        FrameResponse frame = frameService.createFrame(user.getPublicId(), new FrameCreateRequest(
                "큰 스티커", null, root + "frames/p.png", FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null,
                List.of(component(ComponentType.STICKER, bigKey, 1, null, null, null))));
        // 저장할 때는 자산 행이 없어 크기를 몰랐다 — 그 뒤 2억 픽셀짜리로 등록됐다(상한 1.5억)
        Asset big = Asset.pendingUpload(Asset.newPublicId(), workspaceService.personalWorkspaceOf(user.getId()).getId(),
                AssetPurpose.FRAME_ASSET, bigKey, "image/png", 1L, user.getId());
        big.verify(1L, 20_000, 10_000, LocalDateTime.of(2026, 10, 26, 10, 0));
        assetRepository.save(big);

        assertCode(() -> frameVersionService.publish(user.getPublicId(), frame.frameId()), FrameErrorCode.SPEC_TOO_LARGE);

        assertThat(frameVersionRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("개인 프레임 발행은 예전 key 를 편입하기 전에 발행자 폴더의 것인지 다시 본다 — 남의 폴더 key 가 들어 있으면 403 이고 자산도 발행본도 생기지 않는다")
    void adoptionRequiresPublishersOwnKey() {
        User other = userRepository.save(User.localUser("other-publisher@harucut.com", "encoded", "남"));
        String othersKey = S3Keys.userRoot(other.getPublicId()) + "components/secret.png";
        // 저장 검사를 거치지 않고 들어온 행(소유권 검사가 생기기 전의 프레임)
        Frame legacy = Frame.owned(user, "옛 프레임", "설명", root + "frames/p.png", FrameType.CLASSIC,
                new BackgroundAttributes.Color("#FFFFFF"));
        legacy.addComponent(FrameComponent.builder().type(ComponentType.STICKER).source(othersKey)
                .x(0.0).y(0.0).width(10.0).height(10.0).scale(1.0).rotation(0.0).zIndex(1).build());
        Long frameId = frameRepository.saveAndFlush(legacy).getId();

        assertCode(() -> frameVersionService.publish(user.getPublicId(), frameId), GlobalErrorCode.FORBIDDEN);

        then(fileStorageService).should(never()).head(othersKey);
        assertThat(assetRepository.findByS3Key(othersKey)).isEmpty();
        assertThat(frameVersionRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("자유 칸 발행본의 slots 는 고정 레이아웃이 아니라 각 칸의 회전 전 사각형이다")
    void freeCellSlotsFollowCells() {
        PhotoCell.Shape rect = new PhotoCell.Shape(PhotoCell.ShapeType.RECT, null, null);
        FrameResponse frame = frameService.createFrame(user.getPublicId(), new FrameCreateRequest(
                "자유 칸", null, root + "frames/p.png", FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null, List.of(), null, null,
                List.of(new PhotoCell(100, 100, 800, 600, 0, rect, 1), new PhotoCell(1000, 100, 900, 700, 10, rect, 0),
                        new PhotoCell(100, 3000, 500, 500, 0, rect, 3), new PhotoCell(700, 3000, 1200, 2900, 0, rect, 2))));

        FrameSpecV2 spec = frameVersionService.publish(user.getPublicId(), frame.frameId()).spec();

        assertThat(spec.layout().slots()).containsExactly(
                new FrameSpecV2.Slot("s1", 100, 100, 800, 600), new FrameSpecV2.Slot("s2", 1000, 100, 900, 700),
                new FrameSpecV2.Slot("s3", 100, 3000, 500, 500), new FrameSpecV2.Slot("s4", 700, 3000, 1200, 2900));
        assertThat(spec.layout().cells()).extracting(FrameSpecV2.Cell::slotId).containsExactly("s1", "s2", "s3", "s4");
        assertThat(spec.slotBindings()).extracting(FrameSpecV2.SlotBinding::slotId, FrameSpecV2.SlotBinding::sourceIndex)
                .containsExactly(tuple("s1", 1), tuple("s2", 0), tuple("s3", 3), tuple("s4", 2));
    }

    private FrameResponse createFrameWithAssets() {
        return frameService.createFrame(user.getPublicId(), new FrameCreateRequest(
                "자산 프레임", null, root + "frames/p.png", FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Image(background.getS3Key(), 0.8, null, background.getPublicId(), null, null, null, null),
                null,
                List.of(component(ComponentType.STICKER, sticker.getS3Key(), 2, Map.of("opacity", 0.5), sticker.getPublicId(), null),
                        component(ComponentType.TEXT, "우리 결혼해요", 1, null, null, text.getPublicId()))));
    }

    private static FrameCreateRequest.ComponentRequest component(ComponentType type, String source, int zIndex,
                                                                 Map<String, Object> style, String assetId,
                                                                 String renderedAssetId) {
        return new FrameCreateRequest.ComponentRequest(null, type, source, null,
                10.0, 20.0, 100.0, 50.0, 2.0, 15.0, zIndex, style, assetId, renderedAssetId, null);
    }

    private Asset verified(AssetPurpose purpose, String key) {
        Asset asset = Asset.pendingUpload(Asset.newPublicId(), workspaceService.personalWorkspaceOf(user.getId()).getId(),
                purpose, key, "image/png", 1L, user.getId());
        asset.verify(1L, 64, 64, LocalDateTime.of(2026, 10, 26, 10, 0));
        return assetRepository.save(asset);
    }
}
