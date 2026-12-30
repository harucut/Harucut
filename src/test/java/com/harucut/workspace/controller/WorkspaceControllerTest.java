package com.harucut.workspace.controller;

import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.workspace.dto.WorkspaceResponse;
import com.harucut.workspace.enums.WorkspaceKind;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.enums.WorkspaceType;
import com.harucut.workspace.service.WorkspaceService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(WorkspaceController.class)
@DisplayName("WorkspaceController")
class WorkspaceControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "WsUser000001";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private WorkspaceService workspaceService;

    @Test
    @DisplayName("내 공간 목록을 돌려준다")
    void listsMine() {
        given(workspaceService.listMine(PUBLIC_ID)).willReturn(List.of(
                new WorkspaceResponse("Ws1aB2cD3eF4", WorkspaceType.PERSONAL, "내 공간", WorkspaceRole.OWNER, WorkspaceKind.HOST)));

        assertThat(mockMvc.get().uri("/api/auth/workspaces").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].workspaceId", v -> assertThat(v).isEqualTo("Ws1aB2cD3eF4"))
                .hasPathSatisfying("$.data[0].type", v -> assertThat(v).isEqualTo("PERSONAL"))
                .hasPathSatisfying("$.data[0].role", v -> assertThat(v).isEqualTo("OWNER"))
                .hasPathSatisfying("$.data[0].kind", v -> assertThat(v).isEqualTo("HOST"));
    }

    @Test
    @DisplayName("조직 공간 만들기는 201 이고 이름을 넘긴다 — 만든 사람이 OWNER 인 조직 공간이 돌아온다")
    void createsOrganization() {
        given(workspaceService.createOrganization(PUBLIC_ID, "하루컷 웨딩팀")).willReturn(
                new WorkspaceResponse("Ws9zY8xW7vU6", WorkspaceType.ORGANIZATION, "하루컷 웨딩팀", WorkspaceRole.OWNER, WorkspaceKind.HOST));

        assertThat(mockMvc.post().uri("/api/auth/workspaces").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"하루컷 웨딩팀\"}").cookie(cookie()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.workspaceId", v -> assertThat(v).isEqualTo("Ws9zY8xW7vU6"))
                .hasPathSatisfying("$.data.type", v -> assertThat(v).isEqualTo("ORGANIZATION"))
                .hasPathSatisfying("$.data.name", v -> assertThat(v).isEqualTo("하루컷 웨딩팀"))
                .hasPathSatisfying("$.data.role", v -> assertThat(v).isEqualTo("OWNER"));
    }

    @Test
    @DisplayName("공간 이름이 비었거나 100자를 넘으면 400 GEN-003 — 100자까지는 받는다")
    void organizationNameValidation() {
        assertThat(mockMvc.post().uri("/api/auth/workspaces").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\" \"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("name"));
        assertThat(mockMvc.post().uri("/api/auth/workspaces").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + "가".repeat(101) + "\"}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST);
        then(workspaceService).shouldHaveNoInteractions();

        given(workspaceService.createOrganization(PUBLIC_ID, "가".repeat(100))).willReturn(
                new WorkspaceResponse("Ws9zY8xW7vU6", WorkspaceType.ORGANIZATION, "가".repeat(100), WorkspaceRole.OWNER, WorkspaceKind.HOST));
        assertThat(mockMvc.post().uri("/api/auth/workspaces").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"" + "가".repeat(100) + "\"}").cookie(cookie()))
                .hasStatus(HttpStatus.CREATED);
    }

    @Test
    @DisplayName("비로그인은 401 이다")
    void unauthenticated() {
        assertThat(mockMvc.get().uri("/api/auth/workspaces")).hasStatus(HttpStatus.UNAUTHORIZED);
    }

    private Cookie cookie() {
        return AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE);
    }
}
