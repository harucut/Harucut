package com.harucut.event;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.ErrorCode;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.entity.Entitlement;
import com.harucut.entitlement.enums.Feature;
import com.harucut.entitlement.exception.EntitlementErrorCode;
import com.harucut.entitlement.repository.EntitlementRepository;
import com.harucut.event.dto.EffectiveSettingsResponse;
import com.harucut.event.dto.EventPatchRequest;
import com.harucut.event.dto.EventResponse;
import com.harucut.event.entity.Event;
import com.harucut.event.entity.EventGrant;
import com.harucut.event.enums.EventKind;
import com.harucut.event.enums.EventStatus;
import com.harucut.event.enums.OperationPermission;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.event.exception.EventErrorCode;
import com.harucut.event.repository.EventFrameRepository;
import com.harucut.event.repository.EventGrantRepository;
import com.harucut.event.repository.EventRepository;
import com.harucut.event.service.EventGrantService;
import com.harucut.event.service.EventService;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.dto.FrameCreateRequest;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.service.FrameService;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.project.dto.ProjectDtos;
import com.harucut.project.exception.ProjectErrorCode;
import com.harucut.project.service.ProjectService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import com.harucut.support.ComposeFixtures;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.ThrowableAssert;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.Mockito;
import org.mockito.AdditionalAnswers;
import org.springframework.dao.DataIntegrityViolationException;
import org.mockito.ArgumentMatchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.harucut.support.ApiAssertions.assertCode;
import static com.harucut.support.EventFixtures.settings;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * 행사 설정 저장·게시 검사·복제·권한의 갈래를 실제 JPA 로 하나씩 고정한다(EventFlowIntegrationTest 가 큰 흐름을 본다).
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("행사 설정·게시 규칙 — 통합")
class EventSettingsRulesIntegrationTest {

    @Autowired private EventSetup eventSetup;
    @Autowired private EventService eventService;
    @Autowired private EventGrantService eventGrantService;
    @Autowired private com.harucut.event.service.PublicEventService publicEventService;
    @Autowired private EventRepository eventRepository;
    @Autowired private EventGrantRepository grantRepository;
    @Autowired private EventFrameRepository eventFrameRepository;
    @Autowired private ProjectService projectService;
    @Autowired private FrameService frameService;
    @Autowired private FrameVersionService frameVersionService;
    @Autowired private EntitlementRepository entitlementRepository;
    @Autowired private WorkspaceMembershipRepository membershipRepository;
    @Autowired private ParticipantRepository participantRepository;
    @Autowired private ComposeJobRepository composeJobRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManager entityManager;

    @MockitoBean private FileStorageService fileStorageService;

    private User owner;
    private EventSetup.Org org;

    @BeforeEach
    void setUp() {
        owner = userRepository.save(User.localUser("owner@rules.com", "encoded", "오너"));
        org = eventSetup.organization(owner, "웨딩팀");
    }

    // ── 이름·주소 ──────────────────────

    @Test
    @DisplayName("이름: 앞뒤 공백을 떼고 저장한다 — 없거나 비었거나 100자를 넘으면 GEN-002(만들 때·고칠 때·복제할 때 모두)")
    void nameRules() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("  봄 행사  ", "name-rules"));
        assertThat(created.settings().name()).isEqualTo("봄 행사");
        assertThat(patch(created, Map.of("name", "  " + "가".repeat(100) + " ")).settings().name()).isEqualTo("가".repeat(100));

        for (String bad : new String[]{"", "   ", "가".repeat(101)}) {
            assertCode(() -> patch(current(created), Map.of("name", bad)), GlobalErrorCode.INVALID_INPUT_VALUE);
            assertCode(() -> eventService.create(owner.getPublicId(), org.workspaceId(), settings(bad, "name-bad")),
                    GlobalErrorCode.INVALID_INPUT_VALUE);
            assertCode(() -> eventService.cloneEvent(owner.getPublicId(), created.eventId(), bad, "name-clone"),
                    GlobalErrorCode.INVALID_INPUT_VALUE);
        }
        assertCode(() -> patchNull(current(created), "name"), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> eventService.create(owner.getPublicId(), org.workspaceId(), settings(null, "name-null")),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(eventRepository.existsBySlug("name-bad")).isFalse();
        assertThat(eventRepository.existsBySlug("name-clone")).isFalse();
    }

    @Test
    @DisplayName("주소(slug): 게시 전에는 바꿀 수 있다(같은 값은 그대로) — 형식이 틀리면 GEN-002, 남이 쓰는 주소면 EVENT-004")
    void slugChangeBeforePublish() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "slug-old"));
        eventService.create(owner.getPublicId(), org.workspaceId(), settings("다른 행사", "slug-taken"));

        EventResponse same = patch(created, Map.of("slug", "slug-old"));
        assertThat(same.joinUrlPath()).isEqualTo("/e/slug-old");
        EventResponse changed = patch(same, Map.of("slug", "slug-new"));
        assertThat(changed.joinUrlPath()).isEqualTo("/e/slug-new");
        assertThat(changed.settings().slug()).isEqualTo("slug-new");
        assertThat(eventRepository.existsBySlug("slug-old")).isFalse();

        assertCode(() -> patch(changed, Map.of("slug", "slug-taken")), EventErrorCode.SLUG_TAKEN);
        for (String bad : new String[]{"ab", "a".repeat(41), "Upper-Case", "under_score", "한글-주소", "has space"}) {
            assertCode(() -> patch(changed, Map.of("slug", bad)), GlobalErrorCode.INVALID_INPUT_VALUE);
            assertCode(() -> eventService.create(owner.getPublicId(), org.workspaceId(), settings("새 행사", bad)),
                    GlobalErrorCode.INVALID_INPUT_VALUE);
        }
        assertCode(() -> patchNull(changed, "slug"), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> eventService.create(owner.getPublicId(), org.workspaceId(), settings("새 행사", null)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        // 경계: 3자·40자는 된다
        assertThat(patch(changed, Map.of("slug", "abc")).joinUrlPath()).isEqualTo("/e/abc");
        assertThat(eventService.create(owner.getPublicId(), org.workspaceId(), settings("긴 주소", "a".repeat(40))).joinUrlPath())
                .isEqualTo("/e/" + "a".repeat(40));
    }

    @Test
    @DisplayName("주소(slug): 게시한 행사는 바꿀 수 없다(GEN-002 — 배포한 링크·QR) — 같은 값을 다시 보내는 것은 된다. 복제의 주소도 비어 있어야 한다(EVENT-004)")
    void slugLockedAfterPublish() {
        EventResponse published = publishedEvent("slug-live");

        assertCode(() -> patch(published, Map.of("slug", "slug-moved")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(patch(published, Map.of("slug", "slug-live")).joinUrlPath()).isEqualTo("/e/slug-live");
        assertCode(() -> eventService.cloneEvent(owner.getPublicId(), published.eventId(), "복제", "slug-live"), EventErrorCode.SLUG_TAKEN);
        assertCode(() -> eventService.cloneEvent(owner.getPublicId(), published.eventId(), "복제", "X"), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    // ── 일정·종류 ──────────────────────

    @Test
    @DisplayName("일정: 종료는 시작보다 뒤여야 한다(같은 시각도 GEN-002) — 한쪽만 보내면 저장된 다른 쪽과 견주고, null 로 지운다")
    void schedule() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "schedule-1"));
        OffsetDateTime start = OffsetDateTime.now().plusDays(1).withNano(0);

        EventResponse scheduled = patch(created, Map.of("captureStartsAt", start.toString(), "captureEndsAt", start.plusHours(3).toString()));
        assertThat(scheduled.settings().captureStartsAt().toInstant()).isEqualTo(start.toInstant());
        assertThat(scheduled.settings().captureEndsAt().toInstant()).isEqualTo(start.plusHours(3).toInstant());

        assertCode(() -> patch(scheduled, Map.of("captureEndsAt", start.toString())), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(scheduled, Map.of("captureEndsAt", start.minusMinutes(1).toString())), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(scheduled, Map.of("captureStartsAt", start.plusHours(3).toString())), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> eventService.create(owner.getPublicId(), org.workspaceId(), new com.harucut.event.dto.EventSettings("거꾸로", "schedule-bad",
                start, start.minusHours(1), null, null, null, null, null, null, null, null, null, null, null)), GlobalErrorCode.INVALID_INPUT_VALUE);

        EventResponse startCleared = patchNull(scheduled, "captureStartsAt");
        assertThat(startCleared.settings().captureStartsAt()).isNull();
        assertThat(startCleared.settings().captureEndsAt()).isNotNull();
        // 시작이 없으면 종료를 아무 때로나 둘 수 있다
        assertThat(patch(startCleared, Map.of("captureEndsAt", start.minusDays(5).toString())).settings().captureEndsAt().toInstant())
                .isEqualTo(start.minusDays(5).toInstant());
        // 다른 필드만 저장하면 일정은 그대로다
        EventResponse renamed = patch(current(created), Map.of("name", "이름만"));
        assertThat(renamed.settings().captureEndsAt().toInstant()).isEqualTo(start.minusDays(5).toInstant());
        assertThat(eventService.effectiveSettings(owner.getPublicId(), created.eventId()).sources())
                .containsEntry("captureEndsAt", "EVENT").doesNotContainKey("captureStartsAt");
    }

    @Test
    @DisplayName("종류: 초안에서는 바꿀 수 있고 null 로 보내면 SCHEDULED — 게시 뒤에는 같은 값만 받는다")
    void kind() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "kind-1"));

        EventResponse alwaysOn = patch(created, Map.of("kind", "ALWAYS_ON"));
        assertThat(alwaysOn.settings().kind()).isEqualTo(EventKind.ALWAYS_ON);
        EventResponse reset = patchNull(alwaysOn, "kind");
        assertThat(reset.settings().kind()).isEqualTo(EventKind.SCHEDULED);

        EventResponse published = publishedEvent("kind-live");
        assertThat(patch(published, Map.of("kind", "SCHEDULED")).settings().kind()).isEqualTo(EventKind.SCHEDULED);
        assertCode(() -> patch(current(published), Map.of("kind", "ALWAYS_ON")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(current(published), Map.of("kind", "WEEKLY")), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    // ── 상속 값·컬럼 ──────────────────────

    @Test
    @DisplayName("직접 값을 바꾼 필드만 컬럼에 반영된다 — 다른 필드를 저장해도 그사이 바뀐 공간 기본값이 끌려 들어오지 않고, null 로 지우면 그때 상위 값을 따른다")
    void onlyTouchedColumnsFollowDefaults() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "columns-1"));
        assertThat(column(created, "timezone")).isEqualTo("Asia/Seoul");
        projectService.patchWorkspaceDefaults(owner.getPublicId(), org.workspaceId(), objectMapper.valueToTree(Map.of(
                "timezone", "Asia/Tokyo", "boothEnabled", true, "byodEnabled", false, "resultRetentionDays", 90)));

        EventResponse renamed = patch(created, Map.of("name", "이름만 바꿈"));
        assertThat(column(renamed, "timezone")).isEqualTo("Asia/Seoul");
        assertThat(column(renamed, "booth_enabled")).isEqualTo(false);
        assertThat(column(renamed, "byod_enabled")).isEqualTo(true);
        assertThat(column(renamed, "result_retention_days")).isEqualTo(30);
        // 응답의 설정은 「지금 게시하면 들어갈 값」이라 공간 기본값이 보인다
        assertThat(renamed.settings().timezone()).isEqualTo("Asia/Tokyo");

        EventResponse tz = patch(renamed, Map.of("timezone", "Europe/Paris"));
        assertThat(column(tz, "timezone")).isEqualTo("Europe/Paris");
        assertThat(column(tz, "booth_enabled")).isEqualTo(false);
        EventResponse booth = patchNull(tz, "boothEnabled");                 // 직접 값 없음 → 공간 기본값(true)
        assertThat(column(booth, "booth_enabled")).isEqualTo(true);
        assertThat(column(booth, "byod_enabled")).isEqualTo(true);
        EventResponse byod = patchNull(booth, "byodEnabled");                // → 공간 기본값(false)
        assertThat(column(byod, "byod_enabled")).isEqualTo(false);
        EventResponse retention = patch(byod, Map.of("resultRetentionDays", 45));
        assertThat(column(retention, "result_retention_days")).isEqualTo(45);
        EventResponse tzInherited = patchNull(retention, "timezone");
        assertThat(column(tzInherited, "timezone")).isEqualTo("Asia/Tokyo");

        EffectiveSettingsResponse effective = eventService.effectiveSettings(owner.getPublicId(), created.eventId());
        assertThat(effective.sources()).containsEntry("timezone", "WORKSPACE").containsEntry("boothEnabled", "WORKSPACE")
                .containsEntry("resultRetentionDays", "EVENT").containsEntry("name", "EVENT").containsEntry("slug", "EVENT")
                .doesNotContainKeys("projectId", "captureStartsAt", "captureEndsAt");
        assertCode(() -> patch(tzInherited, Map.of("timezone", "Mars/Base")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(tzInherited, Map.of("resultRetentionDays", "many")), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    @Test
    @DisplayName("보관 일수: 이용권 상한을 넘으면 GEN-002(상한과 같으면 된다) — 늘리면 이미 찍은 결과의 보관 기한도 늘고, 줄이면 그대로다")
    void retentionCapAndExtension() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "retention-1"));
        Event event = eventRepository.findByPublicId(created.eventId()).orElseThrow();
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        ComposeJob job = composeJobRepository.save(ComposeJob.forParticipant(participant.getId(), "uploads/events/e/", 1L, "k1",
                List.of("a", "b", "c", "d"), ComposeFixtures.spec(), event.getId(), null, null, 30L));
        entityManager.flush();
        // 접수 때 굳은 약정 — 만든 시각 + 30일
        jdbcTemplate.update("update compose_job set retain_until = timestampadd(DAY, 30, created_at) where compose_job_id = ?", job.getId());
        LocalDateTime before = retainUntil(job);

        EventResponse same = patch(created, Map.of("resultRetentionDays", 30));
        assertThat(retainUntil(job)).isEqualTo(before);
        EventResponse longer = patch(same, Map.of("resultRetentionDays", 60));
        assertThat(retainUntil(job)).isEqualTo(before.plusDays(30));
        EventResponse shorter = patch(longer, Map.of("resultRetentionDays", 10));
        assertThat(retainUntil(job)).isEqualTo(before.plusDays(30));       // 약속한 기간을 소급해 줄이지 않는다

        // 행사 범위 이용권(공간 범위보다 먼저 적용된다) — 보관 상한 40일
        LocalDateTime now = LocalDateTime.now();
        entitlementRepository.save(Entitlement.manual(org.id(), event.getId(),
                new Contract.Terms(100, 40, null, null, EnumSet.allOf(Feature.class)), now.minusDays(1), now.plusDays(30), null, "상한"));
        assertThat(patch(shorter, Map.of("resultRetentionDays", 40)).settings().resultRetentionDays()).isEqualTo(40);
        assertCode(() -> patch(current(created), Map.of("resultRetentionDays", 41)), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(current(created), Map.of("resultRetentionDays", 0)), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    // ── 프로젝트 ──────────────────────

    @Test
    @DisplayName("프로젝트: 같은 공간의 보관되지 않은 프로젝트로만 옮긴다 — 다른 공간·없는 프로젝트는 GEN-002, 보관된 프로젝트는 PROJECT-001, 게시 뒤에는 PROJECT-002")
    void projectAssignment() {
        String spring = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("봄", null)).projectId();
        String archived = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("지난", null)).projectId();
        projectService.patch(owner.getPublicId(), archived, objectMapper.valueToTree(Map.of("archived", true)));
        User other = userRepository.save(User.localUser("other@rules.com", "e", "남"));
        String foreign = projectService.create(other.getPublicId(), eventSetup.organization(other, "다른 팀").workspaceId(),
                new ProjectDtos.CreateRequest("남의 프로젝트", null)).projectId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "project-1"));

        assertCode(() -> patch(created, Map.of("projectId", foreign)), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(created, Map.of("projectId", "NoSuchProjct")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> patch(created, Map.of("projectId", archived)), ProjectErrorCode.PROJECT_ARCHIVED);

        EventResponse assigned = patch(created, Map.of("projectId", spring));
        assertThat(assigned.settings().projectId()).isEqualTo(spring);
        assertThat(eventService.effectiveSettings(owner.getPublicId(), created.eventId()).sources()).containsEntry("projectId", "EVENT");
        // 프로젝트가 보관돼도 이미 그 프로젝트인 행사는 같은 값을 다시 보낼 수 있고, 뺄 수 있다
        projectService.patch(owner.getPublicId(), spring, objectMapper.valueToTree(Map.of("archived", true)));
        assertThat(patch(assigned, Map.of("projectId", spring)).settings().projectId()).isEqualTo(spring);
        assertCode(() -> eventService.cloneEvent(owner.getPublicId(), created.eventId(), "복제", "project-clone"),
                ProjectErrorCode.PROJECT_ARCHIVED);
        EventResponse removed = patchNull(current(created), "projectId");
        assertThat(removed.settings().projectId()).isNull();

        EventResponse published = publishedEvent("project-live");
        String fall = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("가을", null)).projectId();
        assertCode(() -> patch(published, Map.of("projectId", fall)), ProjectErrorCode.EVENT_PUBLISHED);
        assertThat(patchNull(published, "projectId").settings().projectId()).isNull();   // 원래 없던 것을 null 로 — 바뀐 것이 없다
    }

    @Test
    @DisplayName("프로젝트 기본값은 행사를 프로젝트에 넣는 순간 컬럼에 반영되고, 복제본은 같은 프로젝트·참가 방식·보관 일수·초안을 가져가되 일정·게시 상태는 가져가지 않는다")
    void projectDefaultsAndClone() {
        String projectId = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("봄", null)).projectId();
        projectService.patch(owner.getPublicId(), projectId, objectMapper.valueToTree(Map.of(
                "brandDefaults", Map.of("boothEnabled", true, "resultRetentionDays", 14))));
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("원본", "clone-src"));
        assertThat(column(created, "booth_enabled")).isEqualTo(false);

        EventResponse assigned = patch(created, Map.of("projectId", projectId));
        assertThat(column(assigned, "booth_enabled")).isEqualTo(true);
        assertThat(column(assigned, "result_retention_days")).isEqualTo(14);
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        Map<String, Object> publishable = new HashMap<>(EventFixtures.publishable(frameVersionId));
        publishable.put("captureEndsAt", OffsetDateTime.now().plusDays(3).toString());
        patch(assigned, publishable);
        EventResponse live = eventService.publish(owner.getPublicId(), created.eventId());

        EventResponse copy = eventService.cloneEvent(owner.getPublicId(), created.eventId(), "  복제본 ", "clone-dst");

        assertThat(copy.status()).isEqualTo(EventStatus.DRAFT);
        assertThat(copy.currentExperienceVersion()).isNull();
        assertThat(copy.hasUnpublishedChanges()).isNull();
        assertThat(copy.settings().name()).isEqualTo("복제본");
        assertThat(copy.settings().projectId()).isEqualTo(projectId);
        assertThat(copy.settings().captureEndsAt()).isNull();
        assertThat(copy.settings().frames()).isEqualTo(live.settings().frames());
        assertThat(copy.settings().consentItems()).isEqualTo(live.settings().consentItems());
        assertThat(column(copy, "booth_enabled")).isEqualTo(true);
        assertThat(column(copy, "result_retention_days")).isEqualTo(14);
        // 만든 사람에게 사진 권한 넷, 감사에는 원본이 남는다
        Event copied = eventRepository.findByPublicId(copy.eventId()).orElseThrow();
        assertThat(grantRepository.findByEventIdAndUserId(copied.getId(), owner.getId()).orElseThrow().getPermissions())
                .containsExactlyInAnyOrderElementsOf(PhotoPermission.all());
        entityManager.flush();
        assertThat(jdbcTemplate.queryForObject("select detail from audit_log where action = 'EVENT_CLONED' and target_id = ?",
                String.class, copy.eventId())).contains(created.eventId());
    }

    // ── 누가 만들고 고치는가 ──────────────────────

    @Test
    @DisplayName("운영 담당(OPERATOR): MANAGE_EVENT 를 받은 프로젝트 안에서만 만들고 복제한다 — 프로젝트 없이·다른 프로젝트·다른 공간 프로젝트는 GEN-021, 프로젝트는 못 옮긴다. 만든 사람 사진 권한 행은 생기지 않고 목록에는 운영하는 행사만 보인다")
    void operatorCreatesOnlyInsideGrantedProject() {
        User operator = member("operator@rules.com", WorkspaceRole.OPERATOR);
        String granted = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("맡은 프로젝트", null)).projectId();
        String photosOnly = projectService.create(owner.getPublicId(), org.workspaceId(), new ProjectDtos.CreateRequest("사진만", null)).projectId();
        projectService.putMember(owner.getPublicId(), granted, operator.getPublicId(),
                new ProjectDtos.MemberRequest(EnumSet.of(OperationPermission.MANAGE_EVENT), Set.of()));
        projectService.putMember(owner.getPublicId(), photosOnly, operator.getPublicId(),
                new ProjectDtos.MemberRequest(EnumSet.of(OperationPermission.MANAGE_BOOTH), EnumSet.of(PhotoPermission.VIEW_PHOTOS)));
        User other = userRepository.save(User.localUser("other@rules.com", "e", "남"));
        String foreign = projectService.create(other.getPublicId(), eventSetup.organization(other, "다른 팀").workspaceId(),
                new ProjectDtos.CreateRequest("남의 프로젝트", null)).projectId();
        EventResponse ownersEvent = eventService.create(owner.getPublicId(), org.workspaceId(), settings("오너 행사", "op-owner"));

        assertCode(() -> eventService.create(operator.getPublicId(), org.workspaceId(), settings("프로젝트 없음", "op-none")), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> eventService.create(operator.getPublicId(), org.workspaceId(), settings("권한 없는 프로젝트", "op-photos", photosOnly)), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> eventService.create(operator.getPublicId(), org.workspaceId(), settings("다른 공간", "op-foreign", foreign)), GlobalErrorCode.FORBIDDEN);

        EventResponse created = eventService.create(operator.getPublicId(), org.workspaceId(), settings("맡은 행사", "op-granted", granted));
        Event event = eventRepository.findByPublicId(created.eventId()).orElseThrow();
        assertThat(grantRepository.findByEventIdAndUserId(event.getId(), operator.getId())).isEmpty();
        assertThat(eventService.list(operator.getPublicId(), org.workspaceId())).extracting(EventResponse::eventId)
                .containsExactly(created.eventId());
        assertThat(eventService.list(owner.getPublicId(), org.workspaceId())).extracting(EventResponse::eventId)
                .containsExactlyInAnyOrder(created.eventId(), ownersEvent.eventId());

        // 프로젝트를 옮기거나 빼는 것은 OWNER·ADMIN 만 — 같은 값을 다시 보내는 것은 된다
        assertCode(() -> patchAs(operator, created, Map.of("projectId", photosOnly)), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> eventService.patch(operator.getPublicId(), created.eventId(), new EventPatchRequest(created.settingsVersion(),
                objectMapper.createObjectNode().putNull("projectId"))), GlobalErrorCode.FORBIDDEN);
        assertThat(patchAs(operator, created, Map.of("projectId", granted, "name", "이름 바꿈")).settings().name()).isEqualTo("이름 바꿈");

        EventResponse copy = eventService.cloneEvent(operator.getPublicId(), created.eventId(), "복제", "op-clone");
        assertThat(copy.settings().projectId()).isEqualTo(granted);
        assertThat(grantRepository.findByEventIdAndUserId(eventRepository.findByPublicId(copy.eventId()).orElseThrow().getId(),
                operator.getId())).isEmpty();

        // 행사에서만 MANAGE_EVENT 를 받은 운영 담당은 그 행사를 고칠 수 있지만 복제는 못 한다(복제본을 운영할 프로젝트 권한이 없다)
        eventGrantService.assignOperator(owner.getPublicId(), ownersEvent.eventId(), operator.getPublicId(), EnumSet.of(OperationPermission.MANAGE_EVENT));
        assertThat(patchAs(operator, ownersEvent, Map.of("name", "운영 담당이 고침")).settings().name()).isEqualTo("운영 담당이 고침");
        assertCode(() -> eventService.cloneEvent(operator.getPublicId(), ownersEvent.eventId(), "복제", "op-clone-2"), GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("테마 권한만 있는 디자이너: theme·frames 만 고친다(다른 키가 하나라도 섞이면 GEN-021, 아무것도 저장하지 않는다) — 열람(VIEWER) 멤버는 행사가 없는 것처럼 404")
    void themeOnlyPatch() {
        User designer = member("designer@rules.com", WorkspaceRole.DESIGNER);
        User viewer = member("viewer@rules.com", WorkspaceRole.VIEWER);
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "theme-only"));

        EventResponse themed = patchAs(designer, created, Map.of("theme", Map.of("copy", Map.of("welcome", "어서 오세요"))));
        assertThat(themed.settings().theme().copy().welcome()).isEqualTo("어서 오세요");
        assertThatThrownBy(() -> patchAs(designer, themed, Map.of("theme", Map.of("copy", Map.of("welcome", "바뀌면 안 됨")), "name", "이름", "boothEnabled", true)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.FORBIDDEN);
                    assertThat(e.getMessage()).contains("[boothEnabled, name]");
                });
        assertThat(eventService.get(owner.getPublicId(), created.eventId()).settings().theme().copy().welcome()).isEqualTo("어서 오세요");
        assertCode(() -> eventService.publish(designer.getPublicId(), created.eventId()), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> eventService.pause(designer.getPublicId(), created.eventId()), GlobalErrorCode.FORBIDDEN);

        assertCode(() -> eventService.get(viewer.getPublicId(), created.eventId()), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> patchAs(viewer, themed, Map.of("name", "열람자")), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("사진 권한만 받은 운영 담당은 행사를 볼 수는 있지만 설정은 못 고친다(GEN-021) — 없는 행사는 404")
    void photoOnlyOperatorCannotPatch() {
        User operator = member("photo-op@rules.com", WorkspaceRole.OPERATOR);
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "photo-only"));
        Event event = eventRepository.findByPublicId(created.eventId()).orElseThrow();
        grantRepository.save(new EventGrant(event.getId(), operator.getId(), EnumSet.of(PhotoPermission.VIEW_PHOTOS), owner.getId()));

        assertCode(() -> patchAs(operator, created, Map.of("name", "못 고침")), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> eventService.get(operator.getPublicId(), created.eventId()), GlobalErrorCode.FORBIDDEN);
        assertThat(eventService.list(operator.getPublicId(), org.workspaceId())).isEmpty();
        assertCode(() -> eventService.get(owner.getPublicId(), "NoSuchEvent1"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> eventService.requireOperable(owner.getPublicId(), 987_654_321L), GlobalErrorCode.NOT_FOUND);
        assertThat(eventService.requireOperable(owner.getPublicId(), event.getId()).getPublicId()).isEqualTo(created.eventId());
        assertCode(() -> eventService.requireOperable(operator.getPublicId(), created.eventId()), GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("업체(ENTERPRISE) 공간에서는 행사를 만들거나 복제한 OWNER 에게도 사진 권한 행을 만들지 않는다")
    void enterpriseCreatorGetsNoGrant() {
        entityManager.flush();
        jdbcTemplate.update("update workspace set kind = 'ENTERPRISE' where workspace_id = ?", org.id());
        entityManager.clear();

        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("업체 행사", "enterprise-1"));
        EventResponse copy = eventService.cloneEvent(owner.getPublicId(), created.eventId(), "복제", "enterprise-2");

        for (EventResponse response : List.of(created, copy)) {
            Long eventId = eventRepository.findByPublicId(response.eventId()).orElseThrow().getId();
            assertThat(grantRepository.findByEventIdAndUserId(eventId, owner.getId())).isEmpty();
        }
    }

    // ── 저장·게시의 충돌 ──────────────────────

    @Test
    @DisplayName("저장 충돌: 옛 settingsVersion 이면 EVENT-005 와 지금 버전(data.currentSettingsVersion) — 읽은 뒤 다른 요청이 먼저 커밋했어도 EVENT-005 이고 덮어쓰지 않는다")
    void saveConflicts() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "conflict-1"));
        EventResponse renamed = patch(created, Map.of("name", "먼저 저장"));

        assertThatThrownBy(() -> patch(created, Map.of("name", "옛 화면")))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(EventErrorCode.SETTINGS_VERSION_CONFLICT);
                    assertThat(e.getData()).isEqualTo(Map.of("currentSettingsVersion", renamed.settingsVersion()));
                });

        // 이 트랜잭션이 행사를 읽은 뒤 다른 트랜잭션이 저장했다(JDBC 로 흉내) — 버전 대조는 통과하지만 쓰는 순간 진다
        jdbcTemplate.update("update event set settings_version = settings_version + 1, name = '남이 저장' where public_id = ?", created.eventId());
        assertCode(() -> patch(renamed, Map.of("name", "늦은 저장")), EventErrorCode.SETTINGS_VERSION_CONFLICT);
    }

    @Test
    @DisplayName("게시 충돌: 게시가 행사를 잠그고 다시 읽었을 때 그사이 다른 저장이 커밋돼 있으면 EVENT-005 — 발행본을 만들지 않는다")
    void publishConflict() {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "conflict-2"));
        patch(created, EventFixtures.publishable(frameVersionId));
        jdbcTemplate.update("update event set settings_version = settings_version + 1 where public_id = ?", created.eventId());

        assertCode(() -> eventService.publish(owner.getPublicId(), created.eventId()), EventErrorCode.SETTINGS_VERSION_CONFLICT);

        assertThat(eventFrameRepository.findAll()).isEmpty();
        assertThat(jdbcTemplate.queryForObject("select status from event where public_id = ?", String.class, created.eventId())).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("운영 상태: 일시 중지·재개·촬영 종료는 LIVE 에서만 — 게시 전·촬영 종료 뒤에는 EVENT-001 이고 감사에도 남지 않는다. 촬영 종료 뒤 재게시는 상태를 되돌리지 않는다")
    void transitionsNeedLive() {
        EventResponse draft = eventService.create(owner.getPublicId(), org.workspaceId(), settings("초안", "transition-1"));
        assertCode(() -> eventService.pause(owner.getPublicId(), draft.eventId()), EventErrorCode.CAPTURE_NOT_OPEN);
        assertCode(() -> eventService.resume(owner.getPublicId(), draft.eventId()), EventErrorCode.CAPTURE_NOT_OPEN);
        assertCode(() -> eventService.closeCapture(owner.getPublicId(), draft.eventId()), EventErrorCode.CAPTURE_NOT_OPEN);

        EventResponse live = publishedEvent("transition-2");
        assertThat(eventService.pause(owner.getPublicId(), live.eventId()).paused()).isTrue();
        assertThat(eventService.closeCapture(owner.getPublicId(), live.eventId()).status()).isEqualTo(EventStatus.CAPTURE_CLOSED);
        assertCode(() -> eventService.resume(owner.getPublicId(), live.eventId()), EventErrorCode.CAPTURE_NOT_OPEN);
        EventResponse republished = eventService.publish(owner.getPublicId(), live.eventId());
        assertThat(republished.status()).isEqualTo(EventStatus.CAPTURE_CLOSED);
        assertThat(republished.currentExperienceVersion()).isEqualTo(2);
        assertThat(republished.captureOpen()).isFalse();

        entityManager.flush();
        assertThat(jdbcTemplate.queryForList("select action from audit_log where target_id = ? order by audit_log_id", String.class, draft.eventId()))
                .containsExactly("EVENT_CREATED");
        assertThat(jdbcTemplate.queryForList("select action from audit_log where target_id = ? order by audit_log_id", String.class, live.eventId()))
                .containsExactly("EVENT_CREATED", "EVENT_SETTINGS_CHANGED", "EVENT_PUBLISHED", "EVENT_PAUSED", "EVENT_CAPTURE_CLOSED", "EVENT_PUBLISHED");
    }

    // ── 게시 검사 ──────────────────────

    @Test
    @DisplayName("게시 검사 — 참가 방식: 개인 휴대폰·부스를 둘 다 끄면 byodEnabled 위반, 하나라도 켜면 통과")
    void publishNeedsAChannel() {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "channel-1"));
        Map<String, Object> off = new HashMap<>(EventFixtures.publishable(frameVersionId));
        off.put("byodEnabled", false);
        EventResponse patched = patch(created, off);

        assertThat(violations(created.eventId())).containsExactly(Map.of("field", "byodEnabled", "reason", "개인 휴대폰·부스 중 하나 이상을 허용해야 한다"));

        patch(patched, Map.of("boothEnabled", true));
        assertThat(eventService.publish(owner.getPublicId(), created.eventId()).status()).isEqualTo(EventStatus.LIVE);
    }

    @Test
    @DisplayName("게시 검사 — 프레임을 하나도 넣지 않았으면 「하나 이상」 한 줄만 알린다(「기본 프레임 0개」를 덧붙이지 않는다)")
    void publishNeedsAFrame() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "frames-0"));
        Map<String, Object> noFrames = new HashMap<>(EventFixtures.publishable(eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId()));
        noFrames.put("frames", List.of());
        patch(created, noFrames);

        assertThat(violations(created.eventId())).filteredOn(v -> v.get("field").startsWith("frames"))
                .containsExactly(Map.of("field", "frames", "reason", "제공 프레임이 하나 이상 있어야 한다 — 기본 카탈로그로 대체하지 않는다"));
    }

    @Test
    @DisplayName("게시 검사 — 프레임: 빠진 칸·같은 발행본 두 번·없는 발행본·회수된 발행본·허용하지 않은 레이아웃·다른 공간 프레임·연결 없는 레이아웃·기본 프레임 0개를 한 번에 모두 알려 준다")
    void frameViolations() {
        Long classic = eventSetup.publishedFrame(owner, org.workspaceId(), "클래식").frameVersionId();
        Long grid = publishedFrame(owner, org.workspaceId(), FrameType.GRID).frameVersionId();
        var revokedFrame = eventSetup.publishedFrame(owner, org.workspaceId(), "회수될 프레임");
        frameVersionService.revoke(owner.getPublicId(), revokedFrame.frameId(), 1, "저작권 문의");
        User other = userRepository.save(User.localUser("other@rules.com", "e", "남"));
        Long foreign = eventSetup.publishedFrame(other, eventSetup.organization(other, "다른 팀").workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "frames-1"));

        List<Object> frames = new ArrayList<>();
        frames.add(Map.of("layoutType", "CLASSIC"));                                                   // [0] 발행본 id 없음
        frames.add(Map.of("frameVersionId", classic));                                                 // [1] 레이아웃 없음
        frames.add(Map.of("frameVersionId", classic, "layoutType", "CLASSIC"));                        // [2]
        frames.add(Map.of("frameVersionId", classic, "layoutType", "CLASSIC"));                        // [3] 같은 발행본 두 번
        frames.add(Map.of("frameVersionId", 987_654_321L, "layoutType", "CLASSIC"));                   // [4] 없는 발행본
        frames.add(Map.of("frameVersionId", revokedFrame.frameVersionId(), "layoutType", "CLASSIC"));  // [5] 긴급 회수
        frames.add(Map.of("frameVersionId", grid, "layoutType", "GRID"));                              // [6] 허용하지 않은 레이아웃
        frames.add(Map.of("frameVersionId", foreign, "layoutType", "CLASSIC"));                        // [7] 다른 공간의 프레임
        frames.add(null);                                                                              // [8] 빈 칸
        Map<String, Object> body = new HashMap<>(EventFixtures.publishable(classic));
        body.put("allowedLayouts", List.of("CLASSIC", "WIDE"));
        body.put("frames", frames);
        patch(created, body);

        assertThat(violations(created.eventId())).extracting(v -> v.get("field") + " — " + v.get("reason")).containsExactly(
                "frames[0] — frameVersionId·layoutType 이 필요하다",
                "frames[1] — frameVersionId·layoutType 이 필요하다",
                "frames[3] — 같은 발행본을 두 번 넣었다",
                "frames[4] — 없는 프레임 발행본이다",
                "frames[5] — 긴급 회수된 발행본이다",
                "frames[6] — 허용하지 않은 레이아웃의 프레임이다",
                "frames[7] — 이 공간의 프레임이나 시스템 프레임만 쓸 수 있다",
                "frames[8] — frameVersionId·layoutType 이 필요하다",
                "allowedLayouts — WIDE 에 연결된 프레임이 없다",
                "frames — 기본 프레임은 정확히 하나여야 한다(지금 0개)");
        assertThat(eventFrameRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("게시하면 제공 프레임이 준 순서(sortOrder 가 없으면 목록 자리)·기본 표시와 함께 발행본에 연결된다")
    void publishLinksFramesInOrder() {
        Long classic = eventSetup.publishedFrame(owner, org.workspaceId(), "클래식").frameVersionId();
        Long grid = publishedFrame(owner, org.workspaceId(), FrameType.GRID).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "frames-2"));
        Map<String, Object> body = new HashMap<>(EventFixtures.publishable(classic));
        body.put("allowedLayouts", List.of("CLASSIC", "GRID"));
        body.put("frames", List.of(
                Map.of("frameVersionId", classic, "layoutType", "CLASSIC", "sortOrder", 9),
                Map.of("frameVersionId", grid, "layoutType", "GRID", "isDefault", true)));
        patch(created, body);

        eventService.publish(owner.getPublicId(), created.eventId());

        assertThat(eventFrameRepository.findAll())
                .extracting(frame -> frame.getFrameVersionId() + ":" + frame.getLayoutType() + ":" + frame.getSortOrder() + ":" + frame.isDefault())
                .containsExactlyInAnyOrder(classic + ":CLASSIC:9:false", grid + ":GRID:1:true");
    }

    @Test
    @DisplayName("게시 검사 — 동의 항목: 빠진 칸(code·title·body·version)·1 미만 버전·같은 code 두 번을 알려 주고, 필수 항목이 하나도 없으면 따로 알린다")
    void consentViolations() {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "consent-1"));
        List<Object> items = new ArrayList<>();
        items.add(Map.of("code", "a", "version", 1, "title", "제목", "required", false, "body", "본문"));   // [0] 선택 항목
        items.add(Map.of("code", " ", "version", 1, "title", "제목", "body", "본문"));                      // [1] code 비었음
        items.add(Map.of("code", "b", "version", 1, "title", "", "body", "본문"));                          // [2] title 비었음
        items.add(Map.of("code", "c", "version", 1, "title", "제목"));                                       // [3] body 없음
        items.add(Map.of("code", "d", "title", "제목", "body", "본문"));                                     // [4] version 없음
        items.add(Map.of("code", "e", "version", 0, "title", "제목", "body", "본문"));                      // [5] version 0
        items.add(Map.of("code", "a", "version", 2, "title", "제목", "body", "본문"));                      // [6] code 중복
        items.add(null);                                                                                    // [7] 빈 칸
        Map<String, Object> body = new HashMap<>(EventFixtures.publishable(frameVersionId));
        body.put("consentItems", items);
        EventResponse patched = patch(created, body);

        assertThat(violations(created.eventId())).extracting(v -> v.get("field") + " — " + v.get("reason")).containsExactly(
                "consentItems[1] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems[2] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems[3] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems[4] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems[5] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems[6] — 같은 code 가 두 번 있다",
                "consentItems[7] — code·title·body 와 1 이상의 version 이 필요하다",
                "consentItems — 필수 동의 항목이 하나 이상 있어야 한다");

        // 선택 항목만 있어도 같은 위반, 필수 항목이 하나 생기면 게시된다
        EventResponse optionalOnly = patch(patched, Map.of("consentItems", List.of(
                Map.of("code", "a", "version", 1, "title", "제목", "required", false, "body", "본문"))));
        assertThat(violations(created.eventId())).containsExactly(Map.of("field", "consentItems", "reason", "필수 동의 항목이 하나 이상 있어야 한다"));
        patch(optionalOnly, Map.of("consentItems", List.of(
                Map.of("code", "a", "version", 1, "title", "제목", "required", false, "body", "본문"),
                Map.of("code", "b", "version", 1, "title", "제목", "required", true, "body", "본문"))));
        assertThat(eventService.publish(owner.getPublicId(), created.eventId()).currentExperienceVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("게시 검사 — 이용권: 적용 이용권이 없으면 ENT-001, 동시 운영 행사 수를 넘으면 status 위반(재게시는 세지 않는다), 보관 일수 상한을 넘으면 resultRetentionDays 위반")
    void entitlementViolations() {
        User host = userRepository.save(User.localUser("host@rules.com", "e", "주최"));
        EventSetup.Org bare = eventSetup.organization(host, "이용권 실험");
        entityManager.flush();
        jdbcTemplate.update("delete from entitlement where workspace_id = ?", bare.id());
        entityManager.clear();
        Long frameVersionId = eventSetup.publishedFrame(host, bare.workspaceId()).frameVersionId();
        EventResponse first = eventService.create(host.getPublicId(), bare.workspaceId(), settings("첫 행사", "ent-1"));
        EventResponse second = eventService.create(host.getPublicId(), bare.workspaceId(), settings("둘째 행사", "ent-2"));
        for (EventResponse created : List.of(first, second)) {
            eventService.patch(host.getPublicId(), created.eventId(), new EventPatchRequest(created.settingsVersion(),
                    objectMapper.valueToTree(EventFixtures.publishable(frameVersionId))));
        }
        assertCode(() -> eventService.publish(host.getPublicId(), first.eventId()), EntitlementErrorCode.NO_ENTITLEMENT);

        // 동시 운영 1개, 보관 20일 상한 — 행사의 보관 일수(기본 30일)가 이미 상한을 넘는다
        LocalDateTime now = LocalDateTime.now();
        entitlementRepository.save(Entitlement.manual(bare.id(), null, new Contract.Terms(100, 20, null, 1, EnumSet.allOf(Feature.class)),
                now.minusDays(1), now.plusDays(30), null, "작은 이용권"));
        assertThat(violationsAs(host, first.eventId())).containsExactly(
                Map.of("field", "resultRetentionDays", "reason", "이용권의 보관 일수 상한(20일)을 넘는다"));

        setRetention(host, first, 20);
        assertThat(eventService.publish(host.getPublicId(), first.eventId()).status()).isEqualTo(EventStatus.LIVE);
        // 이미 운영 중인 행사의 재게시는 운영 수를 늘리지 않는다
        assertThat(eventService.publish(host.getPublicId(), first.eventId()).currentExperienceVersion()).isEqualTo(2);

        setRetention(host, second, 20);
        assertThat(violationsAs(host, second.eventId())).containsExactly(
                Map.of("field", "status", "reason", "이용권의 동시 운영 행사 수(1)를 넘는다"));
        // 첫 행사의 촬영을 끝내면 자리가 난다
        eventService.closeCapture(host.getPublicId(), first.eventId());
        assertThat(eventService.publish(host.getPublicId(), second.eventId()).status()).isEqualTo(EventStatus.LIVE);
    }

    @Test
    @DisplayName("hasUnpublishedChanges: 게시 뒤 시간대·참가 방식·보관 일수(컬럼) 가운데 하나만 달라져도 true — 되돌리면 false")
    void unpublishedColumnChanges() {
        EventResponse published = publishedEvent("unpublished-columns");
        assertThat(published.hasUnpublishedChanges()).isFalse();

        // 공간 기본값이 바뀌면 행사 컬럼은 그대로지만 「지금 게시하면 들어갈 값」이 달라진다
        for (Map<String, Object> change : List.<Map<String, Object>>of(Map.of("timezone", "Asia/Tokyo"), Map.of("byodEnabled", false),
                Map.of("boothEnabled", true), Map.of("resultRetentionDays", 31))) {
            projectService.patchWorkspaceDefaults(owner.getPublicId(), org.workspaceId(), objectMapper.valueToTree(change));
            assertThat(eventService.get(owner.getPublicId(), published.eventId()).hasUnpublishedChanges()).as(change.toString()).isTrue();
            ObjectNode clear = objectMapper.createObjectNode().putNull(change.keySet().iterator().next());
            projectService.patchWorkspaceDefaults(owner.getPublicId(), org.workspaceId(), clear);
            assertThat(eventService.get(owner.getPublicId(), published.eventId()).hasUnpublishedChanges()).as("되돌림 " + change).isFalse();
        }
    }

    @Test
    @DisplayName("일정: 시작만 있고 종료가 없어도 된다 — 유효 설정의 출처에 시작·종료가 각각 EVENT 로 실린다")
    void startWithoutEnd() {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "schedule-2"));
        OffsetDateTime start = OffsetDateTime.now().plusDays(1).withNano(0);

        EventResponse started = patch(created, Map.of("captureStartsAt", start.toString()));

        assertThat(started.settings().captureStartsAt().toInstant()).isEqualTo(start.toInstant());
        assertThat(started.settings().captureEndsAt()).isNull();
        assertThat(eventService.effectiveSettings(owner.getPublicId(), created.eventId()).sources())
                .containsEntry("captureStartsAt", "EVENT").doesNotContainKey("captureEndsAt");
    }

    @Test
    @DisplayName("상시 캠페인: 초안에서는 종료 시각을 적어 둘 수 있지만 게시 검사에 걸리고, 게시한 뒤에는 종료 시각을 새로 둘 수 없다(GEN-002) — 지우는 요청은 된다")
    void alwaysOnHasNoEnd() {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("상시", "always-on-1"));
        OffsetDateTime end = OffsetDateTime.now().plusDays(30).withNano(0);
        Map<String, Object> body = new HashMap<>(EventFixtures.publishable(frameVersionId));
        body.put("kind", "ALWAYS_ON");
        body.put("captureEndsAt", end.toString());
        EventResponse draft = patch(created, body);
        assertThat(draft.settings().captureEndsAt().toInstant()).isEqualTo(end.toInstant());
        assertThat(violations(created.eventId())).extracting(v -> v.get("field")).containsExactly("captureEndsAt");
        // 초안인 동안은 상시 캠페인이어도 종료 시각을 다시 고쳐 적을 수 있다(막는 것은 게시 검사)
        EventResponse moved = patch(draft, Map.of("captureEndsAt", end.plusDays(1).toString()));
        assertThat(moved.settings().captureEndsAt().toInstant()).isEqualTo(end.plusDays(1).toInstant());

        patchNull(moved, "captureEndsAt");
        EventResponse live = eventService.publish(owner.getPublicId(), created.eventId());
        assertThat(live.status()).isEqualTo(EventStatus.LIVE);

        assertCode(() -> patch(live, Map.of("captureEndsAt", end.toString())), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(patchNull(live, "captureEndsAt").settings().captureEndsAt()).isNull();
        // 종료 시각을 건드리지 않는 저장은 그대로 된다
        assertThat(patch(current(created), Map.of("name", "상시 캠페인")).settings().name()).isEqualTo("상시 캠페인");
    }

    @Test
    @DisplayName("게시 검사 — 프레임: 시스템 프레임은 어느 공간의 행사에서나 쓸 수 있다")
    void systemFrameIsUsableAnywhere() {
        User other = userRepository.save(User.localUser("other@rules.com", "e", "남"));
        var foreign = eventSetup.publishedFrame(other, eventSetup.organization(other, "다른 팀").workspaceId());
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "system-frame"));
        patch(created, EventFixtures.publishable(foreign.frameVersionId()));
        assertThat(violations(created.eventId())).extracting(v -> v.get("reason")).containsExactly("이 공간의 프레임이나 시스템 프레임만 쓸 수 있다");

        entityManager.flush();
        jdbcTemplate.update("update frame set is_system = true where frame_id = ?", foreign.frameId());
        entityManager.clear();

        assertThat(eventService.publish(owner.getPublicId(), created.eventId()).status()).isEqualTo(EventStatus.LIVE);
    }

    @Test
    @DisplayName("게시 검사 — 프레임: 발행본은 남았는데 프레임 행이 없으면(정상 삭제는 발행본도 함께 지운다) 쓸 수 없는 프레임으로 본다")
    void versionWithoutFrameIsNotUsable() {
        var frame = eventSetup.publishedFrame(owner, org.workspaceId(), "지워질 프레임");
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "orphan-version"));
        patch(created, EventFixtures.publishable(frame.frameVersionId()));
        entityManager.flush();
        jdbcTemplate.update("delete from frame_component where frame_id = ?", frame.frameId());
        jdbcTemplate.update("delete from frame where frame_id = ?", frame.frameId());
        entityManager.clear();

        assertThat(violations(created.eventId())).extracting(v -> v.get("reason")).containsExactly("이 공간의 프레임이나 시스템 프레임만 쓸 수 있다");
    }

    @Test
    @DisplayName("게시 안전망: 발행본 번호가 겹쳐 저장이 유니크 위반으로 끝나면 500 이 아니라 409 EVENT-005 다")
    void publishNumberCollision() {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId()).frameVersionId();
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("행사", "collision-1"));
        patch(created, EventFixtures.publishable(frameVersionId));
        // 잠금으로 줄을 세워 실제로는 나지 않는 겹침 — 저장소가 유니크 위반을 던지는 순간만 바꿔 끼운다
        EventService target = AopTestUtils.getUltimateTargetObject(eventService);
        Object real = ReflectionTestUtils.getField(target, "experienceVersionRepository");
        var colliding = Mockito.mock(com.harucut.event.repository.EventExperienceVersionRepository.class,
                AdditionalAnswers.delegatesTo(real));
        Mockito.doThrow(new DataIntegrityViolationException("uk_event_experience_version_no"))
                .when(colliding).saveAndFlush(ArgumentMatchers.any());
        ReflectionTestUtils.setField(target, "experienceVersionRepository", colliding);
        try {
            assertCode(() -> eventService.publish(owner.getPublicId(), created.eventId()), EventErrorCode.SETTINGS_VERSION_CONFLICT);
        } finally {
            ReflectionTestUtils.setField(target, "experienceVersionRepository", real);
        }
        assertThat(eventFrameRepository.findAll()).isEmpty();
        // 되돌린 뒤에는 그대로 게시된다
        assertThat(eventService.publish(owner.getPublicId(), created.eventId()).currentExperienceVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("행사 권한: 없는 행사는 수정·삭제·운영자 배정 모두 404 — 업체 공간에서는 그사이 멤버가 된 사람의 사진 권한을 고치지 못한다(MEMBER-005)")
    void grantEdges() {
        assertCode(() -> eventGrantService.update(owner.getPublicId(), "NoSuchEvent1", 1L, EnumSet.of(PhotoPermission.VIEW_PHOTOS)), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> eventGrantService.delete(owner.getPublicId(), "NoSuchEvent1", 1L), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> eventGrantService.assignOperator(owner.getPublicId(), "NoSuchEvent1", owner.getPublicId(), Set.of()), GlobalErrorCode.NOT_FOUND);

        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(), settings("업체 행사", "grant-enterprise"));
        Event event = eventRepository.findByPublicId(created.eventId()).orElseThrow();
        User customer = userRepository.save(User.localUser("customer@rules.com", "e", "고객"));
        EventGrant grant = grantRepository.save(new EventGrant(event.getId(), customer.getId(), EnumSet.of(PhotoPermission.VIEW_PHOTOS), owner.getId()));
        entityManager.flush();
        jdbcTemplate.update("update workspace set kind = 'ENTERPRISE' where workspace_id = ?", org.id());
        entityManager.clear();

        // 업체 공간이어도 공간 밖 고객의 권한은 고친다
        assertThat(eventGrantService.update(owner.getPublicId(), created.eventId(), grant.getId(),
                EnumSet.of(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS)).permissions())
                .containsExactlyInAnyOrder(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS);
        // 그 고객이 공간 멤버가 됐다
        membershipRepository.save(WorkspaceMembership.member(org.id(), customer.getId(), WorkspaceRole.DESIGNER));
        assertCode(() -> eventGrantService.update(owner.getPublicId(), created.eventId(), grant.getId(), EnumSet.of(PhotoPermission.VIEW_PHOTOS)),
                com.harucut.workspace.exception.MemberErrorCode.ENTERPRISE_MEMBER_NO_PHOTOS);
        entityManager.flush();
        entityManager.clear();
        assertThat(grantRepository.findById(grant.getId()).orElseThrow().getPermissions())
                .containsExactlyInAnyOrder(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS);
    }

    @Test
    @DisplayName("공개 행사 조회: 일시 중지·촬영 종료면 captureOpen=false 로 보이고, 보관 종료된 행사는 404 — 공간 OWNER 가 정지돼도 닫힌 것으로 보인다")
    void publicView() {
        EventResponse published = publishedEvent("public-view");
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isTrue();

        eventService.pause(owner.getPublicId(), published.eventId());
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isFalse();
        eventService.resume(owner.getPublicId(), published.eventId());
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isTrue();

        owner.block(LocalDateTime.now());
        entityManager.flush();
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isFalse();
        owner.unblock();
        entityManager.flush();
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isTrue();

        eventService.closeCapture(owner.getPublicId(), published.eventId());
        assertThat(publicEventService.getBySlug("public-view").captureOpen()).isFalse();
        assertThat(publicEventService.getBySlug("public-view").status()).isEqualTo(EventStatus.CAPTURE_CLOSED);

        eventRepository.findByPublicId(published.eventId()).orElseThrow().archive(LocalDateTime.now());
        entityManager.flush();
        assertCode(() -> publicEventService.getBySlug("public-view"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> publicEventService.getBySlug("no-such-slug"), GlobalErrorCode.NOT_FOUND);
    }

    // ── helpers ──────────────────────────────

    private EventResponse publishedEvent(String slug) {
        Long frameVersionId = eventSetup.publishedFrame(owner, org.workspaceId(), "프레임 " + slug).frameVersionId();
        return eventSetup.publishedEvent(owner, org.workspaceId(), settings("게시한 행사", slug), EventFixtures.publishable(frameVersionId));
    }

    private com.harucut.frame.dto.FrameVersionResponse publishedFrame(User user, String workspaceId, FrameType type) {
        Long frameId = frameService.createFrame(user.getPublicId(), new FrameCreateRequest("프레임 " + type, null,
                S3Keys.userRoot(user.getPublicId()) + "frames/p.png", type, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null, List.of(), null, workspaceId)).frameId();
        return frameVersionService.publish(user.getPublicId(), frameId);
    }

    private User member(String email, WorkspaceRole role) {
        User user = userRepository.save(User.localUser(email, "e", role.name()));
        membershipRepository.save(WorkspaceMembership.member(org.id(), user.getId(), role));
        return user;
    }

    private EventResponse current(EventResponse event) {
        return eventService.get(owner.getPublicId(), event.eventId());
    }

    private EventResponse patch(EventResponse event, Map<String, Object> fields) {
        return patchAs(owner, event, fields);
    }

    private EventResponse patchAs(User actor, EventResponse event, Map<String, Object> fields) {
        return eventService.patch(actor.getPublicId(), event.eventId(),
                new EventPatchRequest(event.settingsVersion(), objectMapper.valueToTree(fields)));
    }

    private EventResponse patchNull(EventResponse event, String field) {
        return eventService.patch(owner.getPublicId(), event.eventId(),
                new EventPatchRequest(event.settingsVersion(), objectMapper.createObjectNode().putNull(field)));
    }

    private void setRetention(User actor, EventResponse event, int days) {
        eventService.patch(actor.getPublicId(), event.eventId(), new EventPatchRequest(
                eventService.get(actor.getPublicId(), event.eventId()).settingsVersion(),
                objectMapper.valueToTree(Map.of("resultRetentionDays", days))));
    }

    private List<Map<String, String>> violations(String eventId) {
        return violationsAs(owner, eventId);
    }

    // 게시가 EVENT-003 으로 거절되며 돌려준 위반 목록
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> violationsAs(User actor, String eventId) {
        List<Map<String, String>> found = new ArrayList<>();
        ThrowableAssert.ThrowingCallable publish = () -> eventService.publish(actor.getPublicId(), eventId);
        assertThatThrownBy(publish).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat((ErrorCode) e.getErrorCode()).isEqualTo(EventErrorCode.PUBLISH_INVALID);
            found.addAll((List<Map<String, String>>) ((Map<?, ?>) e.getData()).get("violations"));
        });
        return found;
    }

    // 행사 행의 컬럼 — 「지금 적용되는 값」(응답의 settings 는 게시하면 들어갈 유효값이라 다를 수 있다)
    private Object column(EventResponse event, String column) {
        entityManager.flush();
        return jdbcTemplate.queryForObject("select " + column + " from event where public_id = ?", Object.class, event.eventId());
    }

    private LocalDateTime retainUntil(ComposeJob job) {
        entityManager.flush();
        return jdbcTemplate.queryForObject("select retain_until from compose_job where compose_job_id = ?", LocalDateTime.class, job.getId());
    }
}
