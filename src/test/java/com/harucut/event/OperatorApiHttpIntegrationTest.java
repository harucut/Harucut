package com.harucut.event;

import com.harucut.audit.entity.AuditLog;
import com.harucut.audit.repository.AuditLogRepository;
import com.harucut.audit.service.AuditLogService;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.event.entity.Event;
import com.harucut.event.repository.EventRepository;
import com.harucut.export.repository.ExportJobRepository;
import com.harucut.export.service.ExportWorker;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.project.dto.ProjectDtos;
import com.harucut.project.service.ProjectService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.support.ComposeFixtures;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.support.ZipUploads;
import com.harucut.user.entity.User;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.workspace.service.InvitationService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.harucut.support.ApiAssertions.assertCode;
import static com.harucut.support.ApiAssertions.body;
import static com.harucut.support.ApiAssertions.data;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * 운영자 화면이 부르는 API(행사·권한·사진함·묶음·부스 기기·감사 로그)를 실제 보안 체인 + 컨트롤러 + JPA 로 본다 —
 * 서비스 통합 시험이 규칙을 보고, 여기서는 경로·상태 코드·본문 검증·응답 모양을 고정한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@org.springframework.test.context.event.RecordApplicationEvents
@DisplayName("운영자 API — HTTP 통합")
class OperatorApiHttpIntegrationTest {

    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private EventSetup eventSetup;
    @Autowired private EventRepository eventRepository;
    @Autowired private ProjectService projectService;
    @Autowired private InvitationService invitationService;
    @Autowired private UserRepository userRepository;
    @Autowired private WorkspaceMembershipRepository membershipRepository;
    @Autowired private ParticipantRepository participantRepository;
    @Autowired private ComposeJobRepository composeJobRepository;
    @Autowired private ExportJobRepository exportJobRepository;
    @Autowired private ExportWorker exportWorker;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private AuditLogService auditLogService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private org.springframework.test.context.event.ApplicationEvents applicationEvents;
    @Autowired private EntityManager entityManager;

    @MockitoBean private FileStorageService fileStorageService;

    private final ByteArrayOutputStream uploaded = new ByteArrayOutputStream();
    private User owner;
    private EventSetup.Org org;
    private Long frameVersionId;

    @BeforeEach
    void setUp() {
        ZipUploads.collectParts(fileStorageService, uploaded);
        given(fileStorageService.openStream(anyString())).willAnswer(invocation -> new ByteArrayInputStream("photo".getBytes()));
        given(fileStorageService.shortGetUrl(anyString())).willAnswer(invocation -> "https://s3/thumb/" + invocation.getArgument(0));
        given(fileStorageService.shortDownloadUrl(anyString(), anyString())).willAnswer(invocation -> "https://s3/download/" + invocation.getArgument(1));
        given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));

        owner = userRepository.save(User.localUser("owner@http.com", "e", "오너"));
        org = eventSetup.organization(owner, "웨딩홀");
        frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
    }

    @Test
    @DisplayName("행사: 만들기 201 → 설정 PATCH → 게시 → 일시 중지 → 재개 → 복제 201 → 촬영 종료. 초안의 일시 중지는 409 EVENT-001, 본문 검증에 걸리면 400 GEN-003")
    void eventLifecycle() {
        JsonNode created = data(call(owner, "POST", "/api/auth/workspaces/" + org.workspaceId() + "/events",
                Map.of("name", "민지 ♥ 준호", "slug", "http-wedding")), 201);
        String eventId = created.path("eventId").asString();
        assertThat(created.path("status").asString()).isEqualTo("DRAFT");
        assertThat(created.path("joinUrlPath").asString()).isEqualTo("/e/http-wedding");
        assertThat(created.has("currentExperienceVersion")).isFalse();
        assertCode(call(owner, "POST", "/api/auth/workspaces/" + org.workspaceId() + "/events", Map.of("slug", "no-name")), 400, "GEN-002");

        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/pause", null), 409, "EVENT-001");
        JsonNode patched = data(call(owner, "PATCH", "/api/auth/events/" + eventId,
                Map.of("settingsVersion", created.path("settingsVersion").asInt(), "settings", EventFixtures.publishable(frameVersionId))), 200);
        assertThat(patched.path("settings").path("frames")).hasSize(1);
        assertCode(call(owner, "PATCH", "/api/auth/events/" + eventId, Map.of("settings", Map.of("name", "버전 없음"))), 400, "GEN-003");

        JsonNode published = data(call(owner, "POST", "/api/auth/events/" + eventId + "/publish", null), 200);
        assertThat(published.path("status").asString()).isEqualTo("LIVE");
        assertThat(published.path("currentExperienceVersion").asInt()).isEqualTo(1);
        assertThat(published.path("captureOpen").asBoolean()).isTrue();

        JsonNode paused = data(call(owner, "POST", "/api/auth/events/" + eventId + "/pause", null), 200);
        assertThat(paused.path("paused").asBoolean()).isTrue();
        assertThat(paused.path("captureOpen").asBoolean()).isFalse();
        JsonNode resumed = data(call(owner, "POST", "/api/auth/events/" + eventId + "/resume", null), 200);
        assertThat(resumed.path("paused").asBoolean()).isFalse();
        assertThat(resumed.path("captureOpen").asBoolean()).isTrue();

        JsonNode copy = data(call(owner, "POST", "/api/auth/events/" + eventId + "/clone", Map.of("name", "복제본", "slug", "http-copy")), 201);
        assertThat(copy.path("status").asString()).isEqualTo("DRAFT");
        assertThat(copy.path("settings").path("name").asString()).isEqualTo("복제본");
        assertThat(copy.path("eventId").asString()).isNotEqualTo(eventId);
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/clone", Map.of("name", " ", "slug", "http-copy-2")), 400, "GEN-003");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/clone", Map.of("name", "주소 없음")), 400, "GEN-003");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/clone", Map.of("name", "같은 주소", "slug", "http-wedding")), 409, "EVENT-004");

        JsonNode closed = data(call(owner, "POST", "/api/auth/events/" + eventId + "/close-capture", null), 200);
        assertThat(closed.path("status").asString()).isEqualTo("CAPTURE_CLOSED");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/resume", null), 409, "EVENT-001");

        assertThat(data(call(owner, "GET", "/api/auth/workspaces/" + org.workspaceId() + "/events", null), 200))
                .extracting(node -> node.path("eventId").asString()).containsExactlyInAnyOrder(eventId, copy.path("eventId").asString());
        assertThat(data(call(owner, "GET", "/api/auth/events/" + eventId + "/effective-settings", null), 200).path("sources").path("name").asString())
                .isEqualTo("EVENT");
        assertThat(call(null, "POST", "/api/auth/events/" + eventId + "/pause", null)).hasStatus(401);
    }

    @Test
    @DisplayName("행사 권한: 고객 초대 201(토큰은 이 응답에서만) → 수락 → 목록 → 권한 수정 → 운영자 배정 → 삭제. 빈 권한·없는 권한 행은 400·404")
    void grants() {
        String eventId = publishedEvent("http-grants");
        User customer = userRepository.save(User.localUser("bride@http.com", "e", "신부"));
        User operator = userRepository.save(User.localUser("op@http.com", "e", "운영 담당"));
        membershipRepository.save(WorkspaceMembership.member(org.id(), operator.getId(), WorkspaceRole.OPERATOR));

        JsonNode invited = data(call(owner, "POST", "/api/auth/events/" + eventId + "/invitations",
                Map.of("permissions", List.of("VIEW_PHOTOS"), "note", "  신랑신부  ")), 201);
        assertThat(invited.path("inviteToken").asString()).isNotBlank();
        assertThat(invited.path("expiresAt").asString()).isNotBlank();
        entityManager.flush();
        assertThat(jdbcTemplate.queryForObject("select note from workspace_invitation where public_id = ?", String.class,
                invited.path("invitationId").asString())).isEqualTo("신랑신부");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/invitations", Map.of("permissions", List.of())), 400, "GEN-003");
        assertCode(call(owner, "POST", "/api/auth/events/NoSuchEvent1/invitations", Map.of("permissions", List.of("VIEW_PHOTOS"))), 404, "GEN-031");
        // 메모를 비우면 저장하지 않는다
        JsonNode blankNote = data(call(owner, "POST", "/api/auth/events/" + eventId + "/invitations",
                Map.of("permissions", List.of("VIEW_PHOTOS"), "note", "   ")), 201);
        entityManager.flush();
        assertThat(jdbcTemplate.queryForObject("select note from workspace_invitation where public_id = ?", String.class,
                blankNote.path("invitationId").asString())).isNull();

        // 열린 고객 초대 목록(토큰 없음, 최신순) → 하나 취소 → 다시 취소하면 400 MEMBER-002
        String invitations = "/api/auth/events/" + eventId + "/invitations";
        JsonNode open = data(call(owner, "GET", invitations, null), 200);
        assertThat(open).hasSize(2);
        assertThat(open.get(0).path("invitationId").asString()).isEqualTo(blankNote.path("invitationId").asString());
        assertThat(open.get(1).path("eventId").asString()).isEqualTo(eventId);
        assertThat(open.get(1).has("inviteToken")).isFalse();
        String revoke = invitations + "/" + blankNote.path("invitationId").asString() + "/revoke";
        assertThat(call(owner, "POST", revoke, null)).hasStatus(200);
        assertCode(call(owner, "POST", revoke, null), 400, "MEMBER-002");
        assertCode(call(owner, "POST", invitations + "/NoSuchInvit/revoke", null), 404, "GEN-031");
        assertCode(call(customer, "GET", invitations, null), 404, "GEN-031");
        assertThat(data(call(owner, "GET", invitations, null), 200)).hasSize(1);

        invitationService.accept(customer.getPublicId(), invited.path("inviteToken").asString());
        JsonNode grants = data(call(owner, "GET", "/api/auth/events/" + eventId + "/grants", null), 200);
        JsonNode customerGrant = find(grants, "userId", customer.getPublicId());
        assertThat(customerGrant.path("name").asString()).isEqualTo("신부");
        assertThat(texts(customerGrant.path("permissions"))).containsExactly("VIEW_PHOTOS");
        assertThat(customerGrant.path("operations")).isEmpty();
        long grantId = customerGrant.path("grantId").asLong();

        JsonNode updated = data(call(owner, "PATCH", "/api/auth/events/" + eventId + "/grants/" + grantId,
                Map.of("permissions", List.of("VIEW_PHOTOS", "DOWNLOAD_PHOTOS"))), 200);
        assertThat(texts(updated.path("permissions"))).containsExactlyInAnyOrder("VIEW_PHOTOS", "DOWNLOAD_PHOTOS");
        assertCode(call(owner, "PATCH", "/api/auth/events/" + eventId + "/grants/" + grantId, Map.of("permissions", List.of())), 400, "GEN-003");
        assertCode(call(owner, "PATCH", "/api/auth/events/" + eventId + "/grants/987654321", Map.of("permissions", List.of("VIEW_PHOTOS"))), 404, "GEN-031");

        JsonNode assigned = data(call(owner, "PUT", "/api/auth/events/" + eventId + "/operators/" + operator.getPublicId(),
                Map.of("operations", List.of("MANAGE_BOOTH", "INVITE_CUSTOMERS"))), 200);
        assertThat(texts(assigned.path("operations"))).containsExactlyInAnyOrder("MANAGE_BOOTH", "INVITE_CUSTOMERS");
        assertThat(assigned.path("userId").asString()).isEqualTo(operator.getPublicId());
        assertCode(call(owner, "PUT", "/api/auth/events/" + eventId + "/operators/" + operator.getPublicId(), Map.of()), 400, "GEN-003");
        // 고객은 공간의 OPERATOR 가 아니다
        assertCode(call(owner, "PUT", "/api/auth/events/" + eventId + "/operators/" + customer.getPublicId(),
                Map.of("operations", List.of("MANAGE_BOOTH"))), 400, "GEN-002");
        // 운영 담당은 배정을 하지 못한다(OWNER·ADMIN 만), 고객은 운영 API 가 없는 것처럼 403
        assertCode(call(operator, "PUT", "/api/auth/events/" + eventId + "/operators/" + operator.getPublicId(),
                Map.of("operations", List.of("MANAGE_EVENT"))), 403, "GEN-021");

        // 운영 담당(INVITE_CUSTOMERS)은 고객의 행은 지울 수 있지만, 운영자의 행은 OWNER·ADMIN 만 다룬다
        long operatorGrantId = assigned.path("grantId").asLong();
        assertCode(call(operator, "DELETE", "/api/auth/events/" + eventId + "/grants/" + operatorGrantId, null), 403, "GEN-021");
        assertCode(call(operator, "PATCH", "/api/auth/events/" + eventId + "/grants/" + operatorGrantId,
                Map.of("permissions", List.of("VIEW_PHOTOS"))), 403, "GEN-021");
        // 자기가 가진 사진 권한(없음) 밖은 고객에게 주지 못한다
        assertCode(call(operator, "PATCH", "/api/auth/events/" + eventId + "/grants/" + grantId,
                Map.of("permissions", List.of("VIEW_PHOTOS"))), 403, "GEN-021");
        assertCode(call(operator, "POST", "/api/auth/events/" + eventId + "/invitations", Map.of("permissions", List.of("VIEW_PHOTOS"))), 403, "GEN-021");

        assertThat(call(operator, "DELETE", "/api/auth/events/" + eventId + "/grants/" + grantId, null)).hasStatus(200);
        assertThat(find(data(call(owner, "GET", "/api/auth/events/" + eventId + "/grants", null), 200), "userId", customer.getPublicId())).isNull();
        assertCode(call(owner, "DELETE", "/api/auth/events/" + eventId + "/grants/" + grantId, null), 404, "GEN-031");
        assertCode(call(customer, "GET", "/api/auth/events/" + eventId + "/grants", null), 404, "GEN-031");
        assertCode(call(owner, "GET", "/api/auth/events/NoSuchEvent1/grants", null), 404, "GEN-031");

        // 운영 권한을 비우면 사진 권한이 없는 행은 사라진다 — 응답에는 grantId 가 남고 목록에서는 빠진다
        JsonNode emptied = data(call(owner, "PUT", "/api/auth/events/" + eventId + "/operators/" + operator.getPublicId(),
                Map.of("operations", List.of())), 200);
        assertThat(emptied.path("operations")).isEmpty();
        assertThat(find(data(call(owner, "GET", "/api/auth/events/" + eventId + "/grants", null), 200), "userId", operator.getPublicId())).isNull();
        // 행이 없는 운영 담당에게 빈 목록을 다시 보내도 행은 생기지 않는다
        assertThat(data(call(owner, "PUT", "/api/auth/events/" + eventId + "/operators/" + operator.getPublicId(),
                Map.of("operations", List.of())), 200).has("grantId")).isFalse();
        assertThat(find(data(call(owner, "GET", "/api/auth/events/" + eventId + "/grants", null), 200), "userId", operator.getPublicId())).isNull();

        entityManager.flush();
        assertThat(jdbcTemplate.queryForList("select action from audit_log where action in ('CUSTOMER_INVITED','GRANT_CHANGED','GRANT_REVOKED','OPERATOR_ASSIGNED') "
                + "order by audit_log_id", String.class))
                .containsExactly("CUSTOMER_INVITED", "CUSTOMER_INVITED", "GRANT_CHANGED", "OPERATOR_ASSIGNED", "GRANT_REVOKED", "OPERATOR_ASSIGNED", "OPERATOR_ASSIGNED");
    }

    @Test
    @DisplayName("사진함: 목록(필터·쪽 나눔) → 다운로드 URL → 결과 링크 회수(사유 필수) → 삭제(다시 지우면 404)")
    void photos() {
        String eventId = publishedEvent("http-photos");
        Event event = eventRepository.findByPublicId(eventId).orElseThrow();
        ComposeJob first = donePhoto(event, "p1");
        ComposeJob second = donePhoto(event, "p2");
        entityManager.flush();
        entityManager.clear();
        String base = "/api/auth/events/" + eventId + "/photos";

        JsonNode page = data(call(owner, "GET", base + "?limit=1&status=DONE&channel=BYOD&frameVersionId=41", null), 200);
        assertThat(page.path("items")).hasSize(1);
        assertThat(page.path("items").get(0).path("photoId").asLong()).isEqualTo(second.getId());
        assertThat(page.path("items").get(0).path("thumbnailUrl").asString()).startsWith("https://s3/thumb/");
        JsonNode next = data(call(owner, "GET", base + "?limit=1&cursor=" + page.path("nextCursor").asString(), null), 200);
        assertThat(next.path("items").get(0).path("photoId").asLong()).isEqualTo(first.getId());
        assertThat(next.has("nextCursor")).isFalse();
        assertThat(data(call(owner, "GET", base + "?channel=BOOTH", null), 200).path("items")).isEmpty();
        assertThat(data(call(owner, "GET", base + "?from=" + OffsetDateTime.now().plusDays(1).toLocalDate() + "T00:00:00Z", null), 200).path("items")).isEmpty();
        assertCode(call(owner, "GET", base + "?cursor=broken", null), 400, "GEN-002");
        assertCode(call(owner, "GET", "/api/auth/events/NoSuchEvent1/photos", null), 404, "GEN-031");
        assertCode(call(owner, "GET", base + "?status=NOPE", null), 400, "GEN-005");

        JsonNode download = data(call(owner, "POST", base + "/" + first.getId() + "/download", null), 200);
        assertThat(download.path("url").asString()).isEqualTo("https://s3/download/게시한 행사-" + first.getId() + ".jpg");
        assertThat(OffsetDateTime.parse(download.path("expiresAt").asString())).isAfter(OffsetDateTime.now().plusMinutes(4));

        assertThat(data(call(owner, "POST", base + "/" + first.getId() + "/result-access/revoke", Map.of("reason", "오발송")), 200)
                .path("revokedCount").asInt()).isZero();
        assertCode(call(owner, "POST", base + "/" + first.getId() + "/result-access/revoke", Map.of("reason", " ")), 400, "GEN-003");

        assertThat(call(owner, "DELETE", base + "/" + first.getId(), null)).hasStatus(200);
        // 이 트랜잭션이 읽어 둔 사진은 아직 지워지기 전 모습이다 — 그 사이 지워졌어도(다른 요청과 겹친 삭제) 두 번 지우지 않는다
        assertCode(call(owner, "DELETE", base + "/" + first.getId(), null), 404, "GEN-031");
        entityManager.clear();
        assertCode(call(owner, "DELETE", base + "/" + first.getId(), null), 404, "GEN-031");
        assertCode(call(owner, "POST", base + "/" + first.getId() + "/download", null), 404, "GEN-031");
        assertThat(data(call(owner, "GET", base, null), 200).path("items")).extracting(node -> node.path("photoId").asLong())
                .containsExactly(second.getId());
    }

    @Test
    @DisplayName("행사 묶음: 접수 202(PENDING) → 내 목록 → 만드는 중이면 409 EXPORT-001 → 다 만들면 URL. 필터(기간·채널·프레임)로 고르고, 고른 것이 없으면 400 EXPORT-003")
    void eventExports() {
        String eventId = publishedEvent("http-exports");
        Event event = eventRepository.findByPublicId(eventId).orElseThrow();
        ComposeJob first = donePhoto(event, "e1");
        donePhoto(event, "e2");
        entityManager.flush();
        entityManager.clear();
        String base = "/api/auth/events/" + eventId + "/exports";

        JsonNode accepted = data(call(owner, "POST", base, Map.of("photoIds", List.of(first.getId()))), 202);
        assertThat(accepted.path("status").asString()).isEqualTo("PENDING");
        assertThat(accepted.path("photoCount").asInt()).isEqualTo(1);
        assertThat(accepted.has("expiresAt")).isFalse();
        assertThat(accepted.has("scope")).isFalse();
        String exportId = accepted.path("exportId").asString();
        assertCode(call(owner, "POST", base + "/" + exportId + "/download", null), 409, "EXPORT-001");
        // 접수는 감사 기록 한 건과 작업자를 깨우는 이벤트 한 건을 남긴다
        Long exportJobId = exportJobRepository.findByPublicId(exportId).orElseThrow().getId();
        entityManager.flush();
        assertThat(jdbcTemplate.queryForObject("select count(*) from audit_log where action = 'EXPORT_CREATED' and target_type = 'EXPORT' and target_id = ?",
                Integer.class, exportId)).isEqualTo(1);
        assertThat(applicationEvents.stream(com.harucut.export.service.ExportRequestedEvent.class).map(e -> e.exportJobId()))
                .containsExactly(exportJobId);

        exportWorker.run(exportJobRepository.findByPublicId(exportId).orElseThrow().getId());
        JsonNode mine = data(call(owner, "GET", base, null), 200);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).path("status").asString()).isEqualTo("DONE");
        assertThat(mine.get(0).path("sizeBytes").asLong()).isEqualTo(uploaded.size());
        assertThat(mine.get(0).path("expiresAt").asString()).isNotBlank();
        assertThat(data(call(owner, "POST", base + "/" + exportId + "/download", null), 200).path("url").asString())
                .startsWith("https://s3/download/게시한 행사-").endsWith(".zip");
        assertCode(call(owner, "POST", base + "/NoSuchExport/download", null), 404, "GEN-031");

        // 필터: 기간·채널·프레임이 모두 맞는 사진만
        OffsetDateTime now = OffsetDateTime.now();
        Map<String, Object> matching = Map.of("from", now.minusHours(1).toString(), "to", now.plusHours(1).toString(), "channel", "BYOD", "frameVersionId", 41);
        assertThat(data(call(owner, "POST", base, Map.of("filter", matching)), 202).path("photoCount").asInt()).isEqualTo(2);
        for (Map<String, Object> none : List.<Map<String, Object>>of(Map.of("channel", "BOOTH"), Map.of("frameVersionId", 42),
                Map.of("from", now.plusHours(1).toString()), Map.of("to", now.minusHours(1).toString()))) {
            assertCode(call(owner, "POST", base, Map.of("filter", none)), 400, "EXPORT-003");
        }
        assertCode(call(owner, "POST", base, Map.of("photoIds", List.of())), 400, "EXPORT-003");
        List<Long> tooMany = new ArrayList<>();
        for (long id = 1; id <= 2001; id++) {
            tooMany.add(id);
        }
        assertCode(call(owner, "POST", base, Map.of("photoIds", tooMany)), 400, "GEN-003");
    }

    @Test
    @DisplayName("묶음에 담는 사진: 고른 순서대로, 같은 id 는 한 번만 — 지워졌거나 아직 안 됐거나 보관 기한이 지났거나 다른 행사의 사진은 조용히 빠지고, 남는 것이 없으면 400 EXPORT-003")
    void exportSelection() {
        String eventId = publishedEvent("http-selection");
        Event event = eventRepository.findByPublicId(eventId).orElseThrow();
        Event otherEvent = eventRepository.findByPublicId(publishedEvent("http-selection-other")).orElseThrow();
        ComposeJob first = donePhoto(event, "s1");
        ComposeJob second = donePhoto(event, "s2");
        ComposeJob deleted = donePhoto(event, "s3");
        ComposeJob expired = donePhoto(event, "s4");
        ComposeJob keyless = donePhoto(event, "s5");
        ComposeJob pending = composeJobRepository.save(ComposeJob.forParticipant(first.getParticipantId(), "uploads/events/e/", 1L, "s6",
                List.of("a", "b", "c", "d"), ComposeFixtures.spec(), event.getId(), null, null, 41L));
        ComposeJob foreign = donePhoto(otherEvent, "s7");
        entityManager.flush();
        jdbcTemplate.update("update compose_job set deleted_at = now() where compose_job_id = ?", deleted.getId());
        jdbcTemplate.update("update compose_job set retain_until = timestampadd(MINUTE, -1, now()) where compose_job_id = ?", expired.getId());
        jdbcTemplate.update("update compose_job set result_key = null where compose_job_id = ?", keyless.getId());
        entityManager.clear();
        String base = "/api/auth/events/" + eventId + "/exports";

        JsonNode accepted = data(call(owner, "POST", base, Map.of("photoIds", List.of(second.getId(), deleted.getId(), first.getId(),
                expired.getId(), keyless.getId(), pending.getId(), foreign.getId(), second.getId(), 987_654_321L))), 202);
        assertThat(accepted.path("photoCount").asInt()).isEqualTo(2);
        Long exportJobId = exportJobRepository.findByPublicId(accepted.path("exportId").asString()).orElseThrow().getId();
        assertThat(jdbcTemplate.queryForList("select compose_job_id from export_job_item where export_job_id = ? order by sort_order", Long.class, exportJobId))
                .containsExactly(second.getId(), first.getId());

        assertCode(call(owner, "POST", base, Map.of("photoIds", List.of(deleted.getId(), expired.getId(), keyless.getId(), pending.getId(), foreign.getId()))),
                400, "EXPORT-003");
        // 고르지 않으면(필터도 없으면) 이 행사에서 지금 묶을 수 있는 사진 전부
        assertThat(data(call(owner, "POST", base, Map.of()), 202).path("photoCount").asInt()).isEqualTo(2);
        // 사진함 다운로드도 같은 판정 — 아직 안 된 사진은 409 RESULT-003, 기한이 지났거나 다른 행사의 사진은 404
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/photos/" + pending.getId() + "/download", null), 409, "RESULT-003");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/photos/" + keyless.getId() + "/download", null), 409, "RESULT-003");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/photos/" + expired.getId() + "/download", null), 404, "GEN-031");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/photos/" + foreign.getId() + "/download", null), 404, "GEN-031");
        // 목록에서 결과 파일이 없는 사진은 미리보기 URL 이 없다
        JsonNode items = data(call(owner, "GET", "/api/auth/events/" + eventId + "/photos", null), 200).path("items");
        assertThat(items).extracting(item -> item.path("photoId").asLong())
                .containsExactlyInAnyOrder(first.getId(), second.getId(), keyless.getId(), pending.getId());
        for (JsonNode item : items) {
            boolean hasThumbnail = item.path("photoId").asLong() == first.getId() || item.path("photoId").asLong() == second.getId();
            assertThat(item.has("thumbnailUrl")).as("photo %s", item.path("photoId")).isEqualTo(hasThumbnail);
        }
    }

    @Test
    @DisplayName("묶음 상한 2,000장: 행사 묶음도 여러 행사 묶음도 2,000장까지는 받고 2,001장이면 400 EXPORT-003(묶음을 만들지 않는다)")
    void exportPhotoLimit() {
        String eventId = publishedEvent("http-limit");
        Event event = eventRepository.findByPublicId(eventId).orElseThrow();
        String smallEventId = publishedEvent("http-limit-small");
        donePhoto(eventRepository.findByPublicId(smallEventId).orElseThrow(), "small-1");
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        List<ComposeJob> bulk = new ArrayList<>();
        for (int i = 0; i < 2001; i++) {
            bulk.add(ComposeJob.forParticipant(participant.getId(), "uploads/events/e/", 1L, "bulk-" + i,
                    List.of("a", "b", "c", "d"), ComposeFixtures.spec(), event.getId(), null, null, 41L));
        }
        composeJobRepository.saveAll(bulk);
        entityManager.flush();
        jdbcTemplate.update("update compose_job set status = 'DONE', result_key = concat('uploads/events/e/results/', compose_job_id, '.jpg') where event_id = ?",
                event.getId());
        entityManager.clear();
        String eventBase = "/api/auth/events/" + eventId + "/exports";
        String workspaceBase = "/api/auth/workspaces/" + org.workspaceId() + "/exports";

        assertCode(call(owner, "POST", eventBase, Map.of()), 400, "EXPORT-003");
        assertCode(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId, smallEventId))), 400, "EXPORT-003");
        assertCode(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(smallEventId, eventId))), 400, "EXPORT-003");
        assertThat(exportJobRepository.count()).isZero();

        jdbcTemplate.update("update compose_job set deleted_at = now() where compose_job_id = ?", bulk.get(0).getId());
        assertThat(data(call(owner, "POST", eventBase, Map.of()), 202).path("photoCount").asInt()).isEqualTo(2000);
        assertThat(data(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId))), 202).path("photoCount").asInt()).isEqualTo(2000);
        // 두 행사를 합쳐 2,001장이면 넘는다
        assertCode(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId, smallEventId))), 400, "EXPORT-003");
    }

    @Test
    @DisplayName("여러 행사 묶음: 프로젝트·공간 경로 모두 접수 202(scope·events) → 내 목록 → 받기. 다른 범위의 묶음 id 는 404, 행사 목록이 비면 400")
    void multiExports() {
        String projectId = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("봄 시즌", null)).projectId();
        String otherProject = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("가을 시즌", null)).projectId();
        String eventId = eventSetup.publishedEvent(owner, org.workspaceId(), EventFixtures.settings("봄 행사", "http-multi", projectId),
                EventFixtures.publishable(frameVersionId)).eventId();
        donePhoto(eventRepository.findByPublicId(eventId).orElseThrow(), "m1");
        entityManager.flush();
        entityManager.clear();
        String projectBase = "/api/auth/projects/" + projectId + "/exports";
        String workspaceBase = "/api/auth/workspaces/" + org.workspaceId() + "/exports";

        JsonNode project = data(call(owner, "POST", projectBase, Map.of("eventIds", List.of(eventId))), 202);
        assertThat(project.path("scope").asString()).isEqualTo("PROJECT");
        assertThat(project.path("events").get(0).path("eventId").asString()).isEqualTo(eventId);
        assertThat(project.path("events").get(0).path("name").asString()).isEqualTo("봄 행사");
        assertThat(project.path("events").get(0).path("photoCount").asInt()).isEqualTo(1);
        JsonNode workspace = data(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId))), 202);
        assertThat(workspace.path("scope").asString()).isEqualTo("WORKSPACE");
        assertCode(call(owner, "POST", projectBase, Map.of("eventIds", List.of())), 400, "GEN-003");
        assertCode(call(owner, "POST", workspaceBase, Map.of()), 400, "GEN-003");
        assertCode(call(owner, "POST", "/api/auth/projects/NoSuchProjct/exports", Map.of("eventIds", List.of(eventId))), 404, "GEN-031");
        // 범위 밖 행사·없는 행사가 하나라도 섞이면 400 GEN-002(같은 id 를 두 번 보낸 것은 한 번으로 센다)
        String outsideId = publishedEvent("http-multi-outside");   // 프로젝트 없는 행사
        assertCode(call(owner, "POST", projectBase, Map.of("eventIds", List.of(eventId, outsideId))), 400, "GEN-002");
        assertCode(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId, "NoSuchEvent1"))), 400, "GEN-002");
        assertThat(data(call(owner, "POST", workspaceBase, Map.of("eventIds", List.of(eventId, eventId))), 202).path("events")).hasSize(1);

        String projectExport = project.path("exportId").asString();
        String workspaceExport = workspace.path("exportId").asString();
        assertCode(call(owner, "POST", projectBase + "/" + projectExport + "/download", null), 409, "EXPORT-001");
        exportWorker.run(exportJobRepository.findByPublicId(projectExport).orElseThrow().getId());
        exportWorker.run(exportJobRepository.findByPublicId(workspaceExport).orElseThrow().getId());

        assertThat(data(call(owner, "GET", projectBase, null), 200)).extracting(node -> node.path("exportId").asString()).containsExactly(projectExport);
        assertThat(data(call(owner, "GET", workspaceBase, null), 200)).extracting(node -> node.path("exportId").asString()).contains(workspaceExport)
                .doesNotContain(projectExport);
        assertThat(data(call(owner, "POST", projectBase + "/" + projectExport + "/download", null), 200).path("url").asString())
                .startsWith("https://s3/download/봄 시즌-");
        assertThat(data(call(owner, "POST", workspaceBase + "/" + workspaceExport + "/download", null), 200).path("url").asString())
                .startsWith("https://s3/download/웨딩홀-");
        // 범위가 다르면 없는 묶음이다 — 프로젝트 묶음을 공간 경로로, 공간 묶음을 프로젝트 경로로, 다른 프로젝트 경로로
        assertCode(call(owner, "POST", workspaceBase + "/" + projectExport + "/download", null), 404, "GEN-031");
        assertCode(call(owner, "POST", projectBase + "/" + workspaceExport + "/download", null), 404, "GEN-031");
        assertCode(call(owner, "POST", "/api/auth/projects/" + otherProject + "/exports/" + projectExport + "/download", null), 404, "GEN-031");
        // 내가 OWNER 인 다른 공간의 경로로도 이 공간의 묶음은 받지 못한다
        String secondWorkspace = eventSetup.organization(owner, "둘째 공간").workspaceId();
        assertCode(call(owner, "POST", "/api/auth/workspaces/" + secondWorkspace + "/exports/" + workspaceExport + "/download", null), 404, "GEN-031");
        // 같은 범위여도 남이 만든 묶음은 없는 것과 같다
        User admin = userRepository.save(User.localUser("admin@http.com", "e", "관리자"));
        membershipRepository.save(WorkspaceMembership.member(org.id(), admin.getId(), WorkspaceRole.ADMIN));
        assertCode(call(admin, "POST", workspaceBase + "/" + workspaceExport + "/download", null), 404, "GEN-031");
        assertCode(call(admin, "POST", projectBase + "/" + projectExport + "/download", null), 404, "GEN-031");
    }

    @Test
    @DisplayName("부스 기기: 등록 201(연결 코드) → 목록(코드 없음) → 코드 재발급 → 회수(REVOKED, 재발급은 403 BOOTH-003). 이름이 비면 400, 없는 기기는 404")
    void boothDevices() {
        String eventId = publishedEvent("http-booth");

        JsonNode created = data(call(owner, "POST", "/api/auth/events/" + eventId + "/booth-devices", Map.of("name", "  입구 부스 ")), 201);
        String deviceId = created.path("deviceId").asString();
        assertThat(created.path("name").asString()).isEqualTo("입구 부스");
        assertThat(created.path("status").asString()).isEqualTo("PENDING_PAIRING");
        assertThat(created.path("pairingCode").asString()).matches("[A-Z2-7]{4}-[A-Z2-7]{4}");
        assertThat(OffsetDateTime.parse(created.path("pairingExpiresAt").asString())).isAfter(OffsetDateTime.now());
        assertThat(created.has("lastSeenAt")).isFalse();
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/booth-devices", Map.of("name", " ")), 400, "GEN-003");
        assertCode(call(owner, "POST", "/api/auth/events/" + eventId + "/booth-devices", Map.of("name", "가".repeat(51))), 400, "GEN-003");

        JsonNode listed = data(call(owner, "GET", "/api/auth/events/" + eventId + "/booth-devices", null), 200);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("deviceId").asString()).isEqualTo(deviceId);
        assertThat(listed.get(0).has("pairingCode")).isFalse();

        JsonNode reissued = data(call(owner, "POST", "/api/auth/booth-devices/" + deviceId + "/pairing-codes", null), 200);
        assertThat(reissued.path("pairingCode").asString()).matches("[A-Z2-7]{4}-[A-Z2-7]{4}").isNotEqualTo(created.path("pairingCode").asString());
        // 이전 코드는 닫혔다 — 새 코드만 교환된다
        assertCode(redeem(created.path("pairingCode").asString()), 400, "BOOTH-001");
        assertThat(data(redeem(reissued.path("pairingCode").asString()), 200).path("deviceId").asString()).isEqualTo(deviceId);
        assertThat(data(call(owner, "GET", "/api/auth/events/" + eventId + "/booth-devices", null), 200).get(0).path("status").asString())
                .isEqualTo("ACTIVE");

        JsonNode revoked = data(call(owner, "POST", "/api/auth/booth-devices/" + deviceId + "/revoke", null), 200);
        assertThat(revoked.path("status").asString()).isEqualTo("REVOKED");
        assertThat(revoked.has("pairingCode")).isFalse();
        assertCode(call(owner, "POST", "/api/auth/booth-devices/" + deviceId + "/pairing-codes", null), 403, "BOOTH-003");
        assertCode(call(owner, "POST", "/api/auth/booth-devices/NoSuchDevice/pairing-codes", null), 404, "GEN-031");
        assertCode(call(owner, "POST", "/api/auth/booth-devices/NoSuchDevice/revoke", null), 404, "GEN-031");

        User stranger = userRepository.save(User.localUser("stranger@http.com", "e", "남"));
        assertCode(call(stranger, "GET", "/api/auth/events/" + eventId + "/booth-devices", null), 404, "GEN-031");
        assertCode(call(stranger, "POST", "/api/auth/booth-devices/" + deviceId + "/revoke", null), 404, "GEN-031");
    }

    @Test
    @DisplayName("감사 로그: 공간 OWNER 가 최신순 50개씩 nextCursor 로 이어 받는다 — 행동한 사람 이름·행사 id·세부가 실리고, 잘못된 커서는 400 GEN-002")
    void workspaceAuditLogs() {
        String eventId = publishedEvent("http-audit");
        Event event = eventRepository.findByPublicId(eventId).orElseThrow();
        for (int i = 0; i < 55; i++) {
            auditLogService.record(i % 2 == 0 ? owner.getId() : null, org.id(), i % 3 == 0 ? event.getId() : null, "TEST_ACTION", "TEST",
                    "t" + i, i == 54 ? Map.of("n", i) : Map.of());
        }
        // 다른 공간의 기록은 섞이지 않는다
        auditLogService.record(owner.getId(), org.id() + 9_999, null, "OTHER_WORKSPACE", "TEST", "x", null);
        entityManager.flush();
        String base = "/api/auth/workspaces/" + org.workspaceId() + "/audit-logs";

        JsonNode first = data(call(owner, "GET", base, null), 200);
        assertThat(first.path("items")).hasSize(50);
        JsonNode newest = first.path("items").get(0);
        assertThat(newest.path("action").asString()).isEqualTo("TEST_ACTION");
        assertThat(newest.path("targetId").asString()).isEqualTo("t54");
        assertThat(newest.path("actorName").asString()).isEqualTo("오너");
        assertThat(newest.path("eventId").asString()).isEqualTo(eventId);
        assertThat(newest.path("detail").asString()).isEqualTo("{\"n\":54}");
        assertThat(newest.path("createdAt").asString()).isNotBlank();
        JsonNode system = first.path("items").get(1);            // t53 — 행위자·행사·세부가 없다
        assertThat(system.has("actorName")).isFalse();
        assertThat(system.has("eventId")).isFalse();
        assertThat(system.has("detail")).isFalse();

        JsonNode second = data(call(owner, "GET", base + "?cursor=" + first.path("nextCursor").asString(), null), 200);
        assertThat(second.has("nextCursor")).isFalse();
        List<String> all = new ArrayList<>();
        for (JsonNode pageItems : List.of(first.path("items"), second.path("items"))) {
            pageItems.forEach(item -> all.add(item.path("action").asString() + ":" + item.path("targetId").asString()));
        }
        // 두 쪽을 이으면 빠지거나 겹치는 것 없이 최신순이다(앞의 55개가 방금 남긴 기록, 그 뒤는 행사를 만들며 남은 기록)
        assertThat(all.subList(0, 55)).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(0, 54).mapToObj(i -> "TEST_ACTION:t" + (54 - i)).toList());
        assertThat(all).doesNotContain("OTHER_WORKSPACE:x").contains("EVENT_PUBLISHED:" + eventId, "EVENT_CREATED:" + eventId);
        assertThat(all).hasSize(jdbcTemplate.queryForObject("select count(*) from audit_log where workspace_id = ?", Integer.class, org.id()));
        assertThat(data(call(owner, "GET", base + "?cursor=%20", null), 200).path("items")).hasSize(50);

        assertCode(call(owner, "GET", base + "?cursor=abc", null), 400, "GEN-002");
        User stranger = userRepository.save(User.localUser("stranger@http.com", "e", "남"));
        assertCode(call(stranger, "GET", base, null), 404, "GEN-031");
    }

    @Test
    @DisplayName("감사 로그(플랫폼): ADMIN 은 모든 공간의 기록을 최신순으로 본다 — 일반 사용자는 403. 세부는 2,000자에서 자른다")
    void platformAuditLogs() {
        auditLogService.record(owner.getId(), org.id(), null, "FIRST", "TEST", "a", Map.of("text", "가".repeat(3000)));
        auditLogService.record(null, null, null, "SECOND", null, null, null);
        entityManager.flush();
        User admin = userRepository.save(User.localUser("platform@http.com", "e", "플랫폼"));
        entityManager.flush();
        jdbcTemplate.update("update users set user_role = 'ROLE_ADMIN' where public_id = ?", admin.getPublicId());
        entityManager.clear();
        String adminToken = "Bearer " + jwtTokenService.createAccessToken(admin.getPublicId(), UserRole.ROLE_ADMIN, UserStatus.ACTIVE).value();

        JsonNode page = data(mvc.get().uri("/api/admin/audit-logs").header(HttpHeaders.AUTHORIZATION, adminToken).exchange(), 200);
        assertThat(page.path("items").get(0).path("action").asString()).isEqualTo("SECOND");
        assertThat(page.path("items").get(0).has("targetType")).isFalse();
        assertThat(page.path("items").get(1).path("action").asString()).isEqualTo("FIRST");
        assertThat(page.path("items").get(1).path("detail").asString()).hasSize(2000).startsWith("{\"text\":\"가가");
        AuditLog newest = auditLogRepository.findAll().stream().max(java.util.Comparator.comparing(AuditLog::getId)).orElseThrow();
        assertThat(data(mvc.get().uri("/api/admin/audit-logs?cursor=" + newest.getId()).header(HttpHeaders.AUTHORIZATION, adminToken).exchange(), 200)
                .path("items").get(0).path("action").asString()).isEqualTo("FIRST");
        assertCode(mvc.get().uri("/api/admin/audit-logs?cursor=1.5").header(HttpHeaders.AUTHORIZATION, adminToken).exchange(), 400, "GEN-002");

        assertThat(call(owner, "GET", "/api/admin/audit-logs", null)).hasStatus(403);
    }

    // ── helpers ──────────────────────────────

    private String publishedEvent(String slug) {
        return eventSetup.publishedEvent(owner, org.workspaceId(), EventFixtures.settings("게시한 행사", slug),
                EventSetup.with(EventFixtures.publishable(frameVersionId), "boothEnabled", true)).eventId();
    }

    private ComposeJob donePhoto(Event event, String key) {
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        ComposeJob job = composeJobRepository.save(ComposeJob.forParticipant(participant.getId(), "uploads/events/e/", 1L, key,
                List.of("a", "b", "c", "d"), ComposeFixtures.spec(), event.getId(), null, null, 41L));
        composeJobRepository.markDone(job.getId(), "uploads/events/e/results/" + key + ".jpg", null, null, ComposeStatus.PENDING, ComposeStatus.DONE);
        return job;
    }

    private MvcTestResult call(User user, String method, String uri, Object body) {
        var request = mvc.method(HttpMethod.valueOf(method)).uri(java.net.URI.create(encode(uri)));
        if (user != null) {
            request = request.header(HttpHeaders.AUTHORIZATION, com.harucut.support.AccessCookies.bearer(jwtTokenService, user));
        }
        if (body != null) {
            request = request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return request.exchange();
    }

    // 쿼리의 '+'(시간대 오프셋)가 공백으로 읽히지 않게
    private static String encode(String uri) {
        return uri.replace("+", "%2B");
    }

    private MvcTestResult redeem(String code) {
        return mvc.post().uri("/api/public/booth-pairings/redeem").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("code", code))).exchange();
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        for (JsonNode node : array) {
            if (value.equals(node.path(field).asString())) {
                return node;
            }
        }
        return null;
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asString()));
        return values;
    }
}
