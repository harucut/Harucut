package com.harucut.workspace.service;

import com.harucut.common.utils.OpaqueTokens;
import com.harucut.support.FixedClockConfig;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.entity.WorkspaceInvitation;
import com.harucut.workspace.entity.WorkspaceMembership;
import com.harucut.workspace.enums.InvitationKind;
import com.harucut.workspace.enums.InvitationStatus;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.repository.WorkspaceInvitationRepository;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

@DisplayName("초대 발급·초대 엔티티·개인 공간 만들기 — 단위")
class InvitationIssuerTest {

    private static final LocalDateTime NOW = FixedClockConfig.FIXED_NOW;

    private final WorkspaceInvitationRepository invitationRepository = mock(WorkspaceInvitationRepository.class);

    @Test
    @DisplayName("발급: 기한은 지금 + ttl, DB 에는 토큰 해시만 남기고 원문은 응답에만 싣는다 — 저장된 초대의 id 를 돌려준다")
    void issue() {
        given(invitationRepository.save(any(WorkspaceInvitation.class))).willAnswer(invocation -> invocation.getArgument(0));
        InvitationIssuer issuer = new InvitationIssuer(invitationRepository, FixedClockConfig.at(NOW), Duration.ofDays(3));

        MemberDtos.InvitationIssued issued = issuer.issue((tokenHash, expiresAt) ->
                WorkspaceInvitation.member(10L, WorkspaceRole.DESIGNER, "a@harucut.com", tokenHash, expiresAt, 1L));

        ArgumentCaptor<WorkspaceInvitation> saved = ArgumentCaptor.forClass(WorkspaceInvitation.class);
        then(invitationRepository).should().save(saved.capture());
        assertThat(saved.getValue().getExpiresAt()).isEqualTo(NOW.plusDays(3));
        assertThat(saved.getValue().getTokenHash()).isEqualTo(OpaqueTokens.hash(issued.inviteToken())).isNotEqualTo(issued.inviteToken());
        assertThat(issued.invitationId()).isEqualTo(saved.getValue().getPublicId());
        assertThat(issued.expiresAt().toLocalDateTime()).isEqualTo(NOW.plusDays(3));
        assertThat(issued.expiresAt().getOffset()).isEqualTo(ZoneOffset.ofHours(9));
        assertThat(issued.inviteToken()).isNotBlank();
    }

    @Test
    @DisplayName("발급할 때마다 토큰이 다르다")
    void tokensDiffer() {
        given(invitationRepository.save(any(WorkspaceInvitation.class))).willAnswer(invocation -> invocation.getArgument(0));
        InvitationIssuer issuer = new InvitationIssuer(invitationRepository, FixedClockConfig.at(NOW), Duration.ofDays(7));

        String first = issuer.issue((hash, expires) -> WorkspaceInvitation.member(10L, WorkspaceRole.VIEWER, null, hash, expires, 1L)).inviteToken();
        String second = issuer.issue((hash, expires) -> WorkspaceInvitation.member(10L, WorkspaceRole.VIEWER, null, hash, expires, 1L)).inviteToken();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    @DisplayName("초대 엔티티: 멤버 초대는 권한이 빈 집합, 행사 고객 초대는 권한의 사본을 갖는다 — 기한 정각부터 만료, 회수는 열린 초대만 바꾼다")
    void invitationEntity() {
        WorkspaceInvitation member = WorkspaceInvitation.member(10L, WorkspaceRole.DESIGNER, "a@harucut.com", "hash", NOW.plusDays(7), 1L);
        assertThat(member.getKind()).isEqualTo(InvitationKind.WORKSPACE);
        assertThat(member.getPermissions()).isEmpty();
        assertThat(member.getEventId()).isNull();
        assertThat(member.getStatus()).isEqualTo(InvitationStatus.OPEN);

        Set<PhotoPermission> source = EnumSet.of(PhotoPermission.VIEW_PHOTOS);
        WorkspaceInvitation customer = WorkspaceInvitation.eventCustomer(10L, 7L, source, "신부", "hash2", NOW.plusDays(7), 1L);
        source.add(PhotoPermission.BULK_DOWNLOAD);
        assertThat(customer.getKind()).isEqualTo(InvitationKind.EVENT);
        assertThat(customer.getPermissions()).containsExactly(PhotoPermission.VIEW_PHOTOS);
        assertThat(customer.getRole()).isNull();
        assertThat(customer.getNote()).isEqualTo("신부");
        assertThat(WorkspaceInvitation.eventCustomer(10L, 7L, Set.of(), null, "hash3", NOW, 1L).getPermissions()).isEmpty();

        assertThat(member.expiredAt(NOW.plusDays(7).minusSeconds(1))).isFalse();
        assertThat(member.expiredAt(NOW.plusDays(7))).isTrue();

        member.revoke();
        assertThat(member.getStatus()).isEqualTo(InvitationStatus.REVOKED);
        // 이미 수락된 초대는 회수해도 수락된 채로 남는다
        ReflectionTestUtils.setField(customer, "status", InvitationStatus.ACCEPTED);
        customer.revoke();
        assertThat(customer.getStatus()).isEqualTo(InvitationStatus.ACCEPTED);

        customer.accepted(5L, NOW);
        assertThat(customer.getAcceptedByUserId()).isEqualTo(5L);
        assertThat(customer.getAcceptedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("개인 공간: 소유자 없이는 만들 수 없다, 만들면 소유자 OWNER 멤버십을 함께 넣는다 — 경합 뒤 다시 읽어도 없으면 실패로 끝낸다")
    void personalWorkspaceCreator() {
        assertThatThrownBy(() -> Workspace.personal(null)).isInstanceOf(IllegalArgumentException.class);

        WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
        WorkspaceMembershipRepository membershipRepository = mock(WorkspaceMembershipRepository.class);
        PersonalWorkspaceCreator creator = new PersonalWorkspaceCreator(workspaceRepository, membershipRepository);
        given(workspaceRepository.saveAndFlush(any(Workspace.class))).willAnswer(invocation -> {
            Workspace saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 10L);
            return saved;
        });

        Workspace created = creator.create(1L);

        assertThat(created.isPersonal()).isTrue();
        ArgumentCaptor<WorkspaceMembership> membership = ArgumentCaptor.forClass(WorkspaceMembership.class);
        then(membershipRepository).should().save(membership.capture());
        assertThat(membership.getValue().getWorkspaceId()).isEqualTo(10L);
        assertThat(membership.getValue().getUserId()).isEqualTo(1L);
        assertThat(membership.getValue().getRole()).isEqualTo(WorkspaceRole.OWNER);

        given(workspaceRepository.findByPersonalOwnerUserId(1L)).willReturn(Optional.of(created));
        given(workspaceRepository.findByPersonalOwnerUserId(2L)).willReturn(Optional.empty());
        assertThat(creator.find(1L)).isSameAs(created);
        assertThatThrownBy(() -> creator.find(2L)).isInstanceOf(IllegalStateException.class).hasMessageContaining("userId=2");
    }
}
