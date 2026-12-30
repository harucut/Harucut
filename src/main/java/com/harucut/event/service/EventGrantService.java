package com.harucut.event.service;

import com.harucut.audit.service.AuditLogService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.entity.Event;
import com.harucut.event.entity.EventGrant;
import com.harucut.event.enums.OperationPermission;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.event.repository.EventGrantRepository;
import com.harucut.event.repository.EventRepository;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.entity.WorkspaceInvitation;
import com.harucut.workspace.enums.MembershipStatus;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.exception.MemberErrorCode;
import com.harucut.workspace.repository.WorkspaceInvitationRepository;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import com.harucut.common.utils.Texts;
import com.harucut.common.utils.Times;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.workspace.enums.InvitationStatus;
import com.harucut.workspace.service.InvitationIssuer;
import com.harucut.workspace.service.WorkspaceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;

/**
 * 행사 사진 권한(EventGrant)과 행사 고객 초대 (ADR-0008 §2-2). 운영 관문은 {@link EventAccessPolicy} 한 곳이다.
 * EventService 에 의존하지 않는다 — EventService 가 행사를 만들 때 이쪽을 부르기 때문(순환 방지).
 */
@Service
@Transactional
@RequiredArgsConstructor
public class EventGrantService {

    private final EventAccessPolicy policy;
    private final EventGrantRepository grantRepository;
    private final EventRepository eventRepository;
    private final ComposeJobRepository composeJobRepository;
    private final WorkspaceInvitationRepository invitationRepository;
    private final InvitationIssuer invitationIssuer;
    private final WorkspaceMembershipRepository membershipRepository;
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceService workspaceService;
    private final UserRepository userRepository;
    private final AuditLogService auditLogService;
    private final Clock clock;

    /** 행사를 만든 사람에게 네 권한 — 단일 행사 주최자가 바로 사진을 보도록 */
    public void grantCreator(Long eventId, Long userId) {
        grantRepository.save(new EventGrant(eventId, userId, PhotoPermission.all(), null));
    }

    public MemberDtos.InvitationIssued inviteCustomer(String actorPublicId, String eventPublicId,
                                                      MemberDtos.EventInvitationRequest request) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = eventRepository.findByPublicId(eventPublicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        requireWithinOwn(policy.requireOperation(event, actor.getId(), OperationPermission.INVITE_CUSTOMERS), request.permissions(),
                workspaceService.isEnterprise(event.getWorkspaceId()));
        MemberDtos.InvitationIssued issued = invitationIssuer.issue((tokenHash, expiresAt) -> WorkspaceInvitation.eventCustomer(
                event.getWorkspaceId(), event.getId(), request.permissions(), Texts.blankToNull(request.note()), tokenHash, expiresAt,
                actor.getId()));
        auditLogService.record(actor.getId(), event.getWorkspaceId(), event.getId(), "CUSTOMER_INVITED", "INVITATION",
                issued.invitationId(), Map.of("permissions", sorted(request.permissions())));
        return issued;
    }

    /** 이 행사의 열린 고객 초대 — 공간의 멤버 초대·다른 행사의 초대는 보이지 않는다(그것은 공간 OWNER·ADMIN 의 목록이다) */
    @Transactional(readOnly = true)
    public List<MemberDtos.Invitation> invitations(String actorPublicId, String eventPublicId) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = policy.requireOperation(actor.getId(), eventPublicId, OperationPermission.INVITE_CUSTOMERS);
        return invitationRepository.findAllByEventIdAndStatusOrderByIdDesc(event.getId(), InvitationStatus.OPEN).stream()
                .map(invitation -> MemberDtos.Invitation.of(invitation, event.getPublicId(), clock))
                .toList();
    }

    /** 고객 초대 취소 — 이 행사의 초대가 아니면 404, 이미 수락했거나 취소한 초대면 MEMBER-002(취소됐다고 알리면 고객이 이미 들어온 것을 놓친다) */
    public void revokeInvitation(String actorPublicId, String eventPublicId, String invitationPublicId) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = policy.requireOperation(actor.getId(), eventPublicId, OperationPermission.INVITE_CUSTOMERS);
        WorkspaceInvitation invitation = invitationRepository.findByPublicId(invitationPublicId)
                .filter(found -> event.getId().equals(found.getEventId()))
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        if (invitationRepository.revokeIfOpen(invitation.getId()) != 1) {
            throw new BusinessException(MemberErrorCode.INVITATION_INVALID);
        }
        auditLogService.record(actor.getId(), event.getWorkspaceId(), event.getId(), "INVITATION_REVOKED",
                "INVITATION", invitation.getPublicId(), null);
    }

    @Transactional(readOnly = true)
    public List<MemberDtos.EventGrantView> grants(String actorPublicId, String eventPublicId) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = policy.requireOperation(actor.getId(), eventPublicId, OperationPermission.INVITE_CUSTOMERS);
        List<EventGrant> grants = grantRepository.findAllByEventIdOrderByIdAsc(event.getId());
        Map<Long, User> users = userRepository.findAllById(grants.stream().map(EventGrant::getUserId).toList()).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        return grants.stream().filter(grant -> users.containsKey(grant.getUserId()))
                .map(grant -> view(grant, users.get(grant.getUserId())))
                .toList();
    }

    public MemberDtos.EventGrantView update(String actorPublicId, String eventPublicId, Long grantId,
                                            Set<PhotoPermission> permissions) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = eventRepository.findByPublicId(eventPublicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        EventAccessPolicy.Access access = policy.requireOperation(event, actor.getId(), OperationPermission.INVITE_CUSTOMERS);
        EventGrant grant = grantOf(event, grantId);
        requireCustomerGrant(access, event, grant);
        boolean enterprise = workspaceService.isEnterprise(event.getWorkspaceId());
        // 업체 공간의 멤버에게는 사진 권한을 주지 않는다 — 판정에서도 빠지므로(EventAccessPolicy) 행을 만들어 두지 않는다
        if (enterprise && membershipRepository.findByWorkspaceIdAndUserIdAndStatus(event.getWorkspaceId(), grant.getUserId(),
                MembershipStatus.ACTIVE).isPresent()) {
            throw new BusinessException(MemberErrorCode.ENTERPRISE_MEMBER_NO_PHOTOS);
        }
        requireWithinOwn(access, permissions, enterprise);
        grant.replace(permissions);
        User target = userRepository.findById(grant.getUserId()).orElseThrow();
        auditLogService.record(actor.getId(), event.getWorkspaceId(), event.getId(), "GRANT_CHANGED", "USER",
                target.getPublicId(), Map.of("permissions", sorted(permissions)));
        return view(grant, target);
    }

    public void delete(String actorPublicId, String eventPublicId, Long grantId) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = eventRepository.findByPublicId(eventPublicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        EventAccessPolicy.Access access = policy.requireOperation(event, actor.getId(), OperationPermission.INVITE_CUSTOMERS);
        EventGrant grant = grantOf(event, grantId);
        requireCustomerGrant(access, event, grant);
        grantRepository.delete(grant);
        String target = userRepository.findById(grant.getUserId()).map(User::getPublicId).orElse(null);
        auditLogService.record(actor.getId(), event.getWorkspaceId(), event.getId(), "GRANT_REVOKED", "USER", target, null);
    }

    /**
     * 행사 운영자 배정(ADR-0009 §3) — 공간 OWNER·ADMIN 만, 대상은 그 공간의 OPERATOR 멤버. 빈 목록이면 운영 권한을 뺀다
     * (사진 권한도 없으면 행사 권한 행을 지운다). 사진 권한은 고객 초대·권한 수정으로 따로 준다
     */
    public MemberDtos.EventGrantView assignOperator(String actorPublicId, String eventPublicId, String targetPublicId,
                                                    Set<OperationPermission> operations) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Event event = eventRepository.findByPublicId(eventPublicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        if (!policy.requireOperation(event, actor.getId(), null).admin()) {
            throw new BusinessException(GlobalErrorCode.FORBIDDEN, "운영자 배정은 공간 OWNER·ADMIN 만 할 수 있습니다.");
        }
        User target = userRepository.getByPublicId(targetPublicId);
        if (membershipRepository.findByWorkspaceIdAndUserIdAndStatus(event.getWorkspaceId(), target.getId(), MembershipStatus.ACTIVE)
                .filter(m -> m.getRole() == WorkspaceRole.OPERATOR).isEmpty()) {
            throw new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE, "이 공간의 OPERATOR 멤버에게만 운영 권한을 줄 수 있습니다.");
        }
        EventGrant grant = grantRepository.findByEventIdAndUserId(event.getId(), target.getId())
                .orElseGet(() -> new EventGrant(event.getId(), target.getId(), Set.of(), actor.getId()));
        grant.replaceOperations(operations);
        if (grant.isEmpty()) {
            if (grant.getId() != null) {
                grantRepository.delete(grant);
            }
        } else {
            grant = grantRepository.save(grant);
        }
        auditLogService.record(actor.getId(), event.getWorkspaceId(), event.getId(), "OPERATOR_ASSIGNED", "USER",
                target.getPublicId(), Map.of("operations", operations.stream().map(Enum::name).sorted().toList()));
        return view(grant, target);
    }

    /**
     * 내가 접근할 수 있는 행사 — 운영하는 공간(OWNER·ADMIN)의 행사, 테마를 고칠 수 있는 공간(DESIGNER)의 행사,
     * OPERATOR 로 운영 권한(행사·프로젝트)이 있는 행사, 사진 권한(행사·프로젝트)이 있는 행사. 최신순. access 는 EventAccessPolicy 와 같은 판정이다
     */
    @Transactional(readOnly = true)
    public List<MemberDtos.MyEvent> myEvents(String actorPublicId) {
        User actor = userRepository.getByPublicId(actorPublicId);
        Map<Long, WorkspaceRole> roles = workspaceService.rolesOf(actor.getId());

        Map<Long, Event> candidates = new LinkedHashMap<>();
        roles.forEach((workspaceId, role) -> {
            if (EventAccessPolicy.OPERATOR_ROLES.contains(role) || role == WorkspaceRole.OPERATOR || role == WorkspaceRole.DESIGNER) {
                eventRepository.findAllByWorkspaceIdOrderByCreatedAtDesc(workspaceId).forEach(e -> candidates.put(e.getId(), e));
            }
        });
        eventRepository.findAllById(grantRepository.findAllByUserId(actor.getId()).stream().map(EventGrant::getEventId).toList())
                .forEach(e -> candidates.putIfAbsent(e.getId(), e));
        Map<Long, Long> completed = candidates.isEmpty() ? Map.of()
                : composeJobRepository.countCompletedByEventIds(candidates.keySet(), LocalDateTime.now(clock)).stream()
                .collect(Collectors.toMap(row -> (Long) row[0], row -> (Long) row[1]));
        Map<Long, String> workspaceIds = workspaceRepository.findAllById(candidates.values().stream().map(Event::getWorkspaceId).distinct().toList())
                .stream().collect(Collectors.toMap(Workspace::getId, Workspace::getPublicId));
        Map<Long, EventAccessPolicy.Access> accesses = policy.accessOf(candidates.values(), actor.getId());
        return candidates.values().stream()
                .sorted(Comparator.comparing(Event::getCreatedAt).reversed())
                .map(e -> Map.entry(e, accesses.get(e.getId())))
                .filter(entry -> entry.getValue().canSee())
                .map(entry -> {
                    EventAccessPolicy.Access access = entry.getValue();
                    Map<String, String> sources = new LinkedHashMap<>();
                    access.sources().forEach((name, source) -> sources.put(name, source.name()));
                    return new MemberDtos.MyEvent(entry.getKey().getPublicId(), workspaceIds.get(entry.getKey().getWorkspaceId()),
                            entry.getKey().getName(), entry.getKey().getStatus(),
                            new MemberDtos.MyEvent.Access(access.role(), access.permissions(), access.operations(),
                                    sources.isEmpty() ? null : sources),
                            access.themeOnly() ? null : completed.getOrDefault(entry.getKey().getId(), 0L));
                })
                .toList();
    }

    // OPERATOR 는 자기가 가진 사진 권한 안에서만 고객에게 준다(OWNER·ADMIN 은 제한 없음).
    // 업체 공간은 멤버 누구도 사진 권한이 없으므로 이 울타리가 뜻이 없다 — INVITE_CUSTOMERS 만 있으면 고객에게 어떤 권한이든 준다
    private static void requireWithinOwn(EventAccessPolicy.Access access, Set<PhotoPermission> permissions, boolean enterprise) {
        if (!enterprise && !access.admin() && !access.permissions().containsAll(permissions)) {
            throw new BusinessException(GlobalErrorCode.FORBIDDEN, "자기가 가진 사진 권한 안에서만 줄 수 있습니다.");
        }
    }

    // OPERATOR 는 고객의 행만 바꾸거나 지운다 — 대상이 이 행사를 운영할 수 있으면(행사·프로젝트에서 받은 운영 권한, 공간 OWNER·ADMIN)
    // 그 사람의 사진 권한 행은 OWNER·ADMIN 만 다룬다. 행의 운영 칸만 보면 프로젝트로만 운영 권한을 받은 운영자를 고객으로 착각한다
    private void requireCustomerGrant(EventAccessPolicy.Access access, Event event, EventGrant grant) {
        if (!access.admin() && !policy.accessOf(event, grant.getUserId()).operations().isEmpty()) {
            throw new BusinessException(GlobalErrorCode.FORBIDDEN, "운영자의 권한은 공간 OWNER·ADMIN 만 바꿀 수 있습니다.");
        }
    }

    private EventGrant grantOf(Event event, Long grantId) {
        return grantRepository.findById(grantId)
                .filter(grant -> grant.getEventId().equals(event.getId()))
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
    }

    private MemberDtos.EventGrantView view(EventGrant grant, User user) {
        return new MemberDtos.EventGrantView(grant.getId(), user.getPublicId(), user.getUsername(), grant.getPermissions(),
                grant.getOperations(), Times.offset(grant.getCreatedAt(), clock));
    }

    private static List<String> sorted(Set<PhotoPermission> permissions) {
        return permissions.stream().map(Enum::name).sorted().toList();
    }
}
