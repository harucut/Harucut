package com.harucut.workspace.member;

import java.util.Map;
import static org.assertj.core.api.Assertions.assertThatCode;
import com.harucut.workspace.enums.InvitationStatus;
import com.harucut.support.EventFixtures;
import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.audit.dto.AuditLogPage;
import com.harucut.audit.service.AuditLogService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.dto.EventResponse;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.event.service.EventGrantService;
import com.harucut.event.service.EventService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.dto.WorkspaceResponse;
import com.harucut.workspace.enums.InvitationKind;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.enums.WorkspaceType;
import com.harucut.workspace.exception.MemberErrorCode;
import com.harucut.workspace.repository.WorkspaceRepository;
import com.harucut.workspace.service.InvitationService;
import com.harucut.workspace.service.MembershipService;
import com.harucut.workspace.service.WorkspaceService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * P2B-1 — 멤버 초대·역할·회수, 행사 고객 초대·EventGrant, 감사 로그를 실제 JPA 로 본다(ADR-0008 §2).
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("멤버·행사 고객 — 통합")
class MembersAndGrantsIntegrationTest {

    @Autowired private MembershipService membershipService;
    @Autowired private InvitationService invitationService;
    @Autowired private EventGrantService eventGrantService;
    @Autowired private EventService eventService;
    @Autowired private WorkspaceService workspaceService;
    @Autowired private WorkspaceRepository workspaceRepository;
    @Autowired private WorkspaceMembershipRepository membershipRepository;
    @Autowired private AuditLogService auditLogService;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManager entityManager;

    @MockitoBean private FileStorageService fileStorageService;

    private User owner;
    private User designer;
    private User customer;
    private User stranger;
    private WorkspaceResponse org;

    @BeforeEach
    void setUp() {
        owner = userRepository.save(User.localUser("owner@harucut.com", "e", "오너"));
        designer = userRepository.save(User.localUser("designer@harucut.com", "e", "디자이너"));
        customer = userRepository.save(User.localUser("customer@harucut.com", "e", "신부"));
        stranger = userRepository.save(User.localUser("stranger@harucut.com", "e", "남"));
        org = workspaceService.createOrganization(owner.getPublicId(), "웨딩홀");
    }

    @Test
    @DisplayName("멤버 초대: 미리보기(소비 없음) → 수락 → 재사용 MEMBER-002, 이미 멤버면 토큰을 쓰지 않고 MEMBER-003")
    void memberInvitation() {
        MemberDtos.InvitationIssued issued = invite(WorkspaceRole.DESIGNER);

        MemberDtos.InvitationPreview preview = invitationService.preview(designer.getPublicId(), issued.inviteToken());
        assertThat(preview.kind()).isEqualTo(InvitationKind.WORKSPACE);
        assertThat(preview.workspaceName()).isEqualTo("웨딩홀");
        assertThat(preview.role()).isEqualTo(WorkspaceRole.DESIGNER);
        assertThat(preview.invitedByName()).isEqualTo("오너");

        MemberDtos.InvitationAccepted accepted = invitationService.accept(designer.getPublicId(), issued.inviteToken());
        assertThat(accepted.workspaceId()).isEqualTo(org.workspaceId());
        assertThat(membershipService.members(designer.getPublicId(), org.workspaceId()))
                .extracting(MemberDtos.Member::name).containsExactlyInAnyOrder("오너", "디자이너");
        assertCode(() -> invitationService.accept(stranger.getPublicId(), issued.inviteToken()), MemberErrorCode.INVITATION_INVALID);

        // 이미 멤버인 사람이 다른 초대를 열면 그 토큰은 쓰이지 않아 다른 사람이 쓸 수 있다
        MemberDtos.InvitationIssued second = invite(WorkspaceRole.VIEWER);
        assertCode(() -> invitationService.accept(designer.getPublicId(), second.inviteToken()), MemberErrorCode.ALREADY_MEMBER);
        assertThat(invitationService.accept(stranger.getPublicId(), second.inviteToken()).role()).isEqualTo(WorkspaceRole.VIEWER);
    }

    @Test
    @DisplayName("기한 지난 초대 MEMBER-001, 회수한 초대 MEMBER-002, 개인 공간 초대는 GEN-002, OWNER 초대는 OWNER 만")
    void invitationGuards() {
        MemberDtos.InvitationIssued expired = invite(WorkspaceRole.VIEWER);
        entityManager.flush();
        jdbcTemplate.update("update workspace_invitation set expires_at = ? where public_id = ?",
                LocalDateTime.now().minusMinutes(1), expired.invitationId());
        entityManager.clear();
        assertCode(() -> invitationService.preview(stranger.getPublicId(), expired.inviteToken()), MemberErrorCode.INVITATION_EXPIRED);

        MemberDtos.InvitationIssued revoked = invite(WorkspaceRole.VIEWER);
        membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), revoked.invitationId());
        assertCode(() -> invitationService.accept(stranger.getPublicId(), revoked.inviteToken()), MemberErrorCode.INVITATION_INVALID);

        String personal = workspaceService.listMine(owner.getPublicId()).stream()
                .filter(w -> w.type() == WorkspaceType.PERSONAL).findFirst().orElseThrow().workspaceId();
        assertCode(() -> membershipService.invite(owner.getPublicId(), personal,
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.VIEWER, null)), GlobalErrorCode.INVALID_INPUT_VALUE);

        join(designer, WorkspaceRole.ADMIN);
        assertCode(() -> membershipService.invite(designer.getPublicId(), org.workspaceId(),
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.OWNER, null)), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> membershipService.invite(stranger.getPublicId(), org.workspaceId(),
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.VIEWER, null)), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("역할: 마지막 OWNER 는 내리거나 나갈 수 없다(MEMBER-004). OWNER 를 하나 더 두면 된다")
    void lastOwner() {
        assertCode(() -> membershipService.changeRole(owner.getPublicId(), org.workspaceId(), owner.getPublicId(),
                WorkspaceRole.ADMIN), MemberErrorCode.LAST_OWNER);
        assertCode(() -> membershipService.remove(owner.getPublicId(), org.workspaceId(), "me"), MemberErrorCode.LAST_OWNER);

        join(designer, WorkspaceRole.ADMIN);
        // ADMIN 은 OWNER 를 만들 수 없다
        assertCode(() -> membershipService.changeRole(designer.getPublicId(), org.workspaceId(), designer.getPublicId(),
                WorkspaceRole.OWNER), GlobalErrorCode.FORBIDDEN);
        membershipService.changeRole(owner.getPublicId(), org.workspaceId(), designer.getPublicId(), WorkspaceRole.OWNER);
        membershipService.remove(owner.getPublicId(), org.workspaceId(), "me");
        assertThat(membershipService.members(designer.getPublicId(), org.workspaceId()))
                .singleElement().satisfies(m -> assertThat(m.role()).isEqualTo(WorkspaceRole.OWNER));
    }

    @Test
    @DisplayName("행사: 만든 사람은 네 권한, 고객 초대는 그 행사 권한만(공간 멤버 아님), 다시 받으면 합친다, 멤버 회수는 권한도 회수")
    void eventGrants() {
        EventResponse event = eventService.create(owner.getPublicId(), org.workspaceId(),
                EventFixtures.settings("민지 ♥ 준호", "grant-event"));

        assertThat(eventGrantService.myEvents(owner.getPublicId())).singleElement().satisfies(mine -> {
            assertThat(mine.eventId()).isEqualTo(event.eventId());
            assertThat(mine.access().role()).isEqualTo(WorkspaceRole.OWNER);
            assertThat(mine.access().permissions()).containsExactlyInAnyOrderElementsOf(PhotoPermission.all());
        });

        MemberDtos.InvitationIssued issued = eventGrantService.inviteCustomer(owner.getPublicId(), event.eventId(),
                new MemberDtos.EventInvitationRequest(EnumSet.of(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS), "신부"));
        MemberDtos.InvitationPreview preview = invitationService.preview(customer.getPublicId(), issued.inviteToken());
        assertThat(preview.eventName()).isEqualTo("민지 ♥ 준호");
        assertThat(preview.permissions()).containsExactlyInAnyOrder(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS);
        invitationService.accept(customer.getPublicId(), issued.inviteToken());

        assertThat(eventGrantService.myEvents(customer.getPublicId())).singleElement().satisfies(mine -> {
            assertThat(mine.access().role()).isNull();
            assertThat(mine.access().permissions()).containsExactlyInAnyOrder(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS);
        });
        // 고객은 공간 멤버가 아니다 — 공간은 존재를 모르고(404), 사진 권한이 있는 행사는 알지만 운영 권한이 없다(403)
        assertCode(() -> membershipService.members(customer.getPublicId(), org.workspaceId()), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> eventGrantService.grants(customer.getPublicId(), event.eventId()), GlobalErrorCode.FORBIDDEN);

        // 같은 권한이면 MEMBER-003, 더 넓은 권한이면 합친다
        assertCode(() -> invitationService.accept(customer.getPublicId(), eventGrantService.inviteCustomer(owner.getPublicId(),
                event.eventId(), new MemberDtos.EventInvitationRequest(Set.of(PhotoPermission.VIEW_PHOTOS), null)).inviteToken()),
                MemberErrorCode.ALREADY_MEMBER);
        invitationService.accept(customer.getPublicId(), eventGrantService.inviteCustomer(owner.getPublicId(), event.eventId(),
                new MemberDtos.EventInvitationRequest(Set.of(PhotoPermission.BULK_DOWNLOAD), null)).inviteToken());
        assertThat(eventGrantService.grants(owner.getPublicId(), event.eventId()))
                .filteredOn(g -> g.userId().equals(customer.getPublicId())).singleElement()
                .satisfies(g -> assertThat(g.permissions()).containsExactlyInAnyOrder(
                        PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS, PhotoPermission.BULK_DOWNLOAD));

        // 공간 멤버를 회수하면 그 사람의 이 공간 행사 권한도 사라진다. 다시 초대하면 같은 멤버 행이 살아난다
        // 권한 바꾸기는 집합을 통째로 바꾼다
        Long customerGrant = eventGrantService.grants(owner.getPublicId(), event.eventId()).stream()
                .filter(g -> g.userId().equals(customer.getPublicId())).findFirst().orElseThrow().grantId();
        assertThat(eventGrantService.update(owner.getPublicId(), event.eventId(), customerGrant,
                Set.of(PhotoPermission.VIEW_PHOTOS)).permissions()).containsExactly(PhotoPermission.VIEW_PHOTOS);

        join(designer, WorkspaceRole.ADMIN);
        invitationService.accept(designer.getPublicId(), eventGrantService.inviteCustomer(owner.getPublicId(), event.eventId(),
                new MemberDtos.EventInvitationRequest(Set.of(PhotoPermission.VIEW_PHOTOS), null)).inviteToken());
        membershipService.remove(owner.getPublicId(), org.workspaceId(), designer.getPublicId());
        assertThat(eventGrantService.myEvents(designer.getPublicId())).isEmpty();
        join(designer, WorkspaceRole.VIEWER);
        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId()))
                .filteredOn(m -> m.userId().equals(designer.getPublicId())).singleElement()
                .satisfies(m -> assertThat(m.role()).isEqualTo(WorkspaceRole.VIEWER));
    }

    @Test
    @DisplayName("감사 로그: 초대·가입·행사 생성이 남고, 공간 단위로 최신순")
    void auditLog() {
        join(designer, WorkspaceRole.DESIGNER);
        eventService.create(owner.getPublicId(), org.workspaceId(),
                EventFixtures.settings("행사", "audit-event"));
        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();

        AuditLogPage page = auditLogService.workspacePage(workspaceId, null);

        assertThat(page.items()).extracting(AuditLogPage.Item::action)
                .containsExactly("EVENT_CREATED", "MEMBER_JOINED", "MEMBER_INVITED");
        assertThat(page.items().get(0).actorName()).isEqualTo("오너");
        assertThat(page.nextCursor()).isNull();
    }

    // ── helpers ──────────────────────────────

    private MemberDtos.InvitationIssued invite(WorkspaceRole role) {
        return membershipService.invite(owner.getPublicId(), org.workspaceId(), new MemberDtos.MemberInvitationRequest(role, null));
    }

    private void join(User user, WorkspaceRole role) {
        invitationService.accept(user.getPublicId(), invite(role).inviteToken());
    }

    @Test
    @DisplayName("탈퇴 요청: 개인 공간만 있으면 된다 — 조직 공간의 마지막 OWNER 만 MEMBER-004, OWNER 가 더 있으면 된다(R5 L561)")
    void exitRequestAndLastOwner() {
        User personalOnly = userRepository.save(User.localUser("personal-exit@harucut.com", "e", "개인"));
        workspaceService.personalWorkspaceOf(personalOnly.getId());
        workspaceService.requireNotLastOwner(personalOnly.getId());

        // owner 는 org 의 유일한 OWNER 다
        workspaceService.personalWorkspaceOf(owner.getId());
        assertThatThrownBy(() -> workspaceService.requireNotLastOwner(owner.getId()))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(MemberErrorCode.LAST_OWNER);

        membershipRepository.save(WorkspaceMembership.owner(
                workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId(), stranger.getId()));
        entityManager.flush();
        workspaceService.requireNotLastOwner(owner.getId());
    }

    @Test
    @DisplayName("탈퇴를 신청한 OWNER 는 남을 OWNER 로 세지 않는다 — 다른 OWNER 의 탈퇴·나가기·내리기는 MEMBER-004, 떠나는 OWNER 를 내보내는 건 된다")
    void ownerAwaitingDeletionDoesNotCount() {
        join(designer, WorkspaceRole.ADMIN);
        membershipService.changeRole(owner.getPublicId(), org.workspaceId(), designer.getPublicId(), WorkspaceRole.OWNER);
        // designer 가 탈퇴를 신청했다 — 멤버십은 ACTIVE 그대로지만 유예가 끝나면 멤버십째 지워진다(UserExitService.exit)
        userRepository.findById(designer.getId()).orElseThrow().deleteRequested(java.time.LocalDateTime.now());
        entityManager.flush();

        assertCode(() -> workspaceService.requireNotLastOwner(owner.getId()), MemberErrorCode.LAST_OWNER);
        assertCode(() -> membershipService.remove(owner.getPublicId(), org.workspaceId(), "me"), MemberErrorCode.LAST_OWNER);
        assertCode(() -> membershipService.changeRole(owner.getPublicId(), org.workspaceId(), owner.getPublicId(),
                WorkspaceRole.ADMIN), MemberErrorCode.LAST_OWNER);

        membershipService.remove(owner.getPublicId(), org.workspaceId(), designer.getPublicId());
        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId()))
                .singleElement().satisfies(m -> assertThat(m.role()).isEqualTo(WorkspaceRole.OWNER));
    }

    @Test
    @DisplayName("열린 초대 목록: 최신순, 멤버 초대는 permissions 키 없음(null)·메모는 공백을 떼고 비면 null, 행사 고객 초대는 행사 id·권한·메모 — 회수·수락된 것은 빠진다")
    void openInvitations() {
        MemberDtos.InvitationIssued blankEmail = membershipService.invite(owner.getPublicId(), org.workspaceId(),
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.OWNER, "   "));
        MemberDtos.InvitationIssued withEmail = membershipService.invite(owner.getPublicId(), org.workspaceId(),
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.DESIGNER, " designer@harucut.com "));
        EventResponse event = eventService.create(owner.getPublicId(), org.workspaceId(), EventFixtures.settings("행사", "inv-list"));
        MemberDtos.InvitationIssued customerInvite = eventGrantService.inviteCustomer(owner.getPublicId(), event.eventId(),
                new MemberDtos.EventInvitationRequest(EnumSet.of(PhotoPermission.VIEW_PHOTOS), "신부"));
        MemberDtos.InvitationIssued revoked = invite(WorkspaceRole.VIEWER);
        membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), revoked.invitationId());
        MemberDtos.InvitationIssued accepted = invite(WorkspaceRole.VIEWER);
        invitationService.accept(stranger.getPublicId(), accepted.inviteToken());

        List<MemberDtos.Invitation> open = membershipService.invitations(owner.getPublicId(), org.workspaceId());

        assertThat(open).extracting(MemberDtos.Invitation::invitationId)
                .containsExactly(customerInvite.invitationId(), withEmail.invitationId(), blankEmail.invitationId());
        assertThat(open.get(0).kind()).isEqualTo(InvitationKind.EVENT);
        assertThat(open.get(0).eventId()).isEqualTo(event.eventId());
        assertThat(open.get(0).permissions()).containsExactly(PhotoPermission.VIEW_PHOTOS);
        assertThat(open.get(0).note()).isEqualTo("신부");
        assertThat(open.get(0).role()).isNull();
        assertThat(open.get(0).expiresAt()).isEqualTo(customerInvite.expiresAt());
        assertThat(open.get(1).kind()).isEqualTo(InvitationKind.WORKSPACE);
        assertThat(open.get(1).email()).isEqualTo("designer@harucut.com");
        assertThat(open.get(1).role()).isEqualTo(WorkspaceRole.DESIGNER);
        assertThat(open.get(1).permissions()).isNull();
        assertThat(open.get(1).eventId()).isNull();
        assertThat(open.get(2).email()).isNull();
        assertThat(open.get(2).role()).isEqualTo(WorkspaceRole.OWNER);
        assertThat(open).allSatisfy(invitation -> assertThat(invitation.status()).isEqualTo(InvitationStatus.OPEN));

        // 목록·회수는 OWNER·ADMIN 만 — 멤버가 아니면 공간을 모른다(404), 역할이 모자라면 403
        assertCode(() -> membershipService.invitations(customer.getPublicId(), org.workspaceId()), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> membershipService.invitations(stranger.getPublicId(), org.workspaceId()), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> membershipService.revokeInvitation(stranger.getPublicId(), org.workspaceId(), withEmail.invitationId()),
                GlobalErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("초대 회수: 없는 초대·다른 공간의 초대는 GEN-031(그 초대는 열린 채 남는다), 이미 수락된 초대를 회수해도 수락된 채로 남는다")
    void revokeInvitationRules() {
        assertCode(() -> membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), "no-such-invitation"), GlobalErrorCode.NOT_FOUND);

        WorkspaceResponse otherOrg = workspaceService.createOrganization(stranger.getPublicId(), "다른 곳");
        MemberDtos.InvitationIssued foreign = membershipService.invite(stranger.getPublicId(), otherOrg.workspaceId(),
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.VIEWER, null));
        assertCode(() -> membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), foreign.invitationId()), GlobalErrorCode.NOT_FOUND);
        assertThat(membershipService.invitations(stranger.getPublicId(), otherOrg.workspaceId())).hasSize(1);

        MemberDtos.InvitationIssued accepted = invite(WorkspaceRole.VIEWER);
        invitationService.accept(designer.getPublicId(), accepted.inviteToken());
        assertThatCode(() -> membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), accepted.invitationId()))
                .doesNotThrowAnyException();
        entityManager.flush();
        assertThat(jdbcTemplate.queryForObject("select status from workspace_invitation where public_id = ?", String.class, accepted.invitationId()))
                .isEqualTo("ACCEPTED");
        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId())).extracting(MemberDtos.Member::name).contains("디자이너");
    }

    @Test
    @DisplayName("초대 수락 경합: 읽은 뒤 다른 사람이 먼저 써 버렸으면 MEMBER-002 — 멤버가 되지 않는다")
    void acceptLosesRace() {
        MemberDtos.InvitationIssued issued = invite(WorkspaceRole.VIEWER);
        entityManager.flush();
        // 영속성 컨텍스트는 OPEN 으로 알고 있는데 DB 는 이미 ACCEPTED — 다른 트랜잭션이 먼저 커밋한 것과 같다
        jdbcTemplate.update("update workspace_invitation set status = 'ACCEPTED' where public_id = ?", issued.invitationId());

        assertCode(() -> invitationService.accept(stranger.getPublicId(), issued.inviteToken()), MemberErrorCode.INVITATION_INVALID);

        entityManager.clear();
        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId())).extracting(MemberDtos.Member::name).containsExactly("오너");
    }

    @Test
    @DisplayName("역할·회수 권한: ADMIN 은 OWNER 를 내리거나 내보낼 수 없다(GEN-021), 멤버가 아닌 사람은 GEN-031, 제 public id 로 나가도 본인 탈퇴(MEMBER_LEFT)")
    void ownerProtection() {
        join(designer, WorkspaceRole.ADMIN);
        join(stranger, WorkspaceRole.VIEWER);

        assertCode(() -> membershipService.changeRole(designer.getPublicId(), org.workspaceId(), owner.getPublicId(), WorkspaceRole.ADMIN),
                GlobalErrorCode.FORBIDDEN);
        assertCode(() -> membershipService.remove(designer.getPublicId(), org.workspaceId(), owner.getPublicId()), GlobalErrorCode.FORBIDDEN);
        assertCode(() -> membershipService.changeRole(owner.getPublicId(), org.workspaceId(), customer.getPublicId(), WorkspaceRole.ADMIN),
                GlobalErrorCode.NOT_FOUND);
        assertCode(() -> membershipService.remove(owner.getPublicId(), org.workspaceId(), customer.getPublicId()), GlobalErrorCode.NOT_FOUND);
        // VIEWER 는 남을 바꾸거나 내보낼 수 없다 — 자기 자신은 나갈 수 있다
        assertCode(() -> membershipService.changeRole(stranger.getPublicId(), org.workspaceId(), designer.getPublicId(), WorkspaceRole.VIEWER),
                GlobalErrorCode.FORBIDDEN);
        assertCode(() -> membershipService.remove(stranger.getPublicId(), org.workspaceId(), designer.getPublicId()), GlobalErrorCode.FORBIDDEN);

        // 하나뿐인 OWNER 를 OWNER 로 「바꾸는」 것은 막지 않는다(내리는 것이 아니다)
        assertThat(membershipService.changeRole(owner.getPublicId(), org.workspaceId(), owner.getPublicId(), WorkspaceRole.OWNER).role())
                .isEqualTo(WorkspaceRole.OWNER);
        // ADMIN 이 일반 멤버의 역할을 바꾼다 — 응답은 바뀐 역할과 그 사람
        MemberDtos.Member changed = membershipService.changeRole(designer.getPublicId(), org.workspaceId(), stranger.getPublicId(), WorkspaceRole.DESIGNER);
        assertThat(changed.userId()).isEqualTo(stranger.getPublicId());
        assertThat(changed.name()).isEqualTo("남");
        assertThat(changed.role()).isEqualTo(WorkspaceRole.DESIGNER);
        assertThat(changed.joinedAt()).isNotNull();

        membershipService.remove(stranger.getPublicId(), org.workspaceId(), stranger.getPublicId());
        membershipService.remove(owner.getPublicId(), org.workspaceId(), designer.getPublicId());
        entityManager.flush();
        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId())).extracting(MemberDtos.Member::name).containsExactly("오너");
        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        assertThat(auditLogService.workspacePage(workspaceId, null).items()).extracting(AuditLogPage.Item::action)
                .contains("MEMBER_LEFT", "MEMBER_REMOVED", "MEMBER_ROLE_CHANGED");
        // 조직의 OWNER 가 아닌 멤버는 탈퇴 신청을 막지 않는다
        join(customer, WorkspaceRole.ADMIN);
        assertThatCode(() -> workspaceService.requireNotLastOwner(customer.getId())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("행사 초대 수락은 초대를 한 번 쓰고(ACCEPTED·수락자·수락 시각) CUSTOMER_JOINED 를 남긴다 — 쓴 초대·회수한 초대는 미리보기부터 MEMBER-002")
    void eventInvitationIsConsumedOnce() {
        EventResponse event = eventService.create(owner.getPublicId(), org.workspaceId(), EventFixtures.settings("행사", "consume-event"));
        MemberDtos.InvitationIssued issued = eventGrantService.inviteCustomer(owner.getPublicId(), event.eventId(),
                new MemberDtos.EventInvitationRequest(Set.of(PhotoPermission.VIEW_PHOTOS), null));

        invitationService.accept(customer.getPublicId(), issued.inviteToken());
        entityManager.flush();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select status, accepted_by_user_id, accepted_at from workspace_invitation where public_id = ?", issued.invitationId());
        assertThat(row.get("STATUS")).isEqualTo("ACCEPTED");
        assertThat(((Number) row.get("ACCEPTED_BY_USER_ID")).longValue()).isEqualTo(customer.getId());
        assertThat(row.get("ACCEPTED_AT")).isNotNull();
        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        assertThat(auditLogService.workspacePage(workspaceId, null).items())
                .filteredOn(item -> item.action().equals("CUSTOMER_JOINED")).singleElement().satisfies(item -> {
                    assertThat(item.actorName()).isEqualTo("신부");
                    assertThat(item.eventId()).isEqualTo(event.eventId());
                    assertThat(item.targetType()).isEqualTo("INVITATION");
                    assertThat(item.targetId()).isEqualTo(issued.invitationId());
                });
        // 같은 링크를 다른 사람이 다시 쓸 수 없다 — 미리보기에서도 알려 준다
        assertCode(() -> invitationService.preview(stranger.getPublicId(), issued.inviteToken()), MemberErrorCode.INVITATION_INVALID);
        assertCode(() -> invitationService.accept(stranger.getPublicId(), issued.inviteToken()), MemberErrorCode.INVITATION_INVALID);
        assertThat(eventGrantService.myEvents(stranger.getPublicId())).isEmpty();

        MemberDtos.InvitationIssued revoked = invite(WorkspaceRole.VIEWER);
        membershipService.revokeInvitation(owner.getPublicId(), org.workspaceId(), revoked.invitationId());
        assertCode(() -> invitationService.preview(stranger.getPublicId(), revoked.inviteToken()), MemberErrorCode.INVITATION_INVALID);
        assertThat(auditLogService.workspacePage(workspaceId, null).items())
                .filteredOn(item -> item.action().equals("INVITATION_REVOKED")).singleElement().satisfies(item -> {
                    assertThat(item.targetType()).isEqualTo("INVITATION");
                    assertThat(item.targetId()).isEqualTo(revoked.invitationId());
                });
    }

    @Test
    @DisplayName("감사 로그는 나간 것과 내보낸 것을 가른다 — 본인이면 MEMBER_LEFT, 남이 하면 MEMBER_REMOVED, 대상은 그 사람")
    void leftAndRemovedAreDistinct() {
        join(designer, WorkspaceRole.DESIGNER);
        join(stranger, WorkspaceRole.VIEWER);

        membershipService.remove(stranger.getPublicId(), org.workspaceId(), "me");
        membershipService.remove(owner.getPublicId(), org.workspaceId(), designer.getPublicId());

        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        List<AuditLogPage.Item> items = auditLogService.workspacePage(workspaceId, null).items();
        assertThat(items).filteredOn(item -> item.action().equals("MEMBER_LEFT")).singleElement().satisfies(item -> {
            assertThat(item.targetId()).isEqualTo(stranger.getPublicId());
            assertThat(item.actorName()).isEqualTo("남");
            assertThat(item.detail()).contains("VIEWER");
        });
        assertThat(items).filteredOn(item -> item.action().equals("MEMBER_REMOVED")).singleElement().satisfies(item -> {
            assertThat(item.targetId()).isEqualTo(designer.getPublicId());
            assertThat(item.actorName()).isEqualTo("오너");
            assertThat(item.detail()).contains("DESIGNER");
        });
    }

    @Test
    @DisplayName("계정 행이 사라진 멤버십·공간 행이 사라진 멤버십은 목록에서 빠진다 — 목록 전체가 실패하지 않는다")
    void danglingRowsAreSkipped() {
        join(designer, WorkspaceRole.DESIGNER);
        entityManager.flush();
        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        // 하드 삭제 배치가 멤버십보다 계정을 먼저 지운 순간을 만든다(FK 가 없다)
        jdbcTemplate.update("update workspace_membership set user_id = 987654321 where workspace_id = ? and user_id = ?", workspaceId, designer.getId());
        entityManager.clear();

        assertThat(membershipService.members(owner.getPublicId(), org.workspaceId())).extracting(MemberDtos.Member::name).containsExactly("오너");

        jdbcTemplate.update("update workspace_membership set workspace_id = 987654321 where workspace_id = ? and user_id = ?", workspaceId, owner.getId());
        entityManager.clear();
        assertThat(workspaceService.listMine(owner.getPublicId())).extracting(WorkspaceResponse::workspaceId).doesNotContain(org.workspaceId());
    }

    @Test
    @DisplayName("OWNER 가 둘이면 한 명은 스스로 내려올 수 있다 — 응답·목록·감사 로그(from OWNER → to ADMIN)에 반영된다")
    void ownerStepsDownWhenAnotherRemains() {
        join(designer, WorkspaceRole.ADMIN);
        membershipService.changeRole(owner.getPublicId(), org.workspaceId(), designer.getPublicId(), WorkspaceRole.OWNER);

        MemberDtos.Member changed = membershipService.changeRole(owner.getPublicId(), org.workspaceId(), owner.getPublicId(), WorkspaceRole.ADMIN);

        assertThat(changed.role()).isEqualTo(WorkspaceRole.ADMIN);
        assertThat(membershipService.members(designer.getPublicId(), org.workspaceId()))
                .extracting(MemberDtos.Member::name, MemberDtos.Member::role)
                .containsExactly(tuple("오너", WorkspaceRole.ADMIN), tuple("디자이너", WorkspaceRole.OWNER));
        Long workspaceId = workspaceRepository.findByPublicId(org.workspaceId()).orElseThrow().getId();
        assertThat(auditLogService.workspacePage(workspaceId, null).items().get(0)).satisfies(item -> {
            assertThat(item.action()).isEqualTo("MEMBER_ROLE_CHANGED");
            assertThat(item.targetId()).isEqualTo(owner.getPublicId());
            assertThat(item.detail()).contains("\"from\":\"OWNER\"").contains("\"to\":\"ADMIN\"");
        });
        // 이제 남은 OWNER 는 한 명 — 그 사람은 내려올 수 없다
        assertCode(() -> membershipService.changeRole(designer.getPublicId(), org.workspaceId(), designer.getPublicId(), WorkspaceRole.ADMIN),
                MemberErrorCode.LAST_OWNER);
    }
}
