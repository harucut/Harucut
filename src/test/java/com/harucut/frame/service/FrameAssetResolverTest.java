package com.harucut.frame.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.workspace.service.WorkspaceService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.assertj.core.api.ThrowableAssert;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("FrameAssetResolver — 프레임이 쓸 수 있는 자산인가 (FRAME-005)")
class FrameAssetResolverTest {

    private static final Long OWNER = 1L;

    @Mock
    private AssetRepository assetRepository;

    @Mock
    private WorkspaceService workspaceService;

    @Mock
    private ComposeJobRepository composeJobRepository;

    @InjectMocks
    private FrameAssetResolver resolver;

    @Test
    @DisplayName("내가 올린 VERIFIED·같은 용도 자산은 통과한다")
    void ownVerifiedAsset() {
        Asset asset = asset(AssetPurpose.FRAME_ASSET, OWNER, true);
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset));

        assertThat(resolver.require("As1", AssetPurpose.FRAME_ASSET, OWNER)).isSameAs(asset);
    }

    @Test
    @DisplayName("같은 공간 멤버가 올린 자산도 통과한다")
    void workspaceMemberAsset() {
        Asset asset = asset(AssetPurpose.FRAME_ASSET, 2L, true);
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset));
        given(workspaceService.isMember(10L, OWNER)).willReturn(true);

        assertThat(resolver.require("As1", AssetPurpose.FRAME_ASSET, OWNER)).isSameAs(asset);
    }

    @Test
    @DisplayName("남의 공간 자산은 FRAME-005")
    void foreignAsset() {
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, 2L, true)));
        given(workspaceService.isMember(10L, OWNER)).willReturn(false);

        assertNotUsable(() -> resolver.require("As1", AssetPurpose.FRAME_ASSET, OWNER));
    }

    @Test
    @DisplayName("미검증 자산은 FRAME-005")
    void unverifiedAsset() {
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, OWNER, false)));

        assertNotUsable(() -> resolver.require("As1", AssetPurpose.FRAME_ASSET, OWNER));
    }

    @Test
    @DisplayName("용도가 다르면 FRAME-005 — FRAME_ASSET 을 TEXT_RENDER 자리에")
    void purposeMismatch() {
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, OWNER, true)));

        assertNotUsable(() -> resolver.require("As1", AssetPurpose.TEXT_RENDER, OWNER));
    }

    @Test
    @DisplayName("없는 자산은 FRAME-005")
    void unknownAsset() {
        given(assetRepository.findByPublicId("Nope")).willReturn(Optional.empty());

        assertNotUsable(() -> resolver.require("Nope", AssetPurpose.FRAME_ASSET, OWNER));
    }

    @Test
    @DisplayName("시스템 프레임(owner null)은 공간 검사를 건너뛰고 검증·용도만 본다")
    void systemFrameSkipsOwnership() {
        Asset asset = asset(AssetPurpose.FRAME_ASSET, 2L, true);
        given(assetRepository.findByPublicId("As1")).willReturn(Optional.of(asset));

        assertThat(resolver.require("As1", AssetPurpose.FRAME_ASSET, null)).isSameAs(asset);
    }

    @Test
    @DisplayName("key 로 찾은 자산이 없으면 empty — 예전 업로드 경로는 기존 검사에 맡긴다")
    void legacyKeyHasNoAsset() {
        given(assetRepository.findByS3Key("uploads/legacy.png")).willReturn(Optional.empty());

        assertThat(resolver.findByKey("uploads/legacy.png", AssetPurpose.TEXT_RENDER, OWNER)).isEmpty();
    }

    @Test
    @DisplayName("key 로 찾은 자산이 있으면 그 자산을 돌려준다 — 자산으로 받은 것과 같은 검사를 지난 것만")
    void keyBackedAsset() {
        Asset asset = asset(AssetPurpose.TEXT_RENDER, OWNER, true);
        given(assetRepository.findByS3Key("uploads/a.png")).willReturn(Optional.of(asset));

        assertThat(resolver.findByKey("uploads/a.png", AssetPurpose.TEXT_RENDER, OWNER)).containsSame(asset);
    }

    @Test
    @DisplayName("key 로 찾은 자산이 미검증·용도 불일치·남의 것이면 FRAME-005 — key 문자열로 보내도 우회되지 않는다")
    void keyBackedAssetIsCheckedToo() {
        given(assetRepository.findByS3Key("uploads/pending.png"))
                .willReturn(Optional.of(asset(AssetPurpose.TEXT_RENDER, OWNER, false)));
        given(assetRepository.findByS3Key("uploads/frame.png"))
                .willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, OWNER, true)));
        given(assetRepository.findByS3Key("uploads/others.png"))
                .willReturn(Optional.of(asset(AssetPurpose.TEXT_RENDER, 2L, true)));
        given(workspaceService.isMember(10L, OWNER)).willReturn(false);

        assertNotUsable(() -> resolver.findByKey("uploads/pending.png", AssetPurpose.TEXT_RENDER, OWNER));
        assertNotUsable(() -> resolver.findByKey("uploads/frame.png", AssetPurpose.TEXT_RENDER, OWNER));
        assertNotUsable(() -> resolver.findByKey("uploads/others.png", AssetPurpose.TEXT_RENDER, OWNER));
    }

    @Test
    @DisplayName("초안용: 용도는 묻지 않고 검증·소유만 본다 — 없는·미검증·남의 자산은 FRAME-005")
    void requireForDraft() {
        Asset text = asset(AssetPurpose.TEXT_RENDER, OWNER, true);
        given(assetRepository.findByPublicId("Text")).willReturn(Optional.of(text));
        given(assetRepository.findByPublicId("Pending")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, OWNER, false)));
        given(assetRepository.findByPublicId("Others")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, 2L, true)));
        given(assetRepository.findByPublicId("Nope")).willReturn(Optional.empty());
        given(workspaceService.isMember(10L, OWNER)).willReturn(false);

        assertThat(resolver.requireForDraft("Text", OWNER)).isSameAs(text);
        assertNotUsable(() -> resolver.requireForDraft("Pending", OWNER));
        assertNotUsable(() -> resolver.requireForDraft("Others", OWNER));
        assertNotUsable(() -> resolver.requireForDraft("Nope", OWNER));
    }

    @Test
    @DisplayName("자산 행이 있는 key: 저장소가 준 것만 집합으로")
    void assetBackedKeys() {
        List<String> keys = List.of("uploads/a.png", "uploads/b.png");
        given(assetRepository.findExistingKeys(keys)).willReturn(List.of("uploads/b.png"));

        assertThat(resolver.assetBackedKeys(keys)).containsExactly("uploads/b.png");
    }

    @Test
    @DisplayName("픽셀 합: key 가 없으면 저장소에 묻지 않고 0, 있으면 저장소의 합")
    void totalPixels() {
        List<String> keys = List.of("uploads/a.png");
        given(assetRepository.sumPixelsByKeys(keys)).willReturn(4096L);

        assertThat(resolver.totalPixels(keys)).isEqualTo(4096L);
        assertThat(resolver.totalPixels(List.of())).isZero();
        then(assetRepository).should(never()).sumPixelsByKeys(List.of());
    }

    @Test
    @DisplayName("끝나지 않은 합성이 쓰는 key: 스냅샷에 그 key 가 들어 있는 작업이 하나라도 있는 것만")
    void keysUsedByPendingJobs() {
        given(composeJobRepository.countPendingWithSpecLike("%uploads/in-use.png%")).willReturn(1L);
        given(composeJobRepository.countPendingWithSpecLike("%uploads/free.png%")).willReturn(0L);

        assertThat(resolver.keysUsedByPendingJobs(List.of("uploads/in-use.png", "uploads/free.png")))
                .containsExactly("uploads/in-use.png");
    }

    @Test
    @DisplayName("공간 자산인가: 그 공간의 검증된 자산 key 만 — 공간이 없거나, 자산이 없거나, 미검증이거나, 다른 공간이면 아니다")
    void isWorkspaceAsset() {
        given(assetRepository.findByS3Key("uploads/verified.png")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, 2L, true)));
        given(assetRepository.findByS3Key("uploads/pending.png")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, 2L, false)));
        given(assetRepository.findByS3Key("uploads/none.png")).willReturn(Optional.empty());

        assertThat(resolver.isWorkspaceAsset("uploads/verified.png", 10L)).isTrue();
        assertThat(resolver.isWorkspaceAsset("uploads/verified.png", 11L)).isFalse();
        assertThat(resolver.isWorkspaceAsset("uploads/pending.png", 10L)).isFalse();
        assertThat(resolver.isWorkspaceAsset("uploads/none.png", 10L)).isFalse();
        assertThat(resolver.isWorkspaceAsset("uploads/verified.png", null)).isFalse();
    }

    @Test
    @DisplayName("응답 조립용: 내부 id → public id. id 가 없으면 저장소에 묻지 않는다")
    void publicIds() {
        Asset asset = asset(AssetPurpose.FRAME_ASSET, OWNER, true);
        ReflectionTestUtils.setField(asset, "id", 7L);
        given(assetRepository.findAllById(Set.of(7L))).willReturn(List.of(asset));

        assertThat(resolver.publicIds(Set.of(7L))).isEqualTo(Map.of(7L, "As1"));
        assertThat(resolver.publicIds(Set.of())).isEmpty();
        then(assetRepository).should(never()).findAllById(Set.of());
    }

    @Test
    @DisplayName("응답 조립용: 공간 내부 id → public id 는 공간 서비스에 묻는다")
    void workspacePublicId() {
        given(workspaceService.publicIdOf(10L)).willReturn("Ws1aB2cD3eF4");

        assertThat(resolver.workspacePublicId(10L)).isEqualTo("Ws1aB2cD3eF4");
    }

    private static Asset asset(AssetPurpose purpose, Long uploadedBy, boolean verified) {
        Asset asset = Asset.pendingUpload("As1", 10L, purpose, "uploads/a.png", "image/png", 1L, uploadedBy);
        if (verified) {
            asset.verify(1L, 1, 1, LocalDateTime.of(2026, 10, 26, 10, 0));
        }
        return asset;
    }

    private static void assertNotUsable(ThrowableAssert.ThrowingCallable call) {
        assertCode(call, FrameErrorCode.ASSET_NOT_USABLE);
    }
}
