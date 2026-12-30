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

@SecuredWebMvcTest(FrameVersionController.class)
@DisplayName("FrameVersionController")
class FrameVersionControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "FrameUser001";
    private static final String BASE_URI = "/api/auth/user/frame/7/versions";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private FrameVersionService frameVersionService;

    @Test
    @DisplayName("발행은 201 이고 로그인한 사용자·경로의 프레임으로 발행한 발행본이 실린다")
    void publish() {
        given(frameVersionService.publish(PUBLIC_ID, 7L)).willReturn(version(3, null));

        assertThat(mockMvc.post().uri(BASE_URI).cookie(cookie()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.frameVersionId", v -> assertThat(v).isEqualTo(41))
                .hasPathSatisfying("$.data.frameId", v -> assertThat(v).isEqualTo(7))
                .hasPathSatisfying("$.data.versionNo", v -> assertThat(v).isEqualTo(3))
                .hasPathSatisfying("$.data.frameType", v -> assertThat(v).isEqualTo("CLASSIC"))
                .doesNotHavePath("$.data.revokedAt");
    }

    @Test
    @DisplayName("목록은 서비스가 준 순서 그대로 data 배열이다")
    void list() {
        given(frameVersionService.list(PUBLIC_ID, 7L)).willReturn(List.of(version(2, null), version(1, "저작권 문의")));

        assertThat(mockMvc.get().uri(BASE_URI).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].versionNo", v -> assertThat(v).isEqualTo(2))
                .hasPathSatisfying("$.data[1].versionNo", v -> assertThat(v).isEqualTo(1))
                .hasPathSatisfying("$.data[1].revokedReason", v -> assertThat(v).isEqualTo("저작권 문의"));
    }

    @Test
    @DisplayName("회수는 경로의 프레임·발행 번호와 본문의 사유를 넘기고 회수된 발행본을 답한다")
    void revoke() {
        given(frameVersionService.revoke(PUBLIC_ID, 7L, 3, "저작권 문의")).willReturn(version(3, "저작권 문의"));

        assertThat(mockMvc.post().uri(BASE_URI + "/3/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"저작권 문의\"}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.revokedReason", v -> assertThat(v).isEqualTo("저작권 문의"))
                .hasPathSatisfying("$.data.revokedAt", v -> assertThat(v).isNotNull());
    }

    @Test
    @DisplayName("사유가 비면 400 GEN-003 이고 서비스까지 가지 않는다")
    void revokeWithoutReason() {
        assertThat(mockMvc.post().uri(BASE_URI + "/3/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \" \"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(frameVersionService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("사유가 500자를 넘으면 400 GEN-003 이다")
    void revokeWithTooLongReason() {
        assertThat(mockMvc.post().uri(BASE_URI + "/3/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"" + "가".repeat(501) + "\"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(frameVersionService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("회수 해제는 경로의 프레임·발행 번호를 넘긴다")
    void restore() {
        given(frameVersionService.restore(PUBLIC_ID, 7L, 3)).willReturn(version(3, null));

        assertThat(mockMvc.post().uri(BASE_URI + "/3/restore").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.versionNo", v -> assertThat(v).isEqualTo(3))
                .doesNotHavePath("$.data.revokedReason");
    }

    @Test
    @DisplayName("비로그인은 401 AUTH-010 이고 서비스가 호출되지 않는다")
    void unauthenticated() {
        assertThat(mockMvc.post().uri(BASE_URI))
                .hasStatus(HttpStatus.UNAUTHORIZED)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("AUTH-010"));
        then(frameVersionService).shouldHaveNoInteractions();
    }

    private Cookie cookie() {
        return AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE);
    }

    private static FrameVersionResponse version(int versionNo, String revokedReason) {
        LocalDateTime at = LocalDateTime.of(2026, 10, 26, 10, 0);
        return new FrameVersionResponse(41L, 7L, versionNo, FrameType.CLASSIC, at, null,
                revokedReason == null ? null : at.plusHours(1), revokedReason);
    }
}
