package com.harucut.frame.controller;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(FrameVersionAdminController.class)
@DisplayName("FrameVersionAdminController")
class FrameVersionAdminControllerTest extends SecurityBeansMockSupport {

    private static final String ADMIN_PUBLIC_ID = "AdminUser01";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private FrameVersionService frameVersionService;

    @Test
    @DisplayName("시스템 프레임 발행은 201 이고 관리자·경로의 프레임으로 발행한다")
    void publish() {
        given(frameVersionService.publishSystem(ADMIN_PUBLIC_ID, 1L)).willReturn(version(1, null));

        assertThat(mockMvc.post().uri("/api/admin/frames/1/versions").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.frameVersionId", v -> assertThat(v).isEqualTo(41))
                .hasPathSatisfying("$.data.versionNo", v -> assertThat(v).isEqualTo(1));
    }

    @Test
    @DisplayName("시스템 프레임 발행본 목록은 회수된 것도 함께 data 배열로 준다")
    void list() {
        given(frameVersionService.listSystem(1L)).willReturn(List.of(version(2, "오탈자"), version(1, null)));

        assertThat(mockMvc.get().uri("/api/admin/frames/1/versions").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].versionNo", v -> assertThat(v).isEqualTo(2))
                .hasPathSatisfying("$.data[0].revokedReason", v -> assertThat(v).isEqualTo("오탈자"))
                .hasPathSatisfying("$.data[1].versionNo", v -> assertThat(v).isEqualTo(1));
    }

    @Test
    @DisplayName("회수는 발행본 id 와 사유를 넘긴다")
    void revoke() {
        given(frameVersionService.revokeByAdmin(ADMIN_PUBLIC_ID, 41L, "저작권 문의")).willReturn(version(1, "저작권 문의"));

        assertThat(mockMvc.post().uri("/api/admin/frame-versions/41/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"저작권 문의\"}").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.revokedReason", v -> assertThat(v).isEqualTo("저작권 문의"));
    }

    @Test
    @DisplayName("사유 없는 회수는 400 GEN-003 이고 서비스까지 가지 않는다")
    void revokeWithoutReason() {
        assertThat(mockMvc.post().uri("/api/admin/frame-versions/41/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{}").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(frameVersionService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("회수 해제는 발행본 id 를 넘긴다")
    void restore() {
        given(frameVersionService.restoreByAdmin(ADMIN_PUBLIC_ID, 41L)).willReturn(version(1, null));

        assertThat(mockMvc.post().uri("/api/admin/frame-versions/41/restore").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.frameVersionId", v -> assertThat(v).isEqualTo(41))
                .doesNotHavePath("$.data.revokedReason");
    }

    @Test
    @DisplayName("일반 사용자는 네 경로 모두 403 GEN-021 이고 서비스가 호출되지 않는다")
    void forbiddenForUser() {
        Cookie user = cookie(UserRole.ROLE_USER);

        assertThat(List.of(
                mockMvc.post().uri("/api/admin/frames/1/versions").cookie(user),
                mockMvc.get().uri("/api/admin/frames/1/versions").cookie(user),
                mockMvc.post().uri("/api/admin/frame-versions/41/revoke").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"x\"}").cookie(user),
                mockMvc.post().uri("/api/admin/frame-versions/41/restore").cookie(user)))
                .allSatisfy(request -> assertThat(request)
                        .hasStatus(HttpStatus.FORBIDDEN)
                        .bodyJson()
                        .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-021")));
        then(frameVersionService).shouldHaveNoInteractions();
    }

    private Cookie cookie(UserRole role) {
        return AccessCookies.of(jwtTokenService, ADMIN_PUBLIC_ID, role, UserStatus.ACTIVE);
    }

    private static FrameVersionResponse version(int versionNo, String revokedReason) {
        LocalDateTime at = LocalDateTime.of(2026, 10, 26, 10, 0);
        return new FrameVersionResponse(41L, 1L, versionNo, FrameType.CLASSIC, at, null,
                revokedReason == null ? null : at.plusHours(1), revokedReason);
    }
}
