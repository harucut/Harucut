package com.harucut.participant;

import com.harucut.support.EventSetup;
import com.harucut.support.UploadStubs;
import com.harucut.support.ParticipantClient;
import static com.harucut.support.Images.png;
import com.harucut.support.EventFixtures;
import static com.harucut.support.ApiAssertions.assertCode;
import static com.harucut.support.ApiAssertions.body;
import static com.harucut.support.ApiAssertions.data;
import com.harucut.config.RateLimiter;
import com.harucut.event.service.EventService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * 공간 OWNER 가 전부 정지되면 그 공간의 행사는 새 참여를 받지 않는다(docs/decisions.md 2026-11-03).
 * 새 세션·회차·합성은 409 EVENT-006, 공개 조회·운영자 화면의 captureOpen 은 false, 이미 받은 결과 토큰은 그대로 열린다. 해제하면 바로 풀린다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@DisplayName("정지 → 참여 중지 — 통합")
class ParticipationSuspensionIntegrationTest {

    private static final String PARTICIPANT = ParticipantClient.TOKEN_HEADER;

    @Autowired private EventSetup eventSetup;
    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EventService eventService;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceMembershipRepository membershipRepository;
    @Autowired private EntityManager entityManager;

    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    private User owner;
    private Long workspaceId;
    private String eventId;
    private String slug;
    private Long frameVersionId;
    private byte[] png;
    private ParticipantClient participant;

    @BeforeEach
    void liveEvent() throws IOException {
        png = png();
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        UploadStubs.participantUploads(fileStorageService, png);
        participant = new ParticipantClient(mvc, objectMapper, png.length);

        owner = userRepository.save(User.localUser("owner@harucut.com", "encoded", "주최자"));
        EventSetup.Org org = eventSetup.organization(owner, "웨딩팀");
        workspaceId = org.id();
        frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        slug = "susp-" + UUID.randomUUID().toString().substring(0, 8);
        eventId = eventSetup.publishedEvent(owner, org.workspaceId(), EventFixtures.settings("민지 ♥ 준호", slug),
                EventSetup.with(EventFixtures.publishable(frameVersionId, "photo", "사진 동의", "본문"), "byodEnabled", true)).eventId();
    }

    @Test
    @DisplayName("유일한 OWNER 가 정지되면 새 세션·회차·합성이 EVENT-006, captureOpen 은 false — 결과 토큰은 열리고, 해제하면 바로 풀린다")
    void suspendsWhileAllOwnersBlocked() {
        assertThat(publicEvent().path("captureOpen").asBoolean()).isTrue();
        String guest = session();
        String composedRun = startRun(guest);
        String resultToken = compose(guest, composedRun, uploadFour(guest, composedRun));
        // 정지 전에 입력까지 올려 둔 회차 — 합성 접수만 남았다
        String preparedRun = startRun(guest);
        List<String> prepared = uploadFour(guest, preparedRun);

        // 참가 흐름의 벌크 UPDATE(clearAutomatically)가 컨텍스트를 비웠다 — 위의 owner 는 분리됐으니 다시 읽어서 정지한다
        userRepository.findById(owner.getId()).orElseThrow().block(LocalDateTime.now());
        entityManager.flush();

        assertThat(publicEvent().path("captureOpen").asBoolean()).isFalse();
        assertCode(requestSession(), 409, "EVENT-006");
        assertCode(mvc.post().uri("/api/participant/events/{id}/capture-runs", eventId).header(PARTICIPANT, guest).exchange(),
                409, "EVENT-006");
        assertCode(post("/api/participant/events/" + eventId + "/compose-jobs", guest, Map.of("captureRunId", preparedRun,
                "frameVersionId", frameVersionId, "sourceAssetIds", prepared, "idempotencyKey", "k-" + preparedRun)), 409, "EVENT-006");
        // 이미 찍은 사람의 결과 링크는 그대로 열린다
        assertThat(mvc.get().uri("/api/public/results").header("Authorization", "Bearer " + resultToken).exchange()).hasStatus(200);
        // 운영자 화면도 같은 값 — ADMIN 은 OWNER 가 아니라 공간을 열어 두지 못한다
        User admin = userRepository.save(User.localUser("admin@harucut.com", "encoded", "관리자"));
        membershipRepository.save(WorkspaceMembership.member(workspaceId, admin.getId(), WorkspaceRole.ADMIN));
        assertThat(eventService.get(admin.getPublicId(), eventId).captureOpen()).isFalse();

        userRepository.findById(owner.getId()).orElseThrow().unblock();
        entityManager.flush();

        assertThat(publicEvent().path("captureOpen").asBoolean()).isTrue();
        assertThat(requestSession()).hasStatus(201);
        assertThat(eventService.get(admin.getPublicId(), eventId).captureOpen()).isTrue();
    }

    @Test
    @DisplayName("OWNER 가 둘이면 하나가 정지돼도 참여는 계속된다")
    void keepsRunningWhileAnotherOwnerIsActive() {
        User second = userRepository.save(User.localUser("second@harucut.com", "encoded", "공동 소유자"));
        membershipRepository.save(WorkspaceMembership.owner(workspaceId, second.getId()));

        owner.block(LocalDateTime.now());
        entityManager.flush();

        assertThat(publicEvent().path("captureOpen").asBoolean()).isTrue();
        assertThat(requestSession()).hasStatus(201);
        assertThat(eventService.get(second.getPublicId(), eventId).captureOpen()).isTrue();
    }

    // ── helpers ──────────────────────────────

    private JsonNode publicEvent() {
        return data(mvc.get().uri("/api/public/events/{slug}", slug).exchange(), 200);
    }

    private MvcTestResult requestSession() {
        return participant.requestByodSession(slug);
    }

    private String session() {
        return participant.activeByodSession(slug, eventId, "photo");
    }

    private String startRun(String guest) {
        return participant.startRun(guest, eventId);
    }

    private List<String> uploadFour(String guest, String runId) {
        return participant.uploadFour(guest, eventId, runId);
    }

    private String compose(String guest, String runId, List<String> assetIds) {
        return data(post("/api/participant/events/" + eventId + "/compose-jobs", guest, Map.of("captureRunId", runId,
                "frameVersionId", frameVersionId, "sourceAssetIds", assetIds, "idempotencyKey", "k-" + runId)), 202)
                .path("resultToken").asString();
    }

    private MvcTestResult post(String uri, String token, Object body) {
        return participant.post(uri, token, body);
    }
}
