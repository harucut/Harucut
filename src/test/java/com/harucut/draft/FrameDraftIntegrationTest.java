package com.harucut.draft;

import com.harucut.support.FrameFixtures;
import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.draft.dto.DraftCreateRequest;
import com.harucut.draft.dto.DraftResponse;
import com.harucut.draft.dto.DraftUpdateRequest;
import com.harucut.draft.entity.FrameDraft;
import com.harucut.draft.exception.DraftErrorCode;
import com.harucut.draft.repository.FrameDraftAssetRepository;
import com.harucut.draft.repository.FrameDraftRepository;
import com.harucut.draft.service.FrameDraftService;
import com.harucut.frame.dto.FrameResponse;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.frame.service.FrameService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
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
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * 서버 초안의 실제 JPA 경로 — 조건부 UPDATE(revision), 자산 참조 교체, 프레임 삭제 시 초안 정리.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("서버 초안 — 통합")
class FrameDraftIntegrationTest {

    @Autowired private FrameDraftService frameDraftService;
    @Autowired private com.harucut.draft.service.FrameDraftCleaner frameDraftCleaner;
    @Autowired private FrameDraftRepository frameDraftRepository;
    @Autowired private FrameDraftAssetRepository frameDraftAssetRepository;
    @Autowired private FrameService frameService;
    @Autowired private AssetRepository assetRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceService workspaceService;
    @Autowired private ObjectMapper objectMapper;

    // 프레임 응답이 presign 을 부른다 — 자격증명 없는 테스트 환경이라 가짜로 둔다
    @MockitoBean
    private FileStorageService fileStorageService;

    private User user;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.localUser("drafter@harucut.com", "encoded", "초안러"));
    }

    @Test
    @DisplayName("만들고(rev 1) → 저장(rev 2) → 옛 revision 저장은 409 DRAFT-001 + 서버 revision")
    void revisionFlow() {
        DraftResponse created = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("v1"), null));
        assertThat(created.revision()).isEqualTo(1);

        DraftResponse saved = frameDraftService.update(user.getPublicId(), created.draftId(),
                new DraftUpdateRequest(1, doc("v2"), null));
        assertThat(saved.revision()).isEqualTo(2);
        assertThat(frameDraftService.get(user.getPublicId(), created.draftId()).document().get("title").asString())
                .isEqualTo("v2");

        assertThatThrownBy(() -> frameDraftService.update(user.getPublicId(), created.draftId(),
                new DraftUpdateRequest(1, doc("stale"), null)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(DraftErrorCode.REVISION_CONFLICT);
                    assertThat(((Map<?, ?>) e.getData()).get("revision")).isEqualTo(2);
                });
    }

    @Test
    @DisplayName("assetIds 는 저장할 때마다 통째로 바뀌고, 남의 자산이면 FRAME-005")
    void assetReferences() {
        Asset mine = verifiedAsset(user, "uploads/a.png");
        Asset other = verifiedAsset(userRepository.save(User.localUser("o@harucut.com", "e", "o")), "uploads/b.png");

        DraftResponse created = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("v1"), List.of(mine.getPublicId())));
        assertThat(frameDraftAssetRepository.findAll()).extracting(r -> r.getAssetId()).containsExactly(mine.getId());

        frameDraftService.update(user.getPublicId(), created.draftId(), new DraftUpdateRequest(1, doc("v2"), List.of()));
        assertThat(frameDraftAssetRepository.findAll()).isEmpty();

        assertThatThrownBy(() -> frameDraftService.update(user.getPublicId(), created.draftId(),
                new DraftUpdateRequest(2, doc("v3"), List.of(other.getPublicId()))))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(FrameErrorCode.ASSET_NOT_USABLE);
    }

    @Test
    @DisplayName("frameId 로 거르고, 프레임을 지우면 그 초안도 지워진다")
    void frameScopedDrafts() {
        String root = S3Keys.userRoot(user.getPublicId());
        FrameResponse frame = frameService.createFrame(user.getPublicId(), FrameFixtures.classic("f", root + "frames/p.png"));
        frameDraftService.create(user.getPublicId(), new DraftCreateRequest(frame.frameId(), null, doc("edit"), null));
        frameDraftService.create(user.getPublicId(), new DraftCreateRequest(null, null, doc("new"), null));

        assertThat(frameDraftService.list(user.getPublicId(), String.valueOf(frame.frameId()), null)).hasSize(1);
        assertThat(frameDraftService.list(user.getPublicId(), "new", null)).hasSize(1);
        assertThat(frameDraftService.list(user.getPublicId(), null, null)).hasSize(2);

        frameService.deleteFrame(user.getPublicId(), frame.frameId());

        assertThat(frameDraftRepository.findAll()).hasSize(1);
    }

    @Test
    @DisplayName("공간을 주면 그 공간 초안만, 생략하면 개인 공간 초안만 — 개인·조직 편집기가 서로의 새 프레임 초안을 복구하지 않는다(R5 L258). 내 공간이 아니면 막힌다")
    void workspaceScopedDrafts() {
        String team = workspaceService.createOrganization(user.getPublicId(), "팀").workspaceId();
        String teamDraft = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(null, team, doc("org"), null)).draftId();
        String personalDraft = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(null, null, doc("personal"), null)).draftId();

        assertThat(frameDraftService.list(user.getPublicId(), "new", team)).extracting(DraftResponse::draftId).containsExactly(teamDraft);
        assertThat(frameDraftService.list(user.getPublicId(), "new", null)).extracting(DraftResponse::draftId).containsExactly(personalDraft);
        assertThat(frameDraftService.list(user.getPublicId(), null, team)).extracting(DraftResponse::draftId).containsExactly(teamDraft);
        assertThat(frameDraftService.list(user.getPublicId(), null, null)).extracting(DraftResponse::draftId).containsExactly(personalDraft);

        User stranger = userRepository.save(User.localUser("stranger-draft@harucut.com", "e", "남"));
        // 멤버가 아닌 공간은 있는지도 알려주지 않는다 — 목록도 만들기도 404
        assertCode(() -> frameDraftService.list(stranger.getPublicId(), "new", team), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> frameDraftService.create(stranger.getPublicId(), new DraftCreateRequest(null, team, doc("x"), null)),
                GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("프레임의 초안은 그 프레임의 공간에 둔다 — 공간을 빼거나 다른 공간을 보내도 같다. 개인 프레임은 개인 공간")
    void frameDraftFollowsItsFrame() {
        String team = workspaceService.createOrganization(user.getPublicId(), "팀").workspaceId();
        String other = workspaceService.createOrganization(user.getPublicId(), "다른 팀").workspaceId();
        String root = S3Keys.userRoot(user.getPublicId());
        Long teamFrame = frameService.createFrame(user.getPublicId(), FrameFixtures.classic("t", root + "frames/t.png", team)).frameId();
        Long myFrame = frameService.createFrame(user.getPublicId(), FrameFixtures.classic("m", root + "frames/m.png")).frameId();

        String omitted = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(teamFrame, null, doc("1"), null)).draftId();
        String mismatched = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(teamFrame, other, doc("2"), null)).draftId();
        String matched = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(teamFrame, team, doc("3"), null)).draftId();
        String personal = frameDraftService.create(user.getPublicId(), new DraftCreateRequest(myFrame, null, doc("4"), null)).draftId();

        assertThat(frameDraftService.list(user.getPublicId(), String.valueOf(teamFrame), team)).extracting(DraftResponse::draftId)
                .containsExactlyInAnyOrder(omitted, mismatched, matched);
        assertThat(frameDraftService.list(user.getPublicId(), null, other)).isEmpty();
        assertThat(frameDraftService.list(user.getPublicId(), null, null)).extracting(DraftResponse::draftId).containsExactly(personal);
    }

    @Test
    @DisplayName("남의 초안은 404 다")
    void othersDraftHidden() {
        DraftResponse created = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("v1"), null));
        User other = userRepository.save(User.localUser("x@harucut.com", "e", "x"));

        assertThatThrownBy(() -> frameDraftService.get(other.getPublicId(), created.draftId()))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("256KB 를 넘는 문서는 413 DRAFT-002")
    void documentTooLarge() {
        JsonNode huge = objectMapper.valueToTree(Map.of("blob", "x".repeat(262_145)));

        assertThatThrownBy(() -> frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, huge, null)))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(DraftErrorCode.DOCUMENT_TOO_LARGE);
    }

    @Test
    @DisplayName("지우면 그 초안과 자산 참조만 사라진다 — 다른 초안은 그대로, 남의 초안·이미 지운 초안은 404")
    void deleteDraft() {
        Asset mine = verifiedAsset(user, "uploads/a.png");
        DraftResponse target = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("지울 것"), List.of(mine.getPublicId())));
        DraftResponse kept = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("남길 것"), List.of(mine.getPublicId())));
        User other = userRepository.save(User.localUser("x@harucut.com", "e", "x"));

        assertCode(() -> frameDraftService.delete(other.getPublicId(), target.draftId()), GlobalErrorCode.NOT_FOUND);
        assertThat(frameDraftRepository.findAll()).hasSize(2);

        frameDraftService.delete(user.getPublicId(), target.draftId());

        assertThat(frameDraftRepository.findAll()).extracting(FrameDraft::getPublicId).containsExactly(kept.draftId());
        Long keptId = frameDraftRepository.findAll().get(0).getId();
        assertThat(frameDraftAssetRepository.findAll()).extracting(r -> r.getFrameDraftId()).containsExactly(keptId);
        assertThat(assetRepository.findById(mine.getId())).isPresent();   // 자산은 정리 배치 몫
        assertCode(() -> frameDraftService.get(user.getPublicId(), target.draftId()), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> frameDraftService.delete(user.getPublicId(), target.draftId()), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("frameId 필터가 숫자도 new 도 아니면 400 GEN-005")
    void frameIdFilterMustBeNumberOrNew() {
        assertCode(() -> frameDraftService.list(user.getPublicId(), "abc", null), GlobalErrorCode.TYPE_MISMATCH);
        assertCode(() -> frameDraftService.list(user.getPublicId(), "NEW", null), GlobalErrorCode.TYPE_MISMATCH);
    }

    @Test
    @DisplayName("기존 프레임의 초안은 그 프레임을 고칠 수 있어야 만든다 — 남의 프레임이면 404 이고 초안이 생기지 않는다. 같은 자산을 두 번 보내도 참조는 한 줄")
    void createForFrameNeedsEditAccess() {
        User other = userRepository.save(User.localUser("x@harucut.com", "e", "x"));
        FrameResponse others = frameService.createFrame(other.getPublicId(),
                FrameFixtures.classic("f", S3Keys.userRoot(other.getPublicId()) + "frames/p.png"));

        assertCode(() -> frameDraftService.create(user.getPublicId(), new DraftCreateRequest(others.frameId(), null, doc("x"), null)),
                GlobalErrorCode.NOT_FOUND);
        assertThat(frameDraftRepository.findAll()).isEmpty();

        Asset mine = verifiedAsset(user, "uploads/a.png");
        DraftResponse created = frameDraftService.create(user.getPublicId(),
                new DraftCreateRequest(null, null, doc("v1"), List.of(mine.getPublicId(), mine.getPublicId())));
        assertThat(frameDraftAssetRepository.findAll()).extracting(r -> r.getAssetId()).containsExactly(mine.getId());
        assertThat(created.document().get("title").asString()).isEqualTo("v1");
    }

    @Test
    @DisplayName("프레임 묶음이 비면 초안 정리는 아무것도 하지 않는다")
    void cleanerIgnoresEmptyFrames() {
        frameDraftService.create(user.getPublicId(), new DraftCreateRequest(null, null, doc("v1"), null));

        frameDraftCleaner.deleteForFrames(List.of());

        assertThat(frameDraftRepository.findAll()).hasSize(1);
    }

    private JsonNode doc(String title) {
        return objectMapper.valueToTree(Map.of("title", title, "layers", List.of()));
    }

    private Asset verifiedAsset(User owner, String key) {
        Long workspaceId = workspaceService.personalWorkspaceOf(owner.getId()).getId();
        Asset asset = Asset.pendingUpload(Asset.newPublicId(), workspaceId, AssetPurpose.FRAME_ASSET, key,
                "image/png", 1L, owner.getId());
        asset.verify(1L, 1, 1, LocalDateTime.of(2026, 10, 26, 10, 0));
        return assetRepository.save(asset);
    }
}
