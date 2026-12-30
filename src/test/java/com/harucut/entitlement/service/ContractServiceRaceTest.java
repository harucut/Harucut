package com.harucut.entitlement.service;

import com.harucut.audit.service.AuditLogService;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.entitlement.dto.EntitlementDtos;
import com.harucut.entitlement.entity.Contract;
import com.harucut.entitlement.entity.Entitlement;
import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.exception.EntitlementErrorCode;
import com.harucut.entitlement.repository.ContractRepository;
import com.harucut.entitlement.repository.EntitlementRepository;
import com.harucut.entitlement.repository.UsageReservationRepository;
import com.harucut.event.entity.Event;
import com.harucut.event.repository.EventRepository;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/*
 * 한 트랜잭션 안에서는 만들 수 없는 경합(잠금 읽기와 조건부 UPDATE 사이에 다른 요청이 끼어든 경우)만 목으로 본다.
 * 나머지 분기는 EntitlementIntegrationTest 가 실제 DB 로 본다.
 */
@DisplayName("ContractService — 경합 분기(단위)")
class ContractServiceRaceTest {

    private static final LocalDateTime NOW = FixedClockConfig.FIXED_NOW;

    private final ContractRepository contractRepository = mock(ContractRepository.class);
    private final EntitlementRepository entitlementRepository = mock(EntitlementRepository.class);
    private final WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
    private final EventRepository eventRepository = mock(EventRepository.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final ContractService service = new ContractService(contractRepository, entitlementRepository,
            mock(UsageReservationRepository.class), mock(EntitlementService.class), workspaceRepository, eventRepository,
            userRepository, auditLogService, FixedClockConfig.at(NOW));

    private Entitlement parent;

    @BeforeEach
    void setUp() {
        User admin = User.localUser("admin@harucut.com", "e", "관리자");
        ReflectionTestUtils.setField(admin, "id", 1L);
        given(userRepository.getByPublicId("admin")).willReturn(admin);
        parent = Entitlement.manual(10L, null, new Contract.Terms(10, null, null, null, null), NOW.minusDays(1), NOW.plusDays(30), 1L, "총량");
        ReflectionTestUtils.setField(parent, "id", 70L);
        given(entitlementRepository.findByPublicId(parent.getPublicId())).willReturn(Optional.of(parent));
    }

    @Test
    @DisplayName("계약 만들기 — 옛 칸(event_ids 500자)에 안 들어가는 행사 수는 GEN-002. 비워 저장하면 이전 이미지가 이용권 없이 켠다")
    void tooManyEventsForLegacyColumn() {
        Workspace workspace = mock(Workspace.class);
        given(workspace.getId()).willReturn(10L);
        given(workspaceRepository.findByPublicId("ws")).willReturn(Optional.of(workspace));
        List<String> eventIds = LongStream.range(100_000, 100_072).mapToObj(id -> {
            Event event = mock(Event.class);
            given(event.getId()).willReturn(id);
            given(event.getWorkspaceId()).willReturn(10L);
            given(eventRepository.findByPublicId("ev" + id)).willReturn(Optional.of(event));
            return "ev" + id;
        }).toList();
        OffsetDateTime now = NOW.atZone(FixedClockConfig.ZONE).toOffsetDateTime();

        assertCode(() -> service.create("admin", new EntitlementDtos.ContractRequest("ws", "웨딩홀", EntitlementScope.EVENT, eventIds, null, null,
                now, now.plusDays(1), null, new EntitlementDtos.Terms(1, null, null, null, null))), GlobalErrorCode.INVALID_INPUT_VALUE);

        then(contractRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("배분 회수 — 한도를 잠가 읽은 뒤 회수 UPDATE 가 0 행이면 ENT-003, 부모 합은 줄이지 않고 감사 기록도 남기지 않는다")
    void allocationRevokeLosesRace() {
        Entitlement child = Entitlement.allocation(parent, 7L, 3, 1L);
        ReflectionTestUtils.setField(child, "id", 71L);
        given(entitlementRepository.findByPublicId(child.getPublicId())).willReturn(Optional.of(child));
        given(entitlementRepository.lockActiveQuota(71L)).willReturn(List.of(3));
        given(entitlementRepository.revokeIfActive(71L, NOW, "취소")).willReturn(0);

        assertCode(() -> service.revoke("admin", child.getPublicId(), " 취소 "), EntitlementErrorCode.INVALID_TRANSITION);

        then(entitlementRepository).should().lockById(70L);
        then(entitlementRepository).should(never()).deallocate(anyLong(), anyInt());
        then(auditLogService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("배분 만들기 — 빠른 거절을 지나 저장에서 DB 유니크(활성 배분은 부모·행사마다 하나)에 막히면 GEN-002, 감사 기록을 남기지 않는다")
    void allocationInsertLosesRace() {
        Event event = mock(Event.class);
        given(event.getId()).willReturn(7L);
        given(event.getWorkspaceId()).willReturn(10L);
        given(eventRepository.findByPublicId("event-1")).willReturn(Optional.of(event));
        given(entitlementRepository.lockValidParent(70L, NOW)).willReturn(List.of(70L));
        given(entitlementRepository.findAllByParentEntitlementId(70L)).willReturn(List.of());
        given(entitlementRepository.allocate(70L, 4)).willReturn(1);
        given(entitlementRepository.findById(70L)).willReturn(Optional.of(parent));
        given(entitlementRepository.saveAndFlush(any(Entitlement.class))).willThrow(new DataIntegrityViolationException("uk_entitlement_active_allocation"));

        assertThatThrownBy(() -> service.allocate("admin", parent.getPublicId(), new EntitlementDtos.AllocationRequest("event-1", 4)))
                .isInstanceOfSatisfying(com.harucut.common.exception.BusinessException.class, e -> {
                    org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
                    org.assertj.core.api.Assertions.assertThat(e.getMessage()).contains("이미 배분이 있습니다");
                });

        // 수동 부여 부모(계약 없음)는 계약 행을 잠그지 않는다
        then(contractRepository).shouldHaveNoInteractions();
        then(auditLogService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("배분 만들기 — 이미 끝난 배분(REVOKED)이 같은 행사에 있어도 새로 배분할 수 있고, 활성 배분이 다른 행사 것이어도 된다")
    void allocationIgnoresEndedOrOtherEventChildren() {
        Event event = mock(Event.class);
        given(event.getId()).willReturn(7L);
        given(event.getWorkspaceId()).willReturn(10L);
        given(eventRepository.findByPublicId("event-1")).willReturn(Optional.of(event));
        Entitlement ended = Entitlement.allocation(parent, 7L, 2, 1L);
        ended.revoke(NOW.minusDays(1), "끝");
        Entitlement otherEvent = Entitlement.allocation(parent, 8L, 2, 1L);
        given(entitlementRepository.lockValidParent(70L, NOW)).willReturn(List.of(70L));
        given(entitlementRepository.findAllByParentEntitlementId(70L)).willReturn(List.of(ended, otherEvent));
        given(entitlementRepository.allocate(70L, 4)).willReturn(1);
        given(entitlementRepository.findById(70L)).willReturn(Optional.of(parent));
        given(entitlementRepository.saveAndFlush(any(Entitlement.class))).willAnswer(invocation -> invocation.getArgument(0));

        EntitlementDtos.Entitlement created = service.allocate("admin", parent.getPublicId(), new EntitlementDtos.AllocationRequest("event-1", 4));

        org.assertj.core.api.Assertions.assertThat(created.terms().composeQuota()).isEqualTo(4);
        then(auditLogService).should().record(eq(1L), eq(10L), eq(7L), eq("ENTITLEMENT_ALLOCATED"), eq("ENTITLEMENT"), eq(created.entitlementId()),
                eq(java.util.Map.of("parent", parent.getPublicId(), "composeQuota", 4)));
    }
}
