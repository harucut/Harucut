package com.harucut.admin.controller;

import com.harucut.admin.dto.AdminSearchDtos;
import com.harucut.admin.service.AdminSearchService;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.event.enums.EventStatus;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.workspace.enums.WorkspaceKind;
import com.harucut.workspace.enums.WorkspaceType;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(AdminSearchController.class)
@DisplayName("AdminSearchController")
class AdminSearchControllerTest extends SecurityBeansMockSupport {

    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-07-22T10:00:00+09:00");

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private AdminSearchService adminSearchService;

    @Test
    @DisplayName("공간 찾기는 query 를 그대로 넘기고 공간 id·이름·종류·OWNER 이메일을 싣는다")
    void workspaces() {
        given(adminSearchService.workspaces("웨딩")).willReturn(List.of(new AdminSearchDtos.WorkspaceItem(
                "Ws1aB2cD3eF4", "웨딩홀", WorkspaceType.ORGANIZATION, WorkspaceKind.ENTERPRISE, List.of("owner@harucut.com"), AT)));

        assertThat(mockMvc.get().uri("/api/admin/workspaces").param("query", "웨딩").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].workspaceId", v -> assertThat(v).isEqualTo("Ws1aB2cD3eF4"))
                .hasPathSatisfying("$.data[0].name", v -> assertThat(v).isEqualTo("웨딩홀"))
                .hasPathSatisfying("$.data[0].type", v -> assertThat(v).isEqualTo("ORGANIZATION"))
                .hasPathSatisfying("$.data[0].kind", v -> assertThat(v).isEqualTo("ENTERPRISE"))
                .hasPathSatisfying("$.data[0].ownerEmails", v -> assertThat(v).isEqualTo(List.of("owner@harucut.com")));
    }

    @Test
    @DisplayName("행사 찾기는 query 를 그대로 넘기고 행사 id·slug·상태·공간 id·이름을 싣는다")
    void events() {
        given(adminSearchService.events("spring")).willReturn(List.of(new AdminSearchDtos.EventItem(
                "Ev0000000001", "spring-fair", "봄 박람회", EventStatus.LIVE, "Ws1aB2cD3eF4", "웨딩홀", AT)));

        assertThat(mockMvc.get().uri("/api/admin/events").param("query", "spring").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].eventId", v -> assertThat(v).isEqualTo("Ev0000000001"))
                .hasPathSatisfying("$.data[0].slug", v -> assertThat(v).isEqualTo("spring-fair"))
                .hasPathSatisfying("$.data[0].name", v -> assertThat(v).isEqualTo("봄 박람회"))
                .hasPathSatisfying("$.data[0].status", v -> assertThat(v).isEqualTo("LIVE"))
                .hasPathSatisfying("$.data[0].workspaceId", v -> assertThat(v).isEqualTo("Ws1aB2cD3eF4"))
                .hasPathSatisfying("$.data[0].workspaceName", v -> assertThat(v).isEqualTo("웨딩홀"));
    }

    @Test
    @DisplayName("query 가 없으면 400 GEN-004, 서비스가 짧은 검색어를 거절하면 400 GEN-002")
    void badQuery() {
        assertThat(mockMvc.get().uri("/api/admin/workspaces").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-004"));

        given(adminSearchService.events("a")).willThrow(new BusinessException(GlobalErrorCode.INVALID_INPUT_VALUE));
        assertThat(mockMvc.get().uri("/api/admin/events").param("query", "a").cookie(cookie(UserRole.ROLE_ADMIN)))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-002"));
    }

    @Test
    @DisplayName("일반 사용자는 403 GEN-021, 비로그인은 401 — 서비스를 부르지 않는다")
    void adminOnly() {
        assertThat(mockMvc.get().uri("/api/admin/workspaces").param("query", "웨딩").cookie(cookie(UserRole.ROLE_USER)))
                .hasStatus(HttpStatus.FORBIDDEN)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-021"));
        assertThat(mockMvc.get().uri("/api/admin/events").param("query", "spring").cookie(cookie(UserRole.ROLE_USER)))
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mockMvc.get().uri("/api/admin/events").param("query", "spring")).hasStatus(HttpStatus.UNAUTHORIZED);

        then(adminSearchService).shouldHaveNoInteractions();
    }

    private Cookie cookie(UserRole role) {
        return AccessCookies.of(jwtTokenService, "AdminUser01", role, UserStatus.ACTIVE);
    }
}
