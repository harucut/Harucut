package com.harucut.participant;

import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.RateLimiter;
import com.harucut.event.entity.Event;
import com.harucut.event.exception.EventErrorCode;
import com.harucut.event.repository.EventRepository;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.media.exception.MediaErrorCode;
import com.harucut.participant.dto.ParticipantDtos;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.entity.ParticipantSession;
import com.harucut.participant.enums.ParticipantChannel;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.participant.repository.CaptureRunRepository;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.participant.service.ParticipantComposeService;
import com.harucut.participant.service.ParticipantService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.support.ParticipantClient;
import com.harucut.support.UploadStubs;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.harucut.support.ApiAssertions.assertCode;
import static com.harucut.support.ApiAssertions.data;
import static com.harucut.support.Images.png;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/*
 * 참가 흐름의 거절 갈래 — 세션 발급·동의·회차·합성 입력의 규칙을 실제 행사 보안 체인 + 컨트롤러 + JPA 로 하나씩 고정한다.
 * 큰 흐름은 ParticipantFlowIntegrationTest. S3 와 빈도 제한만 가짜다(FreeTextIntegrationTest 와 같은 컨텍스트).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@DisplayName("행사 참가 — 거절 규칙")
class ParticipantRulesIntegrationTest {

    private static final String TOKEN_HEADER = ParticipantClient.TOKEN_HEADER;
    private static final String CONSENT = "photo-collection";

    @Autowired private EventSetup eventSetup;
    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private EventRepository eventRepository;
    @Autowired private ParticipantService participantService;
    @Autowired private ParticipantComposeService participantComposeService;
    @Autowired private ParticipantRepository participantRepository;
    @Autowired private ParticipantSessionRepository sessionRepository;
    @Autowired private com.harucut.event.service.EventService eventService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManager entityManager;

    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    private User operator;
    private String workspaceId;
    private String slug;
    private String eventId;
    private Long frameVersionId;
    private ParticipantClient participant;

    @BeforeEach
    void liveEvent() throws IOException {
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        byte[] png = png();
        UploadStubs.participantUploads(fileStorageService, png);
        participant = new ParticipantClient(mvc, objectMapper, png.length);

        operator = userRepository.save(User.localUser("rules-op@harucut.com", "encoded", "운영자"));
        workspaceId = eventSetup.organization(operator, "규칙팀").workspaceId();
        frameVersionId = eventSetup.publishedFrame(operator, workspaceId).frameVersionId();
        slug = "rules-" + UUID.randomUUID().toString().substring(0, 8);
        eventId = eventSetup.publishedEvent(operator, workspaceId, EventFixtures.settings("규칙 행사", slug),
                EventFixtures.publishable(frameVersionId, CONSENT, "사진 수집 동의", "본문")).eventId();
    }

    // ── 세션 ──────────────────────

    @Test
    @DisplayName("세션 발급: 같은 IP 의 요청이 분당 상한을 넘으면 429 GEN-061 — 참가자를 만들지 않는다")
    void sessionRateLimit() {
        given(rateLimiter.tryAcquire(eq("participant-session"), anyString(), eq(1000), eq(Duration.ofMinutes(1)))).willReturn(false);

        assertCode(participant.requestByodSession(slug), 429, "GEN-061");

        entityManager.flush();
        assertThat(count("participant")).isZero();
    }

    @Test
    @DisplayName("세션 발급: 개인 휴대폰 참가를 끈 행사는 403 EVENT-002, 부스를 끈 행사는 부스 세션이 403 EVENT-002 — 게시 전·없는 slug 는 404")
    void sessionChannelRules() {
        String boothOnlySlug = "booth-only-" + UUID.randomUUID().toString().substring(0, 8);
        String boothOnlyId = eventSetup.publishedEvent(operator, workspaceId, EventFixtures.settings("부스 전용", boothOnlySlug),
                EventSetup.with(EventSetup.with(EventFixtures.publishable(frameVersionId), "byodEnabled", false), "boothEnabled", true)).eventId();
        assertCode(participant.requestByodSession(boothOnlySlug), 403, "EVENT-002");
        Event boothOnly = eventRepository.findByPublicId(boothOnlyId).orElseThrow();
        assertThat(participantService.createBoothSession(boothOnly, 1L).status().name()).isEqualTo("RESTRICTED");

        // 이 행사는 부스를 켜지 않았다
        Event byodOnly = eventRepository.findByPublicId(eventId).orElseThrow();
        assertCode(() -> participantService.createBoothSession(byodOnly, 1L), EventErrorCode.CHANNEL_NOT_ALLOWED);

        String draftSlug = "draft-" + UUID.randomUUID().toString().substring(0, 8);
        eventService.create(operator.getPublicId(), workspaceId, EventFixtures.settings("초안", draftSlug));
        assertCode(participant.requestByodSession(draftSlug), 404, "GEN-031");
        assertCode(participant.requestByodSession("no-such-slug"), 404, "GEN-031");
    }

    @Test
    @DisplayName("세션 화면: 진행 중인 회차가 있으면 activeCaptureRun(회차 id·stateVersion·만료 시각)을 싣는다 — 시간이 지난 회차는 싣지 않는다")
    void sessionShowsActiveRun() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        assertThat(session(token).has("activeCaptureRun")).isFalse();

        String runId = participant.startRun(token, eventId);

        JsonNode run = session(token).path("activeCaptureRun");
        assertThat(run.path("captureRunId").asString()).isEqualTo(runId);
        assertThat(run.path("stateVersion").asInt()).isEqualTo(1);
        assertThat(OffsetDateTime.parse(run.path("expiresAt").asString())).isBetween(OffsetDateTime.now().plusMinutes(29), OffsetDateTime.now().plusMinutes(31));

        expireRun(runId);
        assertThat(session(token).has("activeCaptureRun")).isFalse();
    }

    // ── 동의 ──────────────────────

    @Test
    @DisplayName("동의: 행사에 없는 항목·옛 버전에 대한 동의는 400 GEN-002 이고 기록하지 않는다 — 필수 항목을 거부(DECLINED)하면 RESTRICTED 로 남고, 다시 동의하면 ACTIVE")
    void consentRules() {
        String token = data(participant.requestByodSession(slug), 201).path("participantToken").asString();
        String uri = "/api/participant/events/" + eventId + "/consents";

        assertCode(participant.post(uri, token, Map.of("items", List.of(Map.of("code", "marketing", "version", 1, "decision", "AGREED")))), 400, "GEN-002");
        assertCode(participant.post(uri, token, Map.of("items", List.of(Map.of("code", CONSENT, "version", 2, "decision", "AGREED")))), 400, "GEN-002");
        entityManager.flush();
        assertThat(count("participant_consent")).isZero();
        assertThat(session(token).path("status").asString()).isEqualTo("RESTRICTED");

        JsonNode refused = data(participant.post(uri, token, Map.of("items", List.of(Map.of("code", CONSENT, "version", 1, "decision", "DECLINED")))), 200);
        assertThat(refused.path("status").asString()).isEqualTo("RESTRICTED");
        assertThat(session(token).path("pendingConsents")).hasSize(1);
        assertCode(mvc.post().uri("/api/participant/events/{id}/capture-runs", eventId).header(TOKEN_HEADER, token).exchange(), 403, "PART-002");

        participant.agree(token, eventId, CONSENT);
        assertThat(session(token).path("status").asString()).isEqualTo("ACTIVE");
        assertThat(session(token).path("pendingConsents")).isEmpty();

        // 동의했다가 마음을 바꾸면(마지막 결정이 거부) 다시 제한된다
        data(participant.post(uri, token, Map.of("items", List.of(Map.of("code", CONSENT, "version", 1, "decision", "DECLINED")))), 200);
        assertThat(session(token).path("status").asString()).isEqualTo("RESTRICTED");
        entityManager.flush();
        assertThat(count("participant_consent")).isEqualTo(3);
    }

    @Test
    @DisplayName("동의: 선택 항목은 동의하지 않아도 막지 않는다 — 재게시로 필수 항목의 문구 버전이 오르면 옛 버전 동의는 무효라 다시 제한되고, 새 버전에 동의하면 풀린다")
    void optionalItemsAndVersionBump() {
        String optionalSlug = "consent-" + UUID.randomUUID().toString().substring(0, 8);
        java.util.function.IntFunction<Map<String, Object>> consents = requiredVersion -> Map.of("consentItems", List.of(
                Map.of("code", CONSENT, "version", requiredVersion, "title", "사진 수집 동의", "required", true, "body", "본문 v" + requiredVersion),
                Map.of("code", "marketing", "version", 1, "title", "홍보 활용", "required", false, "body", "선택")));
        Map<String, Object> patch = new java.util.HashMap<>(EventFixtures.publishable(frameVersionId));
        patch.putAll(consents.apply(1));
        var event = eventSetup.publishedEvent(operator, workspaceId, EventFixtures.settings("선택 동의 행사", optionalSlug), patch);
        String optionalEventId = event.eventId();
        String token = data(participant.requestByodSession(optionalSlug), 201).path("participantToken").asString();
        String uri = "/api/participant/events/" + optionalEventId + "/consents";

        // 선택 항목만 동의해서는 풀리지 않는다
        assertThat(data(participant.post(uri, token, Map.of("items", List.of(Map.of("code", "marketing", "version", 1, "decision", "AGREED")))), 200)
                .path("status").asString()).isEqualTo("RESTRICTED");
        // 필수 항목에 동의하면 선택 항목을 거부해도 ACTIVE
        assertThat(data(participant.post(uri, token, Map.of("items", List.of(
                Map.of("code", CONSENT, "version", 1, "decision", "AGREED"),
                Map.of("code", "marketing", "version", 1, "decision", "DECLINED")))), 200).path("status").asString()).isEqualTo("ACTIVE");
        String earlierRun = participant.startRun(token, optionalEventId);
        String earlierInput = participant.uploadIntent(token, optionalEventId, earlierRun, 0);

        // 필수 항목의 문구가 바뀌어 버전이 2 가 됐다
        entityManager.flush();
        Integer version = jdbcTemplate.queryForObject("select settings_version from event where public_id = ?", Integer.class, optionalEventId);
        eventService.patch(operator.getPublicId(), optionalEventId, new com.harucut.event.dto.EventPatchRequest(version, objectMapper.valueToTree(consents.apply(2))));
        eventService.publish(operator.getPublicId(), optionalEventId);

        JsonNode restricted = data(mvc.get().uri("/api/participant/session").header(TOKEN_HEADER, token).exchange(), 200);
        assertThat(restricted.path("status").asString()).isEqualTo("RESTRICTED");
        assertThat(restricted.path("pendingConsents")).hasSize(1);
        assertThat(restricted.path("pendingConsents").get(0).path("code").asString()).isEqualTo(CONSENT);
        assertThat(restricted.path("pendingConsents").get(0).path("version").asInt()).isEqualTo(2);
        assertCode(mvc.post().uri("/api/participant/events/{id}/capture-runs", optionalEventId).header(TOKEN_HEADER, token).exchange(), 403, "PART-002");
        // 이미 열어 둔 회차가 있어도 새 업로드 허가·업로드 완료를 받지 않는다
        assertCode(participant.post("/api/participant/events/" + optionalEventId + "/upload-intents", token,
                Map.of("captureRunId", earlierRun, "slotIndex", 1, "contentType", "PNG", "fileSize", 100)), 403, "PART-002");
        assertCode(mvc.post().uri("/api/participant/assets/{id}/complete", earlierInput).header(TOKEN_HEADER, token).exchange(), 403, "PART-002");
        // 옛 버전으로는 다시 동의할 수 없다
        assertCode(participant.post(uri, token, Map.of("items", List.of(Map.of("code", CONSENT, "version", 1, "decision", "AGREED")))), 400, "GEN-002");

        assertThat(data(participant.post(uri, token, Map.of("items", List.of(Map.of("code", CONSENT, "version", 2, "decision", "AGREED")))), 200)
                .path("status").asString()).isEqualTo("ACTIVE");
        assertThat(participant.startRun(token, optionalEventId)).isNotBlank();
    }

    // ── 회차·합성 ──────────────────────

    @Test
    @DisplayName("회차: 기기당 활성 회차 유니크에 걸려 저장이 실패하면(겹친 시작) 500 이 아니라 409 BOOTH-004")
    void runStartCollision() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        // 사전 검사를 함께 통과한 두 시작 가운데 진 쪽 — 저장소가 유니크 위반을 던지는 순간만 바꿔 끼운다
        ParticipantService target = AopTestUtils.getUltimateTargetObject(participantService);
        Object real = ReflectionTestUtils.getField(target, "captureRunRepository");
        CaptureRunRepository colliding = Mockito.mock(CaptureRunRepository.class, AdditionalAnswers.delegatesTo(real));
        Mockito.doThrow(new DataIntegrityViolationException("uk_capture_run_active_booth_device")).when(colliding).saveAndFlush(any());
        ReflectionTestUtils.setField(target, "captureRunRepository", colliding);
        try {
            assertCode(mvc.post().uri("/api/participant/events/{id}/capture-runs", eventId).header(TOKEN_HEADER, token).exchange(),
                    409, BoothErrorCode.RUN_ALREADY_ACTIVE.getCode());
        } finally {
            ReflectionTestUtils.setField(target, "captureRunRepository", real);
        }
        assertThat(participant.startRun(token, eventId)).isNotBlank();
    }

    @Test
    @DisplayName("합성 입력: 같은 입력을 두 칸에·없는 입력·검증 전 입력·남의 입력·다른 회차의 입력·이미 다른 작업에 묶인 입력은 모두 409 PART-005 — 작업을 만들지 않는다")
    void composeInputRules() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        List<String> mine = participant.uploadFour(token, eventId, runId);
        String unverified = participant.uploadIntent(token, eventId, runId, 0);
        String otherToken = participant.activeByodSession(slug, eventId, CONSENT);
        String otherRun = participant.startRun(otherToken, eventId);
        List<String> others = participant.uploadFour(otherToken, eventId, otherRun);

        assertCode(compose(token, runId, List.of(mine.get(0), mine.get(0), mine.get(2), mine.get(3)), "dup"), 409, "PART-005");
        assertCode(compose(token, runId, replaced(mine, 1, "NoSuchAsset1"), "missing"), 409, "PART-005");
        assertCode(compose(token, runId, replaced(mine, 2, unverified), "unverified"), 409, "PART-005");
        assertCode(compose(token, runId, replaced(mine, 3, others.get(3)), "others"), 409, "PART-005");
        // 이 회차의 발행본이 내놓지 않은 프레임으로는 접수하지 않는다(403 PART-004)
        Long notOffered = eventSetup.publishedFrame(operator, workspaceId, "내놓지 않은 프레임").frameVersionId();
        assertCode(participant.post("/api/participant/events/" + eventId + "/compose-jobs", token,
                ParticipantClient.composeBody(runId, notOffered, mine, "not-offered")), 403, "PART-004");
        // 제공 목록에는 있는데 발행본 행이 사라졌어도(정상 경로로는 생기지 않는다) 같은 403 PART-004
        Long vanished = eventSetup.publishedFrame(operator, workspaceId, "사라질 프레임").frameVersionId();
        entityManager.flush();
        jdbcTemplate.update("update event_frame set frame_version_id = ? where frame_version_id = ?", vanished, frameVersionId);
        jdbcTemplate.update("delete from frame_version where frame_version_id = ?", vanished);
        entityManager.clear();
        assertCode(participant.post("/api/participant/events/" + eventId + "/compose-jobs", token,
                ParticipantClient.composeBody(runId, vanished, mine, "vanished")), 403, "PART-004");
        jdbcTemplate.update("update event_frame set frame_version_id = ? where frame_version_id = ?", frameVersionId, vanished);
        entityManager.clear();
        // 촬영 입력이 아닌 자산(서버가 구운 문구 PNG 등)은 내 것이어도 입력으로 못 쓴다
        entityManager.flush();
        jdbcTemplate.update("update asset set purpose = 'TEXT_RENDER' where public_id = ?", mine.get(0));
        entityManager.clear();
        assertCode(compose(token, runId, mine, "wrong-purpose"), 409, "PART-005");
        jdbcTemplate.update("update asset set purpose = 'CAPTURE_INPUT' where public_id = ?", mine.get(0));
        entityManager.clear();
        // 내 입력이어도 다른 회차에서 올린 것은 못 쓴다
        expireRun(runId);
        String secondRun = participant.startRun(token, eventId);
        assertCode(compose(token, secondRun, mine, "other-run"), 409, "PART-005");
        entityManager.flush();
        assertThat(count("compose_job")).isZero();

        // 끝난 회차로는 접수하지 않는다(PART-003), 남의 회차도 같다
        assertCode(compose(token, runId, mine, "expired-run"), 409, "PART-003");
        assertCode(compose(token, otherRun, mine, "not-my-run"), 409, "PART-003");

        // 한 번 묶인 입력은 다른 작업에 다시 쓰지 못한다
        long jobId = data(compose(otherToken, otherRun, others, "first"), 202).path("jobId").asLong();
        assertCode(compose(otherToken, otherRun, others, "second"), 409, "PART-005");
        // 같은 키의 재요청은 같은 작업 — 프레임이 다르면 409 MEDIA-001
        assertThat(data(compose(otherToken, otherRun, others, "first"), 202).path("jobId").asLong()).isEqualTo(jobId);
        Long otherFrame = eventSetup.publishedFrame(operator, workspaceId, "다른 프레임").frameVersionId();
        assertCode(participant.post("/api/participant/events/" + eventId + "/compose-jobs", otherToken,
                ParticipantClient.composeBody(otherRun, otherFrame, others, "first")), 409, "MEDIA-001");
    }

    @Test
    @DisplayName("회차 하나는 결과 하나: 진행 중이거나 완료된 합성이 있으면 새 사진·새 키라도 409 PART-009(data.jobId·status) — 실패했거나 사진함에서 지운 뒤에는 다시 할 수 있다")
    void oneJobPerRun() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        long first = data(compose(token, runId, participant.uploadFour(token, eventId, runId), "k1"), 202).path("jobId").asLong();

        MvcTestResult pending = compose(token, runId, participant.uploadFour(token, eventId, runId), "k2");
        assertCode(pending, 409, "PART-009");
        assertThat(pending).bodyJson().extractingPath("$.data.jobId").asNumber().isEqualTo((int) first);
        assertThat(pending).bodyJson().extractingPath("$.data.status").isEqualTo("PENDING");

        jdbcTemplate.update("update compose_job set status = 'FAILED' where compose_job_id = ?", first);
        entityManager.clear();
        long retried = data(compose(token, runId, participant.uploadFour(token, eventId, runId), "k3"), 202).path("jobId").asLong();
        assertThat(retried).isNotEqualTo(first);

        entityManager.flush();
        jdbcTemplate.update("update compose_job set status = 'DONE' where compose_job_id = ?", retried);
        entityManager.clear();
        List<String> again = participant.uploadFour(token, eventId, runId);
        MvcTestResult done = compose(token, runId, again, "k4");
        assertCode(done, 409, "PART-009");
        assertThat(done).bodyJson().extractingPath("$.data.status").isEqualTo("DONE");

        entityManager.flush();
        jdbcTemplate.update("update compose_job set deleted_at = now() where compose_job_id = ?", retried);
        entityManager.clear();
        data(compose(token, runId, again, "k5"), 202);
    }

    @Test
    @DisplayName("같은 키가 정확히 동시에 와서 진 요청의 재생: 승자의 작업을 새 결과 토큰과 함께 돌려주고(요청이 다르면 MEDIA-001), 그 키의 작업이 없으면 null")
    void replayAfterConflict() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        List<String> assets = participant.uploadFour(token, eventId, runId);
        JsonNode accepted = data(compose(token, runId, assets, "winner"), 202);
        ParticipantPrincipal principal = principalOfLatestParticipant();

        ParticipantDtos.ComposeAccepted replayed = participantComposeService.replayAfterConflict(principal, eventId,
                new ParticipantDtos.ComposeRequest(runId, frameVersionId, assets, "winner", null));
        assertThat(replayed.jobId()).isEqualTo(accepted.path("jobId").asLong());
        assertThat(replayed.resultToken()).isNotBlank().isNotEqualTo(accepted.path("resultToken").asString());

        List<String> reordered = List.of(assets.get(1), assets.get(0), assets.get(2), assets.get(3));
        assertCode(() -> participantComposeService.replayAfterConflict(principal, eventId,
                new ParticipantDtos.ComposeRequest(runId, frameVersionId, reordered, "winner", null)), MediaErrorCode.IDEMPOTENCY_KEY_REUSED);
        assertThat(participantComposeService.replayAfterConflict(principal, eventId,
                new ParticipantDtos.ComposeRequest(runId, frameVersionId, assets, "no-such-key", null))).isNull();
        assertCode(() -> participantComposeService.replayAfterConflict(principal, "NoSuchEvent1",
                new ParticipantDtos.ComposeRequest(runId, frameVersionId, assets, "winner", null)), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("입력 귀속이 겹쳤다: 검사를 함께 통과한 다른 접수가 먼저 같은 입력을 묶었으면 409 PART-005 — 사용량을 예약하지 않는다")
    void inputBindingRace() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        List<String> assets = participant.uploadFour(token, eventId, runId);
        entityManager.flush();
        Integer reservedBefore = jdbcTemplate.queryForObject("select count(*) from usage_reservation", Integer.class);
        // 묶는 조건부 UPDATE 가 0행으로 끝난 순간만 바꿔 끼운다
        ParticipantComposeService target = AopTestUtils.getUltimateTargetObject(participantComposeService);
        Object real = ReflectionTestUtils.getField(target, "assetRepository");
        AssetRepository losing = Mockito.mock(AssetRepository.class, AdditionalAnswers.delegatesTo(real));
        Mockito.doReturn(0).when(losing).bindToJob(any(), any());
        ReflectionTestUtils.setField(target, "assetRepository", losing);
        try {
            assertCode(compose(token, runId, assets, "loser"), 409, "PART-005");
        } finally {
            ReflectionTestUtils.setField(target, "assetRepository", real);
        }
        assertThat(jdbcTemplate.queryForObject("select count(*) from usage_reservation", Integer.class)).isEqualTo(reservedBefore);
    }

    @Test
    @DisplayName("요청이 들어온 뒤 세션이 회수됐으면(부스 회차 닫기·기기 회수와 겹침) 서비스가 다시 읽어 401 PART-001 로 끝낸다")
    void sessionRevokedMidRequest() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        ParticipantPrincipal principal = principalOfLatestParticipant();
        assertThat(participantService.session(principal).status().name()).isEqualTo("ACTIVE");

        entityManager.flush();
        jdbcTemplate.update("update participant_session set status = 'REVOKED' where participant_session_id = ?", principal.sessionId());
        entityManager.clear();

        assertCode(() -> participantService.session(principal), ParticipantErrorCode.SESSION_INVALID);
        assertCode(() -> participantService.startRun(principal, eventId), ParticipantErrorCode.SESSION_INVALID);
        assertCode(mvc.get().uri("/api/participant/session").header(TOKEN_HEADER, token).exchange(), 401, "PART-001");
    }

    @Test
    @DisplayName("재방문 목록: 운영자가 사진함에서 지운 결과는 빠진다")
    void myResultsHideDeleted() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        long kept = data(compose(token, runId, participant.uploadFour(token, eventId, runId), "kept"), 202).path("jobId").asLong();
        expireRun(runId);
        String secondRun = participant.startRun(token, eventId);
        long deleted = data(compose(token, secondRun, participant.uploadFour(token, eventId, secondRun), "deleted"), 202).path("jobId").asLong();
        entityManager.flush();
        jdbcTemplate.update("update compose_job set deleted_at = now() where compose_job_id = ?", deleted);
        entityManager.clear();

        JsonNode results = data(mvc.get().uri("/api/participant/events/{id}/results", eventId).header(TOKEN_HEADER, token).exchange(), 200);

        List<Long> ids = new ArrayList<>();
        results.forEach(result -> ids.add(result.path("jobId").asLong()));
        assertThat(ids).containsExactly(kept);
    }

    @Test
    @DisplayName("자유 문구 미리보기: 참가자당 분당 30회를 넘으면 429 GEN-061")
    void previewRateLimit() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        given(rateLimiter.tryAcquire(eq("free-text-preview"), anyString(), eq(30), eq(Duration.ofMinutes(1)))).willReturn(false);

        assertCode(participant.post("/api/participant/events/" + eventId + "/text-preview", token,
                Map.of("captureRunId", runId, "frameVersionId", frameVersionId, "text", "안녕", "styleId", "pretendard-bold-dark")), 429, "GEN-061");
    }

    @Test
    @DisplayName("업로드 허가: 분당 상한을 넘으면 429 GEN-061 — 자산 행을 만들지 않는다")
    void uploadIntentRateLimit() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        String runId = participant.startRun(token, eventId);
        given(rateLimiter.tryAcquire(eq("capture-intent"), anyString(), org.mockito.ArgumentMatchers.anyInt(), eq(Duration.ofMinutes(1)))).willReturn(false);

        assertCode(participant.post("/api/participant/events/" + eventId + "/upload-intents", token,
                Map.of("captureRunId", runId, "slotIndex", 0, "contentType", "PNG", "fileSize", 100)), 429, "GEN-061");

        entityManager.flush();
        assertThat(count("asset")).isZero();
    }

    @Test
    @DisplayName("회차 시작: 이용권의 합성 수량이 바닥났으면 409 ENT-002 — 찍기 전에 막는다(회차를 만들지 않는다)")
    void runNeedsRemainingQuota() {
        String token = participant.activeByodSession(slug, eventId, CONSENT);
        entityManager.flush();
        assertThat(jdbcTemplate.update("update entitlement set used = compose_quota where workspace_id = "
                + "(select workspace_id from event where public_id = ?)", eventId)).isPositive();
        entityManager.clear();

        assertCode(mvc.post().uri("/api/participant/events/{id}/capture-runs", eventId).header(TOKEN_HEADER, token).exchange(), 409, "ENT-002");

        assertThat(count("capture_run")).isZero();
    }

    // ── helpers ──────────────────────────────

    private JsonNode session(String token) {
        return data(mvc.get().uri("/api/participant/session").header(TOKEN_HEADER, token).exchange(), 200);
    }

    private MvcTestResult compose(String token, String runId, List<String> assetIds, String key) {
        return participant.post("/api/participant/events/" + eventId + "/compose-jobs", token,
                ParticipantClient.composeBody(runId, frameVersionId, assetIds, key));
    }

    private static List<String> replaced(List<String> ids, int index, String with) {
        List<String> copy = new ArrayList<>(ids);
        copy.set(index, with);
        return copy;
    }

    // 방금 만든 참가자의 인증 주체 — 보안 필터가 토큰에서 만드는 것과 같은 값
    private ParticipantPrincipal principalOfLatestParticipant() {
        entityManager.flush();
        Participant latest = participantRepository.findAll().stream().max(java.util.Comparator.comparing(Participant::getId)).orElseThrow();
        ParticipantSession session = sessionRepository.findAll().stream()
                .filter(found -> found.getParticipantId().equals(latest.getId())).findFirst().orElseThrow();
        return new ParticipantPrincipal(session.getId(), latest.getId(), latest.getPublicId(), latest.getEventId(), ParticipantChannel.BYOD, null);
    }

    // 이 행사에 딸린 행 수
    private Integer count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table + " where event_id = (select event_id from event where public_id = ?)",
                Integer.class, eventId);
    }

    // 회차의 시간이 지났다
    private void expireRun(String runId) {
        entityManager.flush();
        jdbcTemplate.update("update capture_run set expires_at = timestampadd(MINUTE, -1, now()) where public_id = ?", runId);
        entityManager.clear();
    }
}
