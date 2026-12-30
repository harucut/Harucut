package com.harucut.workspace.controller;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.enums.InvitationKind;
import com.harucut.workspace.enums.InvitationStatus;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.exception.MemberErrorCode;
import com.harucut.workspace.service.MembershipService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;

@SecuredWebMvcTest(WorkspaceMemberController.class)
@DisplayName("WorkspaceMemberController")
class WorkspaceMemberControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "WsUser000001";
    private static final String WORKSPACE = "Ws1aB2cD3eF4";
    private static final String BASE = "/api/auth/workspaces/" + WORKSPACE;
    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-07-29T10:00:00+09:00");

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private MembershipService membershipService;

    @Test
    @DisplayName("멤버 초대는 201 이고 토큰 원문·초대 id·기한을 싣는다 — 경로의 공간 id 와 본문을 그대로 넘긴다")
    void invite() {
        given(membershipService.invite(PUBLIC_ID, WORKSPACE, new MemberDtos.MemberInvitationRequest(WorkspaceRole.DESIGNER, "d@harucut.com")))
                .willReturn(new MemberDtos.InvitationIssued("Inv000000001", "raw-token", AT));

        assertThat(mockMvc.post().uri(BASE + "/invitations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"DESIGNER\",\"email\":\"d@harucut.com\"}").cookie(cookie()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.invitationId", v -> assertThat(v).isEqualTo("Inv000000001"))
                .hasPathSatisfying("$.data.inviteToken", v -> assertThat(v).isEqualTo("raw-token"))
                .hasPathSatisfying("$.data.expiresAt", v -> assertThat(v).asString().satisfies(s -> assertThat(OffsetDateTime.parse(s)).isEqualTo(AT)));
    }

    @Test
    @DisplayName("초대 요청에 role 이 없거나 email 이 이메일 모양이 아니면 400 GEN-003 — 서비스를 부르지 않는다")
    void inviteValidation() {
        assertThat(mockMvc.post().uri(BASE + "/invitations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"d@harucut.com\"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("role"));
        assertThat(mockMvc.post().uri(BASE + "/invitations").contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"VIEWER\",\"email\":\"not-an-email\"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("email"));

        then(membershipService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("열린 초대 목록 — 멤버 초대는 eventId·permissions·note 키가 없고(NON_NULL), 행사 고객 초대는 role·email 키가 없다")
    void invitations() {
        given(membershipService.invitations(PUBLIC_ID, WORKSPACE)).willReturn(List.of(
                new MemberDtos.Invitation("InvMember0001", InvitationKind.WORKSPACE, null, WorkspaceRole.ADMIN, null,
                        "a@harucut.com", null, AT, InvitationStatus.OPEN),
                new MemberDtos.Invitation("InvEvent00001", InvitationKind.EVENT, "Ev0000000001", null,
                        EnumSet.of(PhotoPermission.VIEW_PHOTOS), null, "신랑신부", AT, InvitationStatus.OPEN)));

        assertThat(mockMvc.get().uri(BASE + "/invitations").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].invitationId", v -> assertThat(v).isEqualTo("InvMember0001"))
                .hasPathSatisfying("$.data[0].kind", v -> assertThat(v).isEqualTo("WORKSPACE"))
                .hasPathSatisfying("$.data[0].role", v -> assertThat(v).isEqualTo("ADMIN"))
                .hasPathSatisfying("$.data[0].email", v -> assertThat(v).isEqualTo("a@harucut.com"))
                .hasPathSatisfying("$.data[0].status", v -> assertThat(v).isEqualTo("OPEN"))
                .doesNotHavePath("$.data[0].eventId")
                .doesNotHavePath("$.data[0].permissions")
                .doesNotHavePath("$.data[0].note")
                .doesNotHavePath("$.data[0].inviteToken")
                .hasPathSatisfying("$.data[1].kind", v -> assertThat(v).isEqualTo("EVENT"))
                .hasPathSatisfying("$.data[1].eventId", v -> assertThat(v).isEqualTo("Ev0000000001"))
                .hasPathSatisfying("$.data[1].permissions", v -> assertThat(v).isEqualTo(List.of("VIEW_PHOTOS")))
                .hasPathSatisfying("$.data[1].note", v -> assertThat(v).isEqualTo("신랑신부"))
                .doesNotHavePath("$.data[1].role")
                .doesNotHavePath("$.data[1].email");
    }

    @Test
    @DisplayName("초대 회수는 200 이고 경로의 공간·초대 id 로 서비스를 부른다, 없는 초대는 404 GEN-031")
    void revokeInvitation() {
        assertThat(mockMvc.post().uri(BASE + "/invitations/Inv000000001/revoke").cookie(cookie())).hasStatusOk();
        then(membershipService).should().revokeInvitation(PUBLIC_ID, WORKSPACE, "Inv000000001");

        willThrow(new BusinessException(GlobalErrorCode.NOT_FOUND))
                .given(membershipService).revokeInvitation(PUBLIC_ID, WORKSPACE, "InvMissing001");
        assertThat(mockMvc.post().uri(BASE + "/invitations/InvMissing001/revoke").cookie(cookie()))
                .hasStatus(HttpStatus.NOT_FOUND)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-031"));
    }

    @Test
    @DisplayName("멤버 목록은 사용자 public id·이름·역할·가입 시각을 싣는다")
    void members() {
        given(membershipService.members(PUBLIC_ID, WORKSPACE))
                .willReturn(List.of(new MemberDtos.Member("User00000002", "디자이너", WorkspaceRole.DESIGNER, AT)));

        assertThat(mockMvc.get().uri(BASE + "/members").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].userId", v -> assertThat(v).isEqualTo("User00000002"))
                .hasPathSatisfying("$.data[0].name", v -> assertThat(v).isEqualTo("디자이너"))
                .hasPathSatisfying("$.data[0].role", v -> assertThat(v).isEqualTo("DESIGNER"))
                .hasPathSatisfying("$.data[0].joinedAt", v -> assertThat(v).asString().satisfies(s -> assertThat(OffsetDateTime.parse(s)).isEqualTo(AT)));
    }

    @Test
    @DisplayName("역할 변경은 경로의 대상과 본문의 역할을 넘기고 바뀐 멤버를 돌려준다 — role 이 없으면 400 GEN-003, 마지막 OWNER 는 409 MEMBER-004")
    void changeRole() {
        given(membershipService.changeRole(PUBLIC_ID, WORKSPACE, "User00000002", WorkspaceRole.ADMIN))
                .willReturn(new MemberDtos.Member("User00000002", "디자이너", WorkspaceRole.ADMIN, AT));

        assertThat(mockMvc.patch().uri(BASE + "/members/User00000002").contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"ADMIN\"}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.userId", v -> assertThat(v).isEqualTo("User00000002"))
                .hasPathSatisfying("$.data.role", v -> assertThat(v).isEqualTo("ADMIN"));

        assertThat(mockMvc.patch().uri(BASE + "/members/User00000002").contentType(MediaType.APPLICATION_JSON)
                .content("{}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));

        given(membershipService.changeRole(PUBLIC_ID, WORKSPACE, PUBLIC_ID, WorkspaceRole.VIEWER))
                .willThrow(new BusinessException(MemberErrorCode.LAST_OWNER));
        assertThat(mockMvc.patch().uri(BASE + "/members/" + PUBLIC_ID).contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"VIEWER\"}").cookie(cookie()))
                .hasStatus(MemberErrorCode.LAST_OWNER.getHttpStatus())
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("MEMBER-004"));
    }

    @Test
    @DisplayName("멤버 회수는 200 이고 경로의 userId(me 포함)를 그대로 넘긴다")
    void remove() {
        assertThat(mockMvc.delete().uri(BASE + "/members/me").cookie(cookie())).hasStatusOk();
        then(membershipService).should().remove(PUBLIC_ID, WORKSPACE, "me");

        assertThat(mockMvc.delete().uri(BASE + "/members/User00000002").cookie(cookie())).hasStatusOk();
        then(membershipService).should().remove(PUBLIC_ID, WORKSPACE, "User00000002");
    }

    @Test
    @DisplayName("비로그인은 401 이고 서비스를 부르지 않는다")
    void unauthenticated() {
        assertThat(mockMvc.get().uri(BASE + "/members")).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(mockMvc.delete().uri(BASE + "/members/me")).hasStatus(HttpStatus.UNAUTHORIZED);

        then(membershipService).shouldHaveNoInteractions();
    }

    private Cookie cookie() {
        return AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE);
    }
}
