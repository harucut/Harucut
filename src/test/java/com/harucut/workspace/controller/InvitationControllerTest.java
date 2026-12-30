package com.harucut.workspace.controller;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.enums.InvitationKind;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.exception.MemberErrorCode;
import com.harucut.workspace.service.InvitationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(InvitationController.class)
@DisplayName("InvitationController")
class InvitationControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "WsUser000001";
    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-07-29T10:00:00+09:00");

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private InvitationService invitationService;

    @Test
    @DisplayName("미리보기 — 멤버 초대는 공간 이름·역할·초대한 사람을 싣고 eventName·permissions 키가 없다(NON_NULL)")
    void previewMember() {
        given(invitationService.preview(PUBLIC_ID, "raw-token")).willReturn(new MemberDtos.InvitationPreview(
                InvitationKind.WORKSPACE, "웨딩홀", null, WorkspaceRole.DESIGNER, null, "오너", AT));

        assertThat(post("/preview", "{\"token\":\"raw-token\"}"))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.kind", v -> assertThat(v).isEqualTo("WORKSPACE"))
                .hasPathSatisfying("$.data.workspaceName", v -> assertThat(v).isEqualTo("웨딩홀"))
                .hasPathSatisfying("$.data.role", v -> assertThat(v).isEqualTo("DESIGNER"))
                .hasPathSatisfying("$.data.invitedByName", v -> assertThat(v).isEqualTo("오너"))
                .hasPathSatisfying("$.data.expiresAt", v -> assertThat(v).asString().satisfies(s -> assertThat(OffsetDateTime.parse(s)).isEqualTo(AT)))
                .doesNotHavePath("$.data.eventName")
                .doesNotHavePath("$.data.permissions");
    }

    @Test
    @DisplayName("수락 — 행사 고객 초대는 행사 id·사진 권한을 싣고 workspaceId·role 키가 없다(NON_NULL)")
    void acceptEvent() {
        given(invitationService.accept(PUBLIC_ID, "raw-token")).willReturn(new MemberDtos.InvitationAccepted(
                InvitationKind.EVENT, null, "Ev0000000001", null, EnumSet.of(PhotoPermission.VIEW_PHOTOS)));

        assertThat(post("/accept", "{\"token\":\"raw-token\"}"))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.kind", v -> assertThat(v).isEqualTo("EVENT"))
                .hasPathSatisfying("$.data.eventId", v -> assertThat(v).isEqualTo("Ev0000000001"))
                .hasPathSatisfying("$.data.permissions", v -> assertThat(v).isEqualTo(List.of("VIEW_PHOTOS")))
                .doesNotHavePath("$.data.workspaceId")
                .doesNotHavePath("$.data.role");
    }

    @Test
    @DisplayName("초대 오류 코드가 그대로 나간다 — 기한 지남 MEMBER-001, 무효 MEMBER-002, 이미 같은 권한 MEMBER-003")
    void errorCodes() {
        given(invitationService.preview(PUBLIC_ID, "expired")).willThrow(new BusinessException(MemberErrorCode.INVITATION_EXPIRED));
        given(invitationService.accept(PUBLIC_ID, "used")).willThrow(new BusinessException(MemberErrorCode.INVITATION_INVALID));
        given(invitationService.accept(PUBLIC_ID, "member")).willThrow(new BusinessException(MemberErrorCode.ALREADY_MEMBER));

        assertThat(post("/preview", "{\"token\":\"expired\"}"))
                .hasStatus(MemberErrorCode.INVITATION_EXPIRED.getHttpStatus())
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("MEMBER-001"));
        assertThat(post("/accept", "{\"token\":\"used\"}"))
                .hasStatus(MemberErrorCode.INVITATION_INVALID.getHttpStatus())
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("MEMBER-002"));
        assertThat(post("/accept", "{\"token\":\"member\"}"))
                .hasStatus(MemberErrorCode.ALREADY_MEMBER.getHttpStatus())
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("MEMBER-003"));
    }

    @Test
    @DisplayName("token 이 비었거나 100자를 넘으면 400 GEN-003 — 서비스를 부르지 않는다")
    void tokenValidation() {
        assertThat(post("/preview", "{\"token\":\" \"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("token"));
        assertThat(post("/accept", "{\"token\":\"" + "a".repeat(101) + "\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        given(invitationService.accept(PUBLIC_ID, "a".repeat(100))).willReturn(new MemberDtos.InvitationAccepted(
                InvitationKind.WORKSPACE, "Ws1aB2cD3eF4", null, WorkspaceRole.VIEWER, null));
        assertThat(post("/accept", "{\"token\":\"" + "a".repeat(100) + "\"}")).hasStatusOk();

        then(invitationService).should().accept(PUBLIC_ID, "a".repeat(100));
        then(invitationService).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("비로그인은 401 이다 — 토큰만으로는 미리보기도 못 한다")
    void unauthenticated() {
        assertThat(mockMvc.post().uri("/api/auth/invitations/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"raw-token\"}"))
                .hasStatus(HttpStatus.UNAUTHORIZED);

        then(invitationService).shouldHaveNoInteractions();
    }

    private MvcTestResult post(String path, String body) {
        return mockMvc.post().uri("/api/auth/invitations" + path).contentType(MediaType.APPLICATION_JSON).content(body)
                .cookie(AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE)).exchange();
    }
}
