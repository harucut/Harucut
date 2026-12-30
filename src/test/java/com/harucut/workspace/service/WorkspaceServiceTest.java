package com.harucut.workspace.service;

import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.support.UserFixtures;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.repository.EventGrantRepository;
import com.harucut.project.repository.ProjectMembershipRepository;
import com.harucut.storage.service.S3Deleter;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.WorkspaceResponse;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.enums.MembershipStatus;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.enums.WorkspaceType;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@DisplayName("WorkspaceService")
class WorkspaceServiceTest {

    private static final Long USER_ID = 1L;

    @Mock
    private WorkspaceRepository workspaceRepository;

    @Mock
    private WorkspaceMembershipRepository membershipRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PersonalWorkspaceCreator personalWorkspaceCreator;

    @Mock
    private AssetRepository assetRepository;

    @Mock
    private S3Deleter s3Deleter;

    @Mock
    private EventGrantRepository grantRepository;

    @Mock
    private ProjectMembershipRepository projectMembershipRepository;

    @InjectMocks
    private WorkspaceService workspaceService;

    private Workspace personal;

    @BeforeEach
    void setUp() {
        personal = Workspace.personal(USER_ID);
        ReflectionTestUtils.setField(personal, "id", 10L);
    }

    @Nested
    @DisplayName("personalWorkspaceOf — 지연 생성")
    class PersonalWorkspace {

        @Test
        @DisplayName("이미 있으면 그대로 돌려주고 만들지 않는다")
        void existing() {
            given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.of(personal));

            assertThat(workspaceService.personalWorkspaceOf(USER_ID)).isSameAs(personal);
            then(personalWorkspaceCreator).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("없으면 새 트랜잭션에서 만든다")
        void createsWhenAbsent() {
            given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.empty());
            given(personalWorkspaceCreator.create(USER_ID)).willReturn(personal);

            assertThat(workspaceService.personalWorkspaceOf(USER_ID)).isSameAs(personal);
        }

        @Test
        @DisplayName("동시 요청이 먼저 만들어 유니크에 걸리면 새 트랜잭션에서 다시 읽는다")
        void raceReadsWinner() {
            given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.empty());
            given(personalWorkspaceCreator.create(USER_ID))
                    .willThrow(new DataIntegrityViolationException("uk_workspace_personal_owner"));
            given(personalWorkspaceCreator.find(USER_ID)).willReturn(personal);

            assertThat(workspaceService.personalWorkspaceOf(USER_ID)).isSameAs(personal);
        }
    }

    @Test
    @DisplayName("listMine: 개인 공간을 보장한 뒤 활성 멤버십의 공간과 역할을 돌려준다")
    void listMine() {
        User user = UserFixtures.withId(User.localUser("me@harucut.com", "encoded", "나"), USER_ID);
        given(userRepository.getByPublicId(user.getPublicId())).willReturn(user);
        given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.of(personal));
        given(membershipRepository.findAllByUserIdAndStatus(USER_ID, MembershipStatus.ACTIVE))
                .willReturn(List.of(WorkspaceMembership.owner(10L, USER_ID)));
        given(workspaceRepository.findAllById(anyList())).willReturn(List.of(personal));

        List<WorkspaceResponse> mine = workspaceService.listMine(user.getPublicId());

        assertThat(mine).singleElement().satisfies(w -> {
            assertThat(w.workspaceId()).isEqualTo(personal.getPublicId());
            assertThat(w.type()).isEqualTo(WorkspaceType.PERSONAL);
            assertThat(w.role()).isEqualTo(WorkspaceRole.OWNER);
        });
    }

    @Test
    @DisplayName("createOrganization: 조직 공간을 만들고 만든 사람을 OWNER 로 넣는다")
    void createOrganization() {
        User user = UserFixtures.withId(User.localUser("me@harucut.com", "encoded", "나"), USER_ID);
        given(userRepository.getByPublicId(user.getPublicId())).willReturn(user);
        given(workspaceRepository.save(org.mockito.ArgumentMatchers.any())).willAnswer(invocation -> {
            Workspace saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 20L);
            return saved;
        });

        WorkspaceResponse response = workspaceService.createOrganization(user.getPublicId(), "웨딩팀");

        assertThat(response.type()).isEqualTo(WorkspaceType.ORGANIZATION);
        assertThat(response.role()).isEqualTo(WorkspaceRole.OWNER);
        org.mockito.ArgumentCaptor<WorkspaceMembership> membership = org.mockito.ArgumentCaptor.captor();
        then(membershipRepository).should().save(membership.capture());
        assertThat(membership.getValue().getWorkspaceId()).isEqualTo(20L);
        assertThat(membership.getValue().getRole()).isEqualTo(WorkspaceRole.OWNER);
    }

    @Nested
    @DisplayName("requireRole — 공간 권한")
    class RequireRole {

        @Test
        @DisplayName("멤버이고 역할이 맞으면 공간을 돌려준다")
        void allowed() {
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.owner(10L, USER_ID)));

            assertThat(workspaceService.requireRole("Ws", USER_ID, Set.of(WorkspaceRole.OWNER))).isSameAs(personal);
        }

        @Test
        @DisplayName("멤버가 아니면 404 — 공간이 있다는 사실도 알리지 않는다")
        void notMember() {
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> workspaceService.requireRole("Ws", USER_ID, Set.of(WorkspaceRole.OWNER)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
        }

        @Test
        @DisplayName("멤버인데 역할이 모자라면 403 이다")
        void insufficientRole() {
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.owner(10L, USER_ID)));

            assertThatThrownBy(() -> workspaceService.requireRole("Ws", USER_ID, Set.of(WorkspaceRole.VIEWER)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.FORBIDDEN);
        }

        @Test
        @DisplayName("없는 공간은 404 다")
        void unknownWorkspace() {
            given(workspaceRepository.findByPublicId("Nope")).willReturn(Optional.empty());

            assertThatThrownBy(() -> workspaceService.requireRole("Nope", USER_ID, Set.of(WorkspaceRole.OWNER)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
            then(membershipRepository).should(never()).findByWorkspaceIdAndUserIdAndStatus(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    @DisplayName("deleteForUser: 개인 공간의 자산 → 행사 권한 → 프로젝트 권한 → 멤버십 → 개인 공간 순으로 지운다(FK). 자산 파일은 커밋 후")
    void deleteForUser() {
        given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.of(personal));
        given(assetRepository.findKeysByWorkspaceId(10L)).willReturn(List.of("uploads/users/x/assets/a.png"));

        workspaceService.deleteForUser(USER_ID);

        InOrder order = inOrder(assetRepository, grantRepository, projectMembershipRepository, membershipRepository, workspaceRepository);
        order.verify(assetRepository).deleteByWorkspaceId(10L);
        order.verify(grantRepository).deleteByUserId(USER_ID);   // 행사 사진 권한도 — 행사는 조직 공간 것이라 남는다
        order.verify(projectMembershipRepository).deleteByUserId(USER_ID);
        order.verify(membershipRepository).deleteByUserId(USER_ID);
        order.verify(workspaceRepository).deletePersonalByOwner(USER_ID);
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/users/x/assets/a.png"));
    }

    @Nested
    @DisplayName("requireAccess·requireOrganizationAccess — 통과한 역할을 함께 돌려준다")
    class RequireAccess {

        @Test
        @DisplayName("requireAccess 는 공간과 내 활성 역할을 돌려준다")
        void returnsRole() {
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.member(10L, USER_ID, WorkspaceRole.DESIGNER)));

            WorkspaceService.Access access = workspaceService.requireAccess("Ws", USER_ID, WorkspaceRole.ALL);

            assertThat(access.workspace()).isSameAs(personal);
            assertThat(access.role()).isEqualTo(WorkspaceRole.DESIGNER);
        }

        @Test
        @DisplayName("조직 공간 관문: 조직 공간이면 통과(역할 포함), 개인 공간이면 넘겨받은 문구로 GEN-002")
        void organizationOnly() {
            Workspace organization = Workspace.organization("웨딩홀");
            ReflectionTestUtils.setField(organization, "id", 20L);
            given(workspaceRepository.findByPublicId("Org")).willReturn(Optional.of(organization));
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(20L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.member(20L, USER_ID, WorkspaceRole.ADMIN)));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.owner(10L, USER_ID)));

            WorkspaceService.Access access = workspaceService.requireOrganizationAccess("Org", USER_ID, WorkspaceRole.ADMINS, "개인 공간 불가");
            assertThat(access.workspace()).isSameAs(organization);
            assertThat(access.role()).isEqualTo(WorkspaceRole.ADMIN);

            assertThatThrownBy(() -> workspaceService.requireOrganizationAccess("Ws", USER_ID, WorkspaceRole.ALL, "개인 공간 불가"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
                        assertThat(e.getMessage()).contains("개인 공간 불가");
                    });
        }

        @Test
        @DisplayName("조직 공간 관문도 권한을 먼저 본다 — 개인 공간이어도 멤버가 아니면 404, 역할이 모자라면 403(개인 공간 문구가 아니다)")
        void organizationChecksMembershipFirst() {
            given(workspaceRepository.findByPublicId("Ws")).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.empty(), Optional.of(WorkspaceMembership.member(10L, USER_ID, WorkspaceRole.VIEWER)));

            assertCode(() -> workspaceService.requireOrganizationAccess("Ws", USER_ID, WorkspaceRole.ALL, "개인 공간 불가"), GlobalErrorCode.NOT_FOUND);
            assertCode(() -> workspaceService.requireOrganizationAccess("Ws", USER_ID, WorkspaceRole.ADMINS, "개인 공간 불가"), GlobalErrorCode.FORBIDDEN);
            assertCode(() -> workspaceService.requireOrganizationAccess("Nope", USER_ID, WorkspaceRole.ALL, "개인 공간 불가"), GlobalErrorCode.NOT_FOUND);
        }

        @Test
        @DisplayName("내부 id 판정: 없는 공간은 404(멤버십을 보지 않는다), 있으면 같은 규칙으로 본다")
        void byInternalId() {
            given(workspaceRepository.findById(99L)).willReturn(Optional.empty());
            given(workspaceRepository.findById(10L)).willReturn(Optional.of(personal));
            given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                    .willReturn(Optional.of(WorkspaceMembership.member(10L, USER_ID, WorkspaceRole.VIEWER)));

            assertCode(() -> workspaceService.requireRole(99L, USER_ID, WorkspaceRole.ALL), GlobalErrorCode.NOT_FOUND);
            assertThat(workspaceService.requireRole(10L, USER_ID, WorkspaceRole.ALL)).isSameAs(personal);
            assertCode(() -> workspaceService.requireRole(10L, USER_ID, WorkspaceRole.ADMINS), GlobalErrorCode.FORBIDDEN);
            then(membershipRepository).should(never()).findByWorkspaceIdAndUserIdAndStatus(
                    org.mockito.ArgumentMatchers.eq(99L), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    @DisplayName("isMember: 공간 id 가 없으면(null) 조회 없이 거짓, 활성 멤버십이 있으면 참·없으면 거짓")
    void isMember() {
        given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(10L, USER_ID, MembershipStatus.ACTIVE))
                .willReturn(Optional.of(WorkspaceMembership.owner(10L, USER_ID)));
        given(membershipRepository.findByWorkspaceIdAndUserIdAndStatus(11L, USER_ID, MembershipStatus.ACTIVE)).willReturn(Optional.empty());

        assertThat(workspaceService.isMember(null, USER_ID)).isFalse();
        assertThat(workspaceService.isMember(10L, USER_ID)).isTrue();
        assertThat(workspaceService.isMember(11L, USER_ID)).isFalse();
        then(membershipRepository).should(never()).findByWorkspaceIdAndUserIdAndStatus(
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("탈퇴 신청 관문: OWNER 가 아닌 멤버십은 세지 않는다 — 그 공간의 OWNER 를 잠그지도, 회원 잠금 쿼리(IN ())를 보내지도 않는다")
    void notLastOwnerIgnoresNonOwnerMemberships() {
        given(membershipRepository.findAllByUserIdAndStatus(USER_ID, MembershipStatus.ACTIVE))
                .willReturn(List.of(WorkspaceMembership.member(20L, USER_ID, WorkspaceRole.ADMIN)));

        assertThatCode(() -> workspaceService.requireNotLastOwner(USER_ID)).doesNotThrowAnyException();

        then(membershipRepository).should(never()).lockActiveOwnerUserIds(any());
        then(userRepository).should(never()).lockStayingIds(any());
        then(workspaceRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("조직 판정: id 가 null 이면 저장소를 보지 않고 빈 값, 개인 공간·없는 id 도 빈 값, 조직 공간이면 그 공간")
    void organizationById() {
        Workspace org = Workspace.organization("스튜디오");
        given(workspaceRepository.findById(10L)).willReturn(Optional.of(personal));
        given(workspaceRepository.findById(20L)).willReturn(Optional.of(org));
        given(workspaceRepository.findById(30L)).willReturn(Optional.empty());

        assertThat(workspaceService.organization(null)).isEmpty();
        then(workspaceRepository).should(never()).findById(any());
        assertThat(workspaceService.organization(10L)).isEmpty();
        assertThat(workspaceService.organization(20L)).containsSame(org);
        assertThat(workspaceService.organization(30L)).isEmpty();
    }

    @Test
    @DisplayName("응답 조립: 내부 id → public id, null·없는 id 면 null. 참여 중단: 쓸 수 있는 OWNER 가 0 명일 때만")
    void publicIdAndParticipation() {
        given(workspaceRepository.findById(10L)).willReturn(Optional.of(personal));
        given(workspaceRepository.findById(30L)).willReturn(Optional.empty());
        assertThat(workspaceService.publicIdOf(10L)).isEqualTo(personal.getPublicId()).isNotEmpty();
        assertThat(workspaceService.publicIdOf(30L)).isNull();
        assertThat(workspaceService.publicIdOf(null)).isNull();
        then(workspaceRepository).should(never()).findById(org.mockito.ArgumentMatchers.isNull());

        given(membershipRepository.countUsableOwners(10L)).willReturn(0L, 1L, 2L);
        assertThat(workspaceService.participationSuspended(10L)).isTrue();
        assertThat(workspaceService.participationSuspended(10L)).isFalse();
        assertThat(workspaceService.participationSuspended(10L)).isFalse();
    }
}
