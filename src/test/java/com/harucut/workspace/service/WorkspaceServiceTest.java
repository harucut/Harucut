package com.harucut.workspace.service;

import com.harucut.support.UserFixtures;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.repository.EventGrantRepository;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    @DisplayName("deleteForUser: 개인 공간의 자산 → 행사 권한 → 멤버십 → 개인 공간 순으로 지운다(FK). 자산 파일은 커밋 후")
    void deleteForUser() {
        given(workspaceRepository.findByPersonalOwnerUserId(USER_ID)).willReturn(Optional.of(personal));
        given(assetRepository.findKeysByWorkspaceId(10L)).willReturn(List.of("uploads/users/x/assets/a.png"));

        workspaceService.deleteForUser(USER_ID);

        InOrder order = inOrder(assetRepository, grantRepository, membershipRepository, workspaceRepository);
        order.verify(assetRepository).deleteByWorkspaceId(10L);
        order.verify(grantRepository).deleteByUserId(USER_ID);   // 행사 사진 권한도 — 행사는 조직 공간 것이라 남는다
        order.verify(membershipRepository).deleteByUserId(USER_ID);
        order.verify(workspaceRepository).deletePersonalByOwner(USER_ID);
        then(s3Deleter).should().deleteAfterCommit(List.of("uploads/users/x/assets/a.png"));
    }
}
