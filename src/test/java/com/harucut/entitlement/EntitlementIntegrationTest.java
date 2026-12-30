package com.harucut.entitlement;

import com.harucut.support.ComposeFixtures;
import com.harucut.support.FrameFixtures;
import com.harucut.support.EventFixtures;
import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.booth.service.BoothDeviceService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.RateLimiter;
import com.harucut.entitlement.dto.EntitlementDtos;
import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.entity.Entitlement;
import com.harucut.entitlement.entity.UsageLedger;
import com.harucut.entitlement.enums.ContractStatus;
import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.enums.EntitlementStatus;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.entitlement.enums.Feature;
import com.harucut.entitlement.enums.InquiryStatus;
import com.harucut.entitlement.enums.LedgerKind;
import com.harucut.entitlement.enums.OrganizerType;
import com.harucut.entitlement.exception.EntitlementErrorCode;
import com.harucut.entitlement.repository.EntitlementRepository;
import com.harucut.entitlement.repository.UsageLedgerRepository;
import com.harucut.entitlement.service.ContractService;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.entitlement.service.InquiryService;
import com.harucut.event.dto.EventPatchRequest;
import com.harucut.event.dto.EventResponse;
import com.harucut.event.entity.Event;
import com.harucut.event.repository.EventRepository;
import com.harucut.event.service.EventService;
import com.harucut.export.dto.ExportDtos;
import com.harucut.export.service.ExportService;
import com.harucut.frame.service.FrameService;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.media.compose.ComposeFailureCode;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.service.ComposeService;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.enums.ParticipantChannel;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import com.harucut.support.TestEntitlements;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.WorkspaceResponse;
import com.harucut.workspace.repository.WorkspaceRepository;
import com.harucut.workspace.service.WorkspaceService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * P2B-5 — 계약·이용권·사용량 원장을 실제 JPA 로 본다(ADR-0008 §6). 확정·반환은 실제 completeJob·failJob 전이를 탄다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("계약·이용권·사용량 — 통합")
class EntitlementIntegrationTest {

    @Autowired private EntitlementService entitlementService;
    @Autowired private ContractService contractService;
    @Autowired private InquiryService inquiryService;
    @Autowired private EntitlementRepository entitlementRepository;
    @Autowired private UsageLedgerRepository ledgerRepository;
    @Autowired private EventService eventService;
    @Autowired private ComposeService composeService;
    @Autowired private ExportService exportService;
    @Autowired private BoothDeviceService boothDeviceService;
    @Autowired private WorkspaceService workspaceService;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private EventRepository eventRepository;
    @Autowired private FrameService frameService;
    @Autowired private FrameVersionService frameVersionService;
    @Autowired private ParticipantRepository participantRepository;
    @Autowired private ComposeJobRepository composeJobRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private com.harucut.audit.repository.AuditLogRepository auditLogRepository;

    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    private User admin;
    private User owner;
    private WorkspaceResponse org;
    private Long workspaceId;
    private Long frameVersionId;

    @BeforeEach
    void setUp() {
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        admin = userRepository.save(User.localUser("admin@harucut.com", "e", "관리자"));
        owner = userRepository.save(User.localUser("owner@harucut.com", "e", "오너"));
        org = workspaceService.createOrganization(owner.getPublicId(), "웨딩홀");
        workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        Long frameId = frameService.createFrame(owner.getPublicId(), FrameFixtures.classic("프레임", S3Keys.userRoot(owner.getPublicId()) + "frames/p.png", org.workspaceId())).frameId();
        frameVersionId = frameVersionService.publish(owner.getPublicId(), frameId).frameVersionId();
    }

    @Test
    @DisplayName("이용권 없이 게시하면 403 ENT-001")
    void publishNeedsEntitlement() {
        EventResponse event = ready("no-ent");
        assertCode(() -> eventService.publish(owner.getPublicId(), event.eventId()), EntitlementErrorCode.NO_ENTITLEMENT);
    }

    @Test
    @DisplayName("원장: 한도까지만 예약, 성공은 확정·실패는 반환(한 번만), 늦은 통지는 종결된 예약을 되살리지 않는다")
    void reserveCommitRelease() {
        grant(2, EnumSet.noneOf(Feature.class));
        Event event = published("ledger");
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        ComposeJob first = job(event, participant, "k1");
        ComposeJob second = job(event, participant, "k2");
        ComposeJob third = job(event, participant, "k3");

        entitlementService.reserve(first.getId(), event);
        entitlementService.reserve(second.getId(), event);
        assertCode(() -> entitlementService.reserve(third.getId(), event), EntitlementErrorCode.QUOTA_REACHED);
        assertCode(() -> entitlementService.requireRemaining(event), EntitlementErrorCode.QUOTA_REACHED);
        assertThat(usage(event)).containsExactly(2, 0, 2, 0);

        assertThat(composeService.completeJob(first.getId(), "uploads/r/1.jpg", "uploads/r/1_thumb.jpg")).isTrue();
        assertThat(composeService.failJob(second.getId(), "boom", ComposeFailureCode.UNKNOWN)).isTrue();
        assertThat(usage(event)).containsExactly(2, 1, 0, 1);

        // 늦게 온 통지 — 전이에서 지고, 직접 불러도 종결된 예약은 바뀌지 않는다
        assertThat(composeService.completeJob(second.getId(), "uploads/r/2.jpg", "uploads/r/2_thumb.jpg")).isFalse();
        entitlementService.commit(second.getId());
        entitlementService.release(first.getId());
        assertThat(usage(event)).containsExactly(2, 1, 0, 1);

        entitlementService.reserve(third.getId(), event);   // 반환된 자리를 쓴다
        assertThat(usage(event)).containsExactly(2, 1, 1, 0);
        assertThat(ledger(first.getId())).extracting(l -> l.getKind())
                .containsExactly(LedgerKind.RESERVE, LedgerKind.COMMIT);
        assertThat(ledger(second.getId())).extracting(l -> l.getKind())
                .containsExactly(LedgerKind.RESERVE, LedgerKind.RELEASE);
    }

    @Test
    @DisplayName("계약: DRAFT 는 적용 안 됨 → ACTIVE 면 이용권 → ENDED 면 끝, 허용 안 되는 전이는 ENT-003")
    void contractLifecycle() {
        Event event = eventRepository.findByPublicId(ready("contract").eventId()).orElseThrow();
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), new EntitlementDtos.ContractRequest(
                org.workspaceId(), "웨딩홀 주식회사", EntitlementScope.WORKSPACE, null, 1_000_000L, "KRW",
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusMonths(1),
                new EntitlementDtos.Evidence(EvidenceKind.BANK_TRANSFER, "입금 2026-10-26"),
                new EntitlementDtos.Terms(500, 30, 3, 2, Set.of(Feature.BULK_DOWNLOAD))));
        assertThat(contract.status()).isEqualTo(ContractStatus.DRAFT);
        assertThat(entitlementService.applicable(event)).isEmpty();

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE);
        Entitlement applied = entitlementService.applicable(event).orElseThrow();
        assertThat(applied.getComposeQuota()).isEqualTo(500);
        assertThat(applied.allows(Feature.BULK_DOWNLOAD)).isTrue();

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ENDED);
        entityManager.flush();
        assertThat(entitlementService.applicable(event)).isEmpty();
        assertCode(() -> contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE),
                EntitlementErrorCode.INVALID_TRANSITION);
    }

    @Test
    @DisplayName("행사 범위 계약: 행사는 적은 순서대로 contract_event 에 남고 ACTIVE 면 행사마다 이용권 — 옛 칸에도 함께 쓴다(이전 이미지로 되돌릴 때)")
    void eventContractKeepsOrder() {
        List<Event> events = List.of("scope-a", "scope-b", "scope-c").stream()
                .map(slug -> eventRepository.findByPublicId(ready(slug).eventId()).orElseThrow()).toList();
        List<String> order = List.of(events.get(2).getPublicId(), events.get(0).getPublicId());
        EntitlementDtos.Contract contract = eventContract(order);
        entityManager.flush();
        entityManager.clear();

        assertThat(contractService.get(contract.contractId()).eventIds()).containsExactlyElementsOf(order);
        assertThat(jdbcTemplate.queryForObject("select event_ids from contract where public_id = ?", String.class, contract.contractId()))
                .isEqualTo(events.get(2).getId() + "," + events.get(0).getId());

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE);
        assertThat(entitlementService.applicable(events.get(0))).isPresent();
        assertThat(entitlementService.applicable(events.get(1))).isEmpty();
        assertThat(entitlementService.applicable(events.get(2))).isPresent();
    }

    @Test
    @DisplayName("행사 범위인데 contract_event 가 빈 계약은 켜지지 않는다 — 이용권 없는 ACTIVE 계약을 조용히 만들지 않는다")
    void eventContractWithoutEvents() {
        EntitlementDtos.Contract contract = eventContract(List.of(ready("scope-lost").eventId()));
        entityManager.flush();
        jdbcTemplate.update("delete from contract_event");
        entityManager.clear();

        assertThatThrownBy(() -> contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE))
                .isInstanceOf(IllegalStateException.class);
        assertThat(contractService.get(contract.contractId()).status()).isEqualTo(ContractStatus.DRAFT);
    }

    private EntitlementDtos.Contract eventContract(List<String> eventIds) {
        return contractService.create(admin.getPublicId(), new EntitlementDtos.ContractRequest(org.workspaceId(), "웨딩홀",
                EntitlementScope.EVENT, eventIds, 1000L, "KRW", OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusMonths(1),
                null, terms(10)));
    }

    @Test
    @DisplayName("행사 범위가 공간 범위보다 먼저, 다른 공간 행사로는 계약할 수 없다")
    void eventScopeWins() {
        grant(100, EnumSet.noneOf(Feature.class));
        Event event = eventRepository.findByPublicId(ready("scoped").eventId()).orElseThrow();
        EntitlementDtos.Entitlement eventGrant = manualGrant(event.getPublicId(), 7, "파트너 체험");
        assertThat(eventGrant.workspaceName()).as("화면에 공간 id 대신 이름을 보여 준다").isEqualTo("웨딩홀");
        assertThat(entitlementService.applicable(event).orElseThrow().getPublicId()).isEqualTo(eventGrant.entitlementId());

        User other = userRepository.save(User.localUser("o@harucut.com", "e", "o"));
        WorkspaceResponse otherOrg = workspaceService.createOrganization(other.getPublicId(), "다른 곳");
        assertCode(() -> contractService.create(admin.getPublicId(), new EntitlementDtos.ContractRequest(otherOrg.workspaceId(),
                "다른 곳", EntitlementScope.EVENT, List.of(event.getPublicId()), null, null, OffsetDateTime.now(),
                OffsetDateTime.now().plusDays(1), null, new EntitlementDtos.Terms(1, null, null, null, null))), GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    @Test
    @DisplayName("수동 부여 → 영향 미리보기(운영 중 행사·예약) → 회수하면 적용 끝, 다시 회수는 ENT-003")
    void manualGrantImpactRevoke() {
        EntitlementDtos.Entitlement granted = manualGrant(null, 10, "체험");
        Event event = published("impact");
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        entitlementService.reserve(job(event, participant, "k").getId(), event);

        EntitlementDtos.Impact impact = contractService.impact(granted.entitlementId());
        assertThat(impact.liveEvents()).containsExactly(event.getPublicId());
        assertThat(impact.openReservations()).isEqualTo(1);

        contractService.revoke(admin.getPublicId(), granted.entitlementId(), "체험 종료");
        assertThat(entitlementService.applicable(event)).isEmpty();
        assertCode(() -> contractService.revoke(admin.getPublicId(), granted.entitlementId(), "또"), EntitlementErrorCode.INVALID_TRANSITION);
    }

    @Test
    @DisplayName("계약 조건: 묶음은 BULK_DOWNLOAD 필요(ENT-004), 부스 수·동시 운영 행사 수·보관 일수 상한(PATCH 에서)")
    void termsEnforced() {
        LocalDateTime now = LocalDateTime.now();
        entitlementRepository.save(Entitlement.manual(workspaceId, null, new Contract.Terms(100, 30, 1, 1, Set.of()),
                now.minusDays(1), now.plusDays(10), null, "작은 계약"));
        Event first = published("terms-1");

        assertCode(() -> exportService.create(owner.getPublicId(), first.getPublicId(), new ExportDtos.ExportRequest(null, null)),
                EntitlementErrorCode.FEATURE_NOT_ENTITLED);
        boothDeviceService.create(owner.getPublicId(), first.getPublicId(), "1번");
        assertCode(() -> boothDeviceService.create(owner.getPublicId(), first.getPublicId(), "2번"), BoothErrorCode.DEVICE_LIMIT);

        EventResponse second = ready("terms-2");
        // 보관 일수 상한은 PATCH 에서 막는다(게시 뒤에도 넘기지 못하게)
        assertCode(() -> eventService.patch(owner.getPublicId(), second.eventId(), new EventPatchRequest(
                eventService.get(owner.getPublicId(), second.eventId()).settingsVersion(),
                objectMapper.valueToTree(Map.of("resultRetentionDays", 60)))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThatThrownBy(() -> eventService.publish(owner.getPublicId(), second.eventId()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    @SuppressWarnings("unchecked")
                    List<Map<String, String>> violations = (List<Map<String, String>>) ((Map<?, ?>) e.getData()).get("violations");
                    assertThat(violations).extracting(v -> v.get("field")).containsExactly("status");
                });
    }

    @Test
    @DisplayName("게시 뒤 PATCH 로 보관 일수 상한을 넘길 수 없다, 촬영 종료 행사 재게시는 운영 중 수에 안 걸린다")
    void retentionCapOnPatchAndRepublish() {
        LocalDateTime now = LocalDateTime.now();
        entitlementRepository.save(Entitlement.manual(workspaceId, null, new Contract.Terms(100, 30, null, 1, Set.of()),
                now.minusDays(1), now.plusDays(10), null, "t"));
        Event first = published("cap-1");

        assertCode(() -> eventService.patch(owner.getPublicId(), first.getPublicId(), new EventPatchRequest(
                eventService.get(owner.getPublicId(), first.getPublicId()).settingsVersion(),
                objectMapper.valueToTree(Map.of("resultRetentionDays", 365)))), GlobalErrorCode.INVALID_INPUT_VALUE);

        // 운영 중 1개 상한 — 촬영 종료 뒤 다시 게시해도 LIVE 가 늘지 않으니 위반이 아니다
        eventService.closeCapture(owner.getPublicId(), first.getPublicId());
        EventResponse other = ready("cap-2");
        eventService.publish(owner.getPublicId(), other.eventId());   // 이제 LIVE 1개
        eventService.publish(owner.getPublicId(), first.getPublicId());
    }

    @Test
    @DisplayName("같은 PORTONE 결제를 두 계약에 걸 수 없다, 상태 전이 응답은 바뀐 상태를 보여 준다")
    void contractEvidenceUniqueAndTransitionView() {
        EntitlementDtos.ContractRequest request = new EntitlementDtos.ContractRequest(org.workspaceId(), "웨딩홀",
                EntitlementScope.WORKSPACE, null, 1000L, "KRW", OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(10),
                new EntitlementDtos.Evidence(EvidenceKind.PORTONE, "pay-dup"), terms(10));
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), request);
        assertCode(() -> contractService.create(admin.getPublicId(), request), GlobalErrorCode.INVALID_INPUT_VALUE);

        assertThat(contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE).status())
                .isEqualTo(ContractStatus.ACTIVE);
        assertCode(() -> contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE),
                EntitlementErrorCode.INVALID_TRANSITION);
        assertThat(entitlementRepository.findAll()).filteredOn(e -> e.getContractId() != null).hasSize(1);   // 이용권은 한 번만
    }

    @Test
    @DisplayName("문의: 로그인 없이 접수, IP 빈도 초과는 GEN-061, 관리자가 상태·메모를 바꾼다")
    void inquiries() {
        EntitlementDtos.InquiryCreated created = inquiryService.create(new EntitlementDtos.InquiryRequest("김신부", "bride@example.com",
                null, OrganizerType.PERSONAL, Set.of(ParticipantChannel.BOOTH, ParticipantChannel.BYOD), null, 150, "결혼식 부스 문의"), "1.2.3.4");
        assertThat(inquiryService.list()).singleElement().satisfies(i -> {
            assertThat(i.channels()).isEqualTo("BOOTH,BYOD");
            assertThat(i.status()).isEqualTo(InquiryStatus.NEW);
        });
        assertThat(inquiryService.update(created.inquiryId(), new EntitlementDtos.InquiryUpdateRequest(InquiryStatus.QUOTED, "견적 발송"))
                .assigneeNote()).isEqualTo("견적 발송");

        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(false);
        assertCode(() -> inquiryService.create(new EntitlementDtos.InquiryRequest("x", "x@example.com", null, OrganizerType.BUSINESS,
                Set.of(ParticipantChannel.BYOD), null, null, "x"), "1.2.3.4"), GlobalErrorCode.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("계약이 끝나면(validTo 단축, status 는 ACTIVE) 예약 UPDATE 가 0행 — 이미 잡힌 예약의 확정은 그대로")
    void reserveChecksValidity() {
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), new EntitlementDtos.ContractRequest(
                org.workspaceId(), "웨딩홀", EntitlementScope.WORKSPACE, null, 1000L, "KRW",
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusMonths(1), null,
                terms(10)));
        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE);
        Event event = published("validity");
        Long entitlementId = entitlementService.applicable(event).orElseThrow().getId();
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        ComposeJob reserved = job(event, participant, "before-end");
        entitlementService.reserve(reserved.getId(), event);

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ENDED);
        entityManager.flush();
        entityManager.clear();
        // 종료 전에 읽은 후보로 예약을 시도해도(스냅샷·경합) 원자적 UPDATE 가 유효기간에서 막는다
        assertThat(entitlementRepository.reserve(entitlementId, LocalDateTime.now())).isZero();

        assertThat(composeService.completeJob(reserved.getId(), "uploads/r/1.jpg", "uploads/r/1_thumb.jpg")).isTrue();
        entityManager.flush();
        entityManager.clear();
        Entitlement ended = entitlementRepository.findById(entitlementId).orElseThrow();
        assertThat(ended.getUsed()).isEqualTo(1);
        assertThat(ended.getReserved()).isZero();
    }

    @Test
    @DisplayName("회수 영향: 행사 범위 이용권에 덮인 행사·이미 회수된 이용권은 운영 중 행사로 세지 않는다")
    void impactCountsOnlyEventsUsingThisEntitlement() {
        EntitlementDtos.Entitlement workspaceGrant = manualGrant(null, 10, "공간");
        Event covered = published("covered");
        Event plain = published("plain");
        EntitlementDtos.Entitlement eventGrant = manualGrant(covered.getPublicId(), 5, "행사");

        assertThat(contractService.impact(workspaceGrant.entitlementId()).liveEvents()).containsExactly(plain.getPublicId());
        assertThat(contractService.impact(eventGrant.entitlementId()).liveEvents()).containsExactly(covered.getPublicId());

        contractService.revoke(admin.getPublicId(), eventGrant.entitlementId(), "끝");
        assertThat(contractService.impact(eventGrant.entitlementId()).liveEvents()).isEmpty();
        assertThat(contractService.impact(workspaceGrant.entitlementId()).liveEvents())
                .containsExactlyInAnyOrder(plain.getPublicId(), covered.getPublicId());
    }

    @Test
    @DisplayName("한도 알림: 확정 사용량이 80·95·100% 를 처음 넘을 때 한 번씩 — 사용량 alerts[] 오름차순, 감사 로그 ENTITLEMENT_USAGE_ALERT")
    void usageAlerts() {
        grant(10, EnumSet.noneOf(Feature.class));
        Event event = published("alerts");
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        for (int i = 1; i <= 10; i++) {
            ComposeJob job = job(event, participant, "alert-" + i);
            entitlementService.reserve(job.getId(), event);
            assertThat(composeService.completeJob(job.getId(), "uploads/r/" + i + ".jpg", "uploads/r/" + i + "_thumb.jpg")).isTrue();
            entityManager.flush();
            entityManager.clear();
            List<Integer> thresholds = entitlementService.usage(event, false).alerts().stream()
                    .map(EntitlementDtos.EventUsage.Alert::threshold).toList();
            if (i < 8) {
                assertThat(thresholds).as("used=" + i).isEmpty();
            } else if (i < 10) {
                assertThat(thresholds).as("used=" + i).containsExactly(80);   // 9 = 90% 는 95 전
            } else {
                assertThat(thresholds).containsExactly(80, 95, 100);
            }
        }
        assertThat(entitlementService.usage(event, false).alerts()).allSatisfy(a -> assertThat(a.reachedAt()).isNotNull());
        assertThat(auditLogRepository.findAll()).filteredOn(log -> "ENTITLEMENT_USAGE_ALERT".equals(log.getAction())).hasSize(3);

        // 이용권이 없으면 빈 목록
        Event other = eventRepository.findByPublicId(ready("no-alerts").eventId()).orElseThrow();
        entitlementRepository.findAll().forEach(e -> e.revoke(java.time.LocalDateTime.now(), "시험"));
        entityManager.flush();
        assertThat(entitlementService.usage(other, false).alerts()).isEmpty();
    }

    @Test
    @DisplayName("행사 배분: 합이 총량을 넘으면 ENT-005(data), 사용·예약 아래로 줄이면 ENT-006(data), 같은 행사 두 번은 GEN-002 — 목록에 부모 id·배분 합")
    void allocations() {
        String parentId = manualParent(10);
        Event a = published("alloc-a");
        Event b = published("alloc-b");

        EntitlementDtos.Entitlement childA = contractService.allocate(admin.getPublicId(), parentId,
                new EntitlementDtos.AllocationRequest(a.getPublicId(), 6));
        assertThat(childA.parentEntitlementId()).isEqualTo(parentId);
        assertThat(childA.scope()).isEqualTo(EntitlementScope.EVENT);
        assertThatThrownBy(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(b.getPublicId(), 5)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.ALLOCATION_EXCEEDS_PARENT);
                    assertThat(e.getData()).isEqualTo(Map.of("parentQuota", 10, "allocated", 6, "requested", 5));
                });
        contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(b.getPublicId(), 4));
        assertCode(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(a.getPublicId(), 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.resize(admin.getPublicId(), childA.entitlementId(), new EntitlementDtos.AllocationResizeRequest(7)),
                EntitlementErrorCode.ALLOCATION_EXCEEDS_PARENT);

        // 배분 A 에서 3건 예약 → 2 로 줄이면 ENT-006, 3 으로는 된다(남는 3 은 부모로 돌아간다)
        Participant participant = participantRepository.save(Participant.byod(a.getId()));
        for (int i = 0; i < 3; i++) {
            entitlementService.reserve(job(a, participant, "res-" + i).getId(), a);
        }
        assertThatThrownBy(() -> contractService.resize(admin.getPublicId(), childA.entitlementId(), new EntitlementDtos.AllocationResizeRequest(2)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.ALLOCATION_BELOW_USAGE);
                    assertThat(e.getData()).isEqualTo(Map.of("used", 0, "reserved", 3, "requested", 2));
                });
        entityManager.flush();
        entityManager.clear();
        assertThat(contractService.resize(admin.getPublicId(), childA.entitlementId(), new EntitlementDtos.AllocationResizeRequest(3))
                .terms().composeQuota()).isEqualTo(3);
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(parentId)).singleElement()
                .satisfies(parent -> assertThat(parent.allocatedQuota()).isEqualTo(7));
    }

    @Test
    @DisplayName("두 단 예약: 부모 → 자식 둘 다 차감, 부모가 먼저 막히면 자식이 남아도 ENT-002 — 확정은 둘 다, 사용량 parent 는 OWNER·ADMIN 에게만")
    void twoLevelReservation() {
        String parentId = manualParent(3);
        Event event = published("two-level");
        String childId = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(event.getPublicId(), 3))
                .entitlementId();
        Event other = published("parent-only");   // 배분 없는 행사 — 부모만 쓴다
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        Participant otherParticipant = participantRepository.save(Participant.byod(other.getId()));

        ComposeJob first = job(event, participant, "two-1");
        entitlementService.reserve(first.getId(), event);
        entitlementService.reserve(job(other, otherParticipant, "parent-1").getId(), other);
        entitlementService.reserve(job(other, otherParticipant, "parent-2").getId(), other);
        // 부모 3 이 다 찼다 — 자식은 2 가 남았어도 막힌다(트랜잭션째 롤백이라 자식만 차감되는 일이 없다)
        assertCode(() -> entitlementService.reserve(job(event, participant, "two-2").getId(), event), EntitlementErrorCode.QUOTA_REACHED);
        assertCode(() -> entitlementService.requireRemaining(event), EntitlementErrorCode.QUOTA_REACHED);

        assertThat(composeService.completeJob(first.getId(), "uploads/r/two.jpg", "uploads/r/two_thumb.jpg")).isTrue();
        entityManager.flush();
        entityManager.clear();
        assertThat(ledger(first.getId())).extracting(l -> l.getKind())
                .containsExactly(LedgerKind.RESERVE, LedgerKind.RESERVE, LedgerKind.COMMIT, LedgerKind.COMMIT);
        EntitlementDtos.EventUsage asAdmin = entitlementService.usage(event, true);
        assertThat(List.of(asAdmin.composeQuota(), asAdmin.used(), asAdmin.reserved(), asAdmin.remaining())).containsExactly(3, 1, 0, 2);
        assertThat(asAdmin.parent()).isEqualTo(new EntitlementDtos.EventUsage.Parent(3, 1, 2, 0));
        assertThat(entitlementService.usage(event, false).parent()).isNull();
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(childId)).singleElement()
                .satisfies(child -> assertThat(child.used()).isEqualTo(1));
    }

    @Test
    @DisplayName("회수: 배분을 회수하면 그 양이 부모로 돌아가고, 부모를 회수하면 배분도 함께 끝난다")
    void revokeCascades() {
        String parentId = manualParent(10);
        Event a = published("rev-a");
        Event b = published("rev-b");
        String childA = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(a.getPublicId(), 6)).entitlementId();
        contractService.revoke(admin.getPublicId(), childA, "행사 취소");
        entityManager.flush();
        entityManager.clear();
        // 6 이 돌아와 b 에 10 을 줄 수 있다
        String childB = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(b.getPublicId(), 10)).entitlementId();
        assertThat(entitlementService.applicable(a).orElseThrow().getPublicId()).isEqualTo(parentId);   // 배분이 끝나면 부모로

        contractService.revoke(admin.getPublicId(), parentId, "계약 해지");
        entityManager.flush();
        entityManager.clear();
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(childB)).singleElement()
                .satisfies(child -> assertThat(child.status()).isEqualTo(EntitlementStatus.REVOKED));
        // 활성 배분이 남지 않았으니 배분 합도 0 이다
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(parentId)).singleElement()
                .satisfies(parent -> assertThat(parent.allocatedQuota()).isZero());
        assertThat(entitlementService.applicable(b)).isEmpty();
    }

    @Test
    @DisplayName("같은 배분을 두 번 회수하면 두 번째는 ENT-003·부모 합은 한 번만 줄어든다, 영향에 배분으로 운영 중인 행사가 들어간다, 500자 사유로 부모를 회수해도 롤백되지 않는다")
    void allocationReviewFixes() {
        String parentId = manualParent(10);
        Event viaChild = published("impact-child");
        Event viaParent = published("impact-parent");
        Event covered = published("impact-covered");
        String child = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(viaChild.getPublicId(), 4))
                .entitlementId();
        // 무관한 행사 범위 이용권에 덮인 행사는 부모 회수의 영향이 아니다
        manualGrant(covered.getPublicId(), 5, "따로");
        assertThat(contractService.impact(parentId).liveEvents())
                .containsExactlyInAnyOrder(viaChild.getPublicId(), viaParent.getPublicId());

        contractService.revoke(admin.getPublicId(), child, "취소");
        assertCode(() -> contractService.revoke(admin.getPublicId(), child, "또"), EntitlementErrorCode.INVALID_TRANSITION);
        entityManager.flush();
        entityManager.clear();
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(parentId)).singleElement()
                .satisfies(parent -> assertThat(parent.allocatedQuota()).isZero());

        String again = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(viaChild.getPublicId(), 3))
                .entitlementId();
        String longReason = "가".repeat(500);
        contractService.revoke(admin.getPublicId(), parentId, longReason);
        entityManager.flush();
        entityManager.clear();
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(again)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(EntitlementStatus.REVOKED);
            assertThat(e.revokeReason()).hasSize(500).startsWith("부모 이용권 회수: ");
        });
    }

    @Test
    @DisplayName("끝난 계약의 기업 총량에서는 배분할 수 없다(GEN-002) — 계약 종료는 그 계약의 배분도 끝낸다")
    void allocationNeedsActiveContract() {
        Event event = eventRepository.findByPublicId(ready("contract-alloc").eventId()).orElseThrow();   // 배분은 게시가 필요 없다
        Event other = eventRepository.findByPublicId(ready("contract-alloc-2").eventId()).orElseThrow();
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), new EntitlementDtos.ContractRequest(
                org.workspaceId(), "기업", EntitlementScope.WORKSPACE, null, 1000L, "KRW",
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(30), null, terms(10)));
        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE);
        String parentId = contractService.entitlements().stream().filter(e -> contract.contractId().equals(e.contractId()))
                .findFirst().orElseThrow().entitlementId();
        String child = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(event.getPublicId(), 3))
                .entitlementId();

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ENDED);
        entityManager.flush();
        entityManager.clear();
        assertThat(entitlementService.applicable(event)).isEmpty();   // 배분도 함께 끝났다
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(child)).singleElement()
                .satisfies(e -> assertThat(e.validTo()).isBeforeOrEqualTo(OffsetDateTime.now()));
        assertCode(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(other.getPublicId(), 3)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    // 어제부터 열흘짜리 수동 이용권 — eventId 가 null 이면 공간 범위
    private EntitlementDtos.Entitlement manualGrant(String eventId, int quota, String note) {
        return contractService.grantManually(admin.getPublicId(), new EntitlementDtos.ManualGrantRequest(org.workspaceId(), eventId,
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(10), terms(quota), note));
    }

    private static EntitlementDtos.Terms terms(int quota) {
        return new EntitlementDtos.Terms(quota, null, null, null, Set.of());
    }

    private String manualParent(int quota) {
        return contractService.grantManually(admin.getPublicId(), new EntitlementDtos.ManualGrantRequest(org.workspaceId(), null,
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(30),
                terms(quota), "기업 총량")).entitlementId();
    }

    // ── helpers ──────────────────────────────

    private void grant(int quota, Set<Feature> features) {
        TestEntitlements.grant(entitlementRepository, workspaceId, quota, features);
    }

    private EventResponse ready(String slug) {
        EventResponse created = eventService.create(owner.getPublicId(), org.workspaceId(),
                EventFixtures.settings("행사", slug));
        return eventService.patch(owner.getPublicId(), created.eventId(), new EventPatchRequest(created.settingsVersion(),
                objectMapper.valueToTree(EventFixtures.publishable(frameVersionId))));
    }

    private Event published(String slug) {
        EventResponse event = ready(slug);
        eventService.publish(owner.getPublicId(), event.eventId());
        return eventRepository.findByPublicId(event.eventId()).orElseThrow();
    }

    private ComposeJob job(Event event, Participant participant, String key) {
        return composeJobRepository.save(ComposeJob.forParticipant(participant.getId(), "uploads/events/e/", 1L, key,
                List.of("a", "b", "c", "d"), ComposeFixtures.spec(),
                event.getId(), null, null, frameVersionId));
    }

    // [quota, used, reserved, remaining]
    // 그 작업의 원장 — 남긴 순서대로
    private List<UsageLedger> ledger(Long composeJobId) {
        return ledgerRepository.findAll(Sort.by("id")).stream().filter(l -> composeJobId.equals(l.getComposeJobId())).toList();
    }

    private List<Integer> usage(Event event) {
        entityManager.flush();
        entityManager.clear();
        EntitlementDtos.EventUsage usage = entitlementService.usage(event, false);
        return List.of(usage.composeQuota(), usage.used(), usage.reserved(), usage.remaining());
    }

    @Test
    @DisplayName("계약 만들기 거절: 없는 공간 GEN-031, 개인 공간·행사 없는 행사 범위·종료가 시작보다 뒤가 아님은 GEN-002 — 통화는 없으면 KRW, 있으면 대문자")
    void contractCreateRules() {
        OffsetDateTime from = OffsetDateTime.now().minusDays(1);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest("no-such-workspace", EntitlementScope.WORKSPACE, null, "KRW",
                from, from.plusDays(10))), GlobalErrorCode.NOT_FOUND);
        String personal = workspaceService.personalWorkspaceOf(owner.getId()).getPublicId();
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(personal, EntitlementScope.WORKSPACE, null, "KRW",
                from, from.plusDays(10))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.EVENT, null, "KRW",
                from, from.plusDays(10))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.EVENT, List.of(), "KRW",
                from, from.plusDays(10))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.EVENT, List.of("no-such-event"),
                "KRW", from, from.plusDays(10))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE, null, "KRW",
                from, from)), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE, null, "KRW",
                from, from.minusSeconds(1))), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(contractService.list()).isEmpty();

        assertThat(contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE, null, null,
                from, from.plusDays(10))).currency()).isEqualTo("KRW");
        EntitlementDtos.Contract usd = contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE,
                null, "usd", from, from.plusDays(10)));
        assertThat(usd.currency()).isEqualTo("USD");
        assertThat(usd.paymentEvidence()).isNull();
        assertThat(usd.workspaceName()).isEqualTo("웨딩홀");

        // 목록은 최신순, 단건은 public id 로 — 없는 id 는 조회·상태 변경 모두 GEN-031
        assertThat(contractService.list()).extracting(EntitlementDtos.Contract::currency).containsExactly("USD", "KRW");
        assertThat(contractService.get(usd.contractId())).isEqualTo(usd);
        assertCode(() -> contractService.get("no-such-contract"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> contractService.changeStatus(admin.getPublicId(), "no-such-contract", ContractStatus.ACTIVE), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("행사 범위 계약: 같은 행사를 두 번 적어도 한 번만 담고, ACTIVE 로 바꾸면 행사마다 이용권이 하나씩 생긴다")
    void eventScopeContract() {
        Event first = eventRepository.findByPublicId(ready("scope-1").eventId()).orElseThrow();
        Event second = eventRepository.findByPublicId(ready("scope-2").eventId()).orElseThrow();
        Event outside = eventRepository.findByPublicId(ready("scope-3").eventId()).orElseThrow();
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.EVENT,
                List.of(first.getPublicId(), second.getPublicId(), first.getPublicId()), "KRW",
                OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(10)));
        assertThat(contract.eventIds()).containsExactly(first.getPublicId(), second.getPublicId());

        contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE);

        assertThat(entitlementService.applicable(first).orElseThrow().getScope()).isEqualTo(EntitlementScope.EVENT);
        assertThat(entitlementService.applicable(second).orElseThrow().getEventId()).isEqualTo(second.getId());
        assertThat(entitlementService.applicable(outside)).isEmpty();
        assertThat(entitlementRepository.findAll()).filteredOn(e -> e.getContractId() != null).hasSize(2);
        // 행사 범위 이용권의 영향: 그 행사가 운영 중(LIVE)이 아니면 비어 있다
        String firstEntitlement = entitlementService.applicable(first).orElseThrow().getPublicId();
        assertThat(contractService.impact(firstEntitlement).liveEvents()).isEmpty();
        eventService.publish(owner.getPublicId(), first.getPublicId());
        assertThat(contractService.impact(firstEntitlement).liveEvents()).containsExactly(first.getPublicId());
    }

    @Test
    @DisplayName("계약 상태 전이 경합: 읽은 뒤 다른 관리자가 먼저 바꿨으면 ENT-003 — 이용권을 만들지 않는다")
    void contractTransitionLosesRace() {
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE,
                null, "KRW", OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(10)));
        entityManager.flush();
        // 영속성 컨텍스트는 DRAFT 로 알고 있는데 DB 는 이미 CANCELLED — 다른 트랜잭션이 먼저 커밋한 것과 같다
        entityManager.createNativeQuery("update contract set status = 'CANCELLED' where public_id = :id")
                .setParameter("id", contract.contractId()).executeUpdate();

        assertThatThrownBy(() -> contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(EntitlementErrorCode.INVALID_TRANSITION);
                    assertThat(e.getMessage()).contains("다른 변경이 먼저 반영됐다");
                });
        assertThat(entitlementRepository.findAll()).filteredOn(e -> e.getContractId() != null).isEmpty();
    }

    @Test
    @DisplayName("수동 부여 거절: 유효기간 끝이 시작보다 뒤가 아니면 GEN-002, 없는 이용권의 영향·회수·배분·배분량 변경은 GEN-031")
    void manualGrantRules() {
        OffsetDateTime from = OffsetDateTime.now().minusDays(1);
        assertCode(() -> contractService.grantManually(admin.getPublicId(), new EntitlementDtos.ManualGrantRequest(org.workspaceId(), null,
                from, from, terms(1), "체험")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertCode(() -> contractService.grantManually(admin.getPublicId(), new EntitlementDtos.ManualGrantRequest(org.workspaceId(), null,
                from, from.minusSeconds(1), terms(1), "체험")), GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(contractService.entitlements()).isEmpty();
        // 사유는 앞뒤 공백을 떼고 남긴다
        assertThat(manualGrant(null, 1, "  체험  ").grantorNote()).isEqualTo("체험");

        assertCode(() -> contractService.impact("no-such"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> contractService.revoke(admin.getPublicId(), "no-such", "x"), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> contractService.allocate(admin.getPublicId(), "no-such", new EntitlementDtos.AllocationRequest("e", 1)), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> contractService.resize(admin.getPublicId(), "no-such", new EntitlementDtos.AllocationResizeRequest(1)), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("배분 거절(GEN-002): 부모가 회수됨·행사 범위·배분 자신, 다른 공간 행사·없는 행사, 기간이 지난 부모 — 어느 것도 부모 합을 바꾸지 않는다")
    void allocationRejections() {
        String parentId = manualParent(10);
        Event event = published("alloc-rej");
        String child = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(event.getPublicId(), 2)).entitlementId();
        Event another = eventRepository.findByPublicId(ready("alloc-rej-2").eventId()).orElseThrow();

        // 배분에서 다시 배분할 수 없다, 행사 범위 이용권에서도
        assertCode(() -> contractService.allocate(admin.getPublicId(), child, new EntitlementDtos.AllocationRequest(another.getPublicId(), 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        String eventScoped = manualGrant(another.getPublicId(), 5, "행사 범위").entitlementId();
        assertCode(() -> contractService.allocate(admin.getPublicId(), eventScoped, new EntitlementDtos.AllocationRequest(another.getPublicId(), 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        // 없는 행사, 다른 공간의 행사
        assertCode(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest("no-such-event", 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        User other = userRepository.save(User.localUser("o2@harucut.com", "e", "o2"));
        WorkspaceResponse otherOrg = workspaceService.createOrganization(other.getPublicId(), "다른 곳");
        String foreignEvent = eventService.create(other.getPublicId(), otherOrg.workspaceId(), EventFixtures.settings("남의 행사", "foreign")).eventId();
        assertCode(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(foreignEvent, 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        // 상태는 ACTIVE 지만 기간이 이미 끝난 부모
        String expired = contractService.grantManually(admin.getPublicId(), new EntitlementDtos.ManualGrantRequest(org.workspaceId(), null,
                OffsetDateTime.now().minusDays(10), OffsetDateTime.now().minusDays(1), terms(10), "지난 총량")).entitlementId();
        assertThatThrownBy(() -> contractService.allocate(admin.getPublicId(), expired, new EntitlementDtos.AllocationRequest(another.getPublicId(), 1)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
                    assertThat(e.getMessage()).contains("지금 유효하지 않습니다");
                });
        entityManager.flush();
        entityManager.clear();
        assertThat(contractService.entitlements()).filteredOn(e -> e.entitlementId().equals(parentId)).singleElement()
                .satisfies(parent -> assertThat(parent.allocatedQuota()).isEqualTo(2));

        // 회수된 부모
        contractService.revoke(admin.getPublicId(), parentId, "끝");
        assertCode(() -> contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(another.getPublicId(), 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
    }

    @Test
    @DisplayName("배분량 바꾸기: 배분이 아닌 이용권·이미 회수된 배분은 GEN-002, 같은 값이면 아무것도 바꾸지 않고 200, 줄이면 차이만큼 부모로 돌아간다")
    void resizeRules() {
        String parentId = manualParent(10);
        Event event = published("resize");
        String child = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(event.getPublicId(), 6)).entitlementId();

        assertCode(() -> contractService.resize(admin.getPublicId(), parentId, new EntitlementDtos.AllocationResizeRequest(3)),
                GlobalErrorCode.INVALID_INPUT_VALUE);

        assertThat(contractService.resize(admin.getPublicId(), child, new EntitlementDtos.AllocationResizeRequest(6)).terms().composeQuota()).isEqualTo(6);
        assertThat(allocated(parentId)).isEqualTo(6);
        assertThat(contractService.resize(admin.getPublicId(), child, new EntitlementDtos.AllocationResizeRequest(9)).terms().composeQuota()).isEqualTo(9);
        assertThat(allocated(parentId)).isEqualTo(9);
        assertThat(contractService.resize(admin.getPublicId(), child, new EntitlementDtos.AllocationResizeRequest(4)).terms().composeQuota()).isEqualTo(4);
        assertThat(allocated(parentId)).isEqualTo(4);
        // 총량에 꼭 맞게 늘리는 것은 된다(경계)
        assertThat(contractService.resize(admin.getPublicId(), child, new EntitlementDtos.AllocationResizeRequest(10)).terms().composeQuota()).isEqualTo(10);
        assertThat(allocated(parentId)).isEqualTo(10);

        contractService.revoke(admin.getPublicId(), child, "취소");
        assertCode(() -> contractService.resize(admin.getPublicId(), child, new EntitlementDtos.AllocationResizeRequest(3)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(allocated(parentId)).isZero();
    }

    @Test
    @DisplayName("사용량: 배분이 아닌 이용권은 OWNER·ADMIN 에게도 parent 가 없다, 한도가 0 인 회차 시작·이용권 없는 예약은 ENT-002")
    void usageWithoutParentAndClosedGate() {
        grant(1, EnumSet.noneOf(Feature.class));
        Event event = published("usage-plain");
        EntitlementDtos.EventUsage usage = entitlementService.usage(event, true);
        assertThat(usage.parent()).isNull();
        assertThat(usage.composeQuota()).isEqualTo(1);
        assertThat(usage.entitlement().scope()).isEqualTo(EntitlementScope.WORKSPACE);

        // 남은 한도 1 → 회차 시작 가능, 예약으로 0 이 되면 회차 시작도 다음 예약도 ENT-002
        assertThatCode(() -> entitlementService.requireRemaining(event)).doesNotThrowAnyException();
        Participant participant = participantRepository.save(Participant.byod(event.getId()));
        entitlementService.reserve(job(event, participant, "gate-1").getId(), event);
        assertCode(() -> entitlementService.requireRemaining(event), EntitlementErrorCode.QUOTA_REACHED);
        Long second = job(event, participant, "gate-2").getId();
        assertCode(() -> entitlementService.reserve(second, event), EntitlementErrorCode.QUOTA_REACHED);

        // 적용 이용권이 아예 없어도 같은 ENT-002(참가자에게는 「마감」 하나로 보인다)
        entitlementRepository.findAll().forEach(e -> entitlementRepository.revokeIfActive(e.getId(), java.time.LocalDateTime.now(), "시험"));
        entityManager.flush();
        entityManager.clear();
        assertCode(() -> entitlementService.requireRemaining(event), EntitlementErrorCode.QUOTA_REACHED);
        Long third = job(event, participant, "gate-3").getId();
        assertCode(() -> entitlementService.reserve(third, event), EntitlementErrorCode.QUOTA_REACHED);
        EntitlementDtos.EventUsage none = entitlementService.usage(event, true);
        assertThat(none.entitlement()).isNull();
        assertThat(List.of(none.composeQuota(), none.used(), none.reserved(), none.remaining())).containsExactly(0, 0, 0, 0);
    }

    @Test
    @DisplayName("문의: 전화번호는 공백이면 비우고 있으면 앞뒤 공백을 뗀다, 이름·메일·본문도 뗀다 — 없는 문의 수정은 GEN-031, 상태만 보내면 메모는 그대로")
    void inquiryNormalization() {
        String blankPhone = inquiryService.create(new EntitlementDtos.InquiryRequest(" 김신부 ", " bride@example.com ", "   ", OrganizerType.PERSONAL,
                Set.of(ParticipantChannel.BYOD), null, null, " 문의 "), "1.2.3.4").inquiryId();
        String withPhone = inquiryService.create(new EntitlementDtos.InquiryRequest("김신랑", "groom@example.com", " 010-1234-5678 ", OrganizerType.BUSINESS,
                Set.of(ParticipantChannel.BOOTH), java.time.LocalDate.of(2027, 5, 1), 200, "문의"), "1.2.3.4").inquiryId();

        List<EntitlementDtos.Inquiry> listed = inquiryService.list();
        assertThat(listed).extracting(EntitlementDtos.Inquiry::inquiryId).containsExactly(withPhone, blankPhone);   // 최신순
        assertThat(listed.get(0).phone()).isEqualTo("010-1234-5678");
        assertThat(listed.get(0).expectedDate()).isEqualTo(java.time.LocalDate.of(2027, 5, 1));
        assertThat(listed.get(0).expectedCount()).isEqualTo(200);
        assertThat(listed.get(1).phone()).isNull();
        assertThat(listed.get(1).contactName()).isEqualTo("김신부");
        assertThat(listed.get(1).email()).isEqualTo("bride@example.com");
        assertThat(listed.get(1).message()).isEqualTo("문의");

        assertCode(() -> inquiryService.update("no-such-inquiry", new EntitlementDtos.InquiryUpdateRequest(InquiryStatus.QUOTED, null)),
                GlobalErrorCode.NOT_FOUND);
        inquiryService.update(withPhone, new EntitlementDtos.InquiryUpdateRequest(null, "메모"));
        EntitlementDtos.Inquiry updated = inquiryService.update(withPhone, new EntitlementDtos.InquiryUpdateRequest(InquiryStatus.QUOTED, null));
        assertThat(updated.status()).isEqualTo(InquiryStatus.QUOTED);
        assertThat(updated.assigneeNote()).isEqualTo("메모");
    }

    private static EntitlementDtos.ContractRequest contractRequest(String workspaceId, EntitlementScope scope, List<String> eventIds, String currency,
                                                                   OffsetDateTime from, OffsetDateTime to) {
        return new EntitlementDtos.ContractRequest(workspaceId, "웨딩홀", scope, eventIds, 1000L, currency, from, to, null, terms(10));
    }

    private int allocated(String parentId) {
        entityManager.flush();
        entityManager.clear();
        return contractService.entitlements().stream().filter(e -> e.entitlementId().equals(parentId)).findFirst().orElseThrow().allocatedQuota();
    }

    @Test
    @DisplayName("계약 초안을 취소하면 이용권이 생기지도 끝나지도 않는다 — 상태만 CANCELLED")
    void cancelDraftContract() {
        String untouched = manualParent(10);
        EntitlementDtos.Contract contract = contractService.create(admin.getPublicId(), contractRequest(org.workspaceId(), EntitlementScope.WORKSPACE,
                null, "KRW", OffsetDateTime.now().minusDays(1), OffsetDateTime.now().plusDays(10)));

        EntitlementDtos.Contract cancelled = contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.CANCELLED);

        assertThat(cancelled.status()).isEqualTo(ContractStatus.CANCELLED);
        entityManager.flush();
        entityManager.clear();
        assertThat(entitlementRepository.findAll()).filteredOn(e -> e.getContractId() != null).isEmpty();
        assertThat(contractService.entitlements()).singleElement().satisfies(e -> {
            assertThat(e.entitlementId()).isEqualTo(untouched);
            assertThat(e.status()).isEqualTo(EntitlementStatus.ACTIVE);
        });
        assertCode(() -> contractService.changeStatus(admin.getPublicId(), contract.contractId(), ContractStatus.ACTIVE),
                EntitlementErrorCode.INVALID_TRANSITION);
    }

    @Test
    @DisplayName("회수 영향: 공간 범위 이용권은 그 공간의 운영 중(LIVE) 행사만 센다 — 아직 공개하지 않은 행사는 빠진다")
    void impactCountsOnlyLiveEvents() {
        String parent = manualParent(10);
        Event live = published("impact-live");
        ready("impact-draft");

        assertThat(contractService.impact(parent).liveEvents()).containsExactly(live.getPublicId());
    }

    @Test
    @DisplayName("배분 행은 범위 값이 무엇이든 부모가 될 수 없다 — 범위가 WORKSPACE 로 잘못 적힌 배분 행에서도 배분을 거절한다(GEN-002)")
    void allocationRowIsNeverAParent() {
        String parentId = manualParent(10);
        Event event = published("alloc-parent");
        String child = contractService.allocate(admin.getPublicId(), parentId, new EntitlementDtos.AllocationRequest(event.getPublicId(), 2)).entitlementId();
        Event another = eventRepository.findByPublicId(ready("alloc-parent-2").eventId()).orElseThrow();
        entityManager.flush();
        entityManager.createNativeQuery("update entitlement set scope = 'WORKSPACE' where public_id = :id").setParameter("id", child).executeUpdate();
        entityManager.clear();

        assertCode(() -> contractService.allocate(admin.getPublicId(), child, new EntitlementDtos.AllocationRequest(another.getPublicId(), 1)),
                GlobalErrorCode.INVALID_INPUT_VALUE);
        assertThat(allocated(parentId)).isEqualTo(2);
    }
}
