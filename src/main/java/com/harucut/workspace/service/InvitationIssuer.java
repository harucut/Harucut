package com.harucut.workspace.service;

import com.harucut.common.utils.OpaqueTokens;
import com.harucut.common.utils.Times;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.entity.WorkspaceInvitation;
import com.harucut.workspace.repository.WorkspaceInvitationRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.BiFunction;

/**
 * 초대 발급 — 토큰과 기한을 만들고 초대를 저장한다. 멤버 초대와 행사 고객 초대가 같은 기한(workspace.invitation-ttl)과 같은 토큰 규칙을 쓴다.
 * 토큰 원문은 돌려주는 응답에만 있고 DB 에는 해시만 남는다. 호출자의 트랜잭션에 참여한다.
 */
@Component
public class InvitationIssuer {

    private final WorkspaceInvitationRepository invitationRepository;
    private final Clock clock;
    private final Duration ttl;

    public InvitationIssuer(WorkspaceInvitationRepository invitationRepository, Clock clock,
                            @Value("${workspace.invitation-ttl:7d}") Duration ttl) {
        this.invitationRepository = invitationRepository;
        this.clock = clock;
        this.ttl = ttl;
    }

    /** @param draft (토큰 해시, 만료 시각) → 저장할 초대 — {@code WorkspaceInvitation.member}·{@code eventCustomer} */
    public MemberDtos.InvitationIssued issue(BiFunction<String, LocalDateTime, WorkspaceInvitation> draft) {
        String token = OpaqueTokens.generate();
        LocalDateTime expiresAt = LocalDateTime.now(clock).plus(ttl);
        WorkspaceInvitation invitation = invitationRepository.save(draft.apply(OpaqueTokens.hash(token), expiresAt));
        return new MemberDtos.InvitationIssued(invitation.getPublicId(), token, Times.offset(expiresAt, clock));
    }
}
