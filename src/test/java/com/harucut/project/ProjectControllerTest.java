package com.harucut.project;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.event.dto.InheritableSettings;
import com.harucut.event.enums.OperationPermission;
import com.harucut.event.enums.PhotoPermission;
import com.harucut.project.controller.ProjectController;
import com.harucut.project.dto.ProjectDtos;
import com.harucut.project.service.ProjectService;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(ProjectController.class)
@DisplayName("ProjectController")
class ProjectControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "ProjOwner001";
    private static final String WORKSPACE = "Ws1aB2cD3eF4";
    private static final String PROJECT = "Pj3kL9mN2qRs";
    private static final String MEMBER = "OperatorUser1";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private ProjectService projectService;

    @Test
    @DisplayName("만들기는 201 이고 본문의 이름·기본값을 경로의 공간으로 넘긴다")
    void create() {
        ArgumentCaptor<ProjectDtos.CreateRequest> request = ArgumentCaptor.forClass(ProjectDtos.CreateRequest.class);
        given(projectService.create(eq(PUBLIC_ID), eq(WORKSPACE), request.capture())).willReturn(project(false));

        assertThat(mockMvc.post().uri("/api/auth/workspaces/{id}/projects", WORKSPACE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\": \"봄 시즌\", \"brandDefaults\": {\"resultRetentionDays\": 60}}").cookie(cookie()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.projectId", v -> assertThat(v).isEqualTo(PROJECT))
                .hasPathSatisfying("$.data.workspaceId", v -> assertThat(v).isEqualTo(WORKSPACE))
                .hasPathSatisfying("$.data.archived", v -> assertThat(v).isEqualTo(false));
        assertThat(request.getValue().name()).isEqualTo("봄 시즌");
        assertThat(request.getValue().brandDefaults().resultRetentionDays()).isEqualTo(60);
    }

    @Test
    @DisplayName("이름이 비거나 100자를 넘으면 400 GEN-003 이고 서비스까지 가지 않는다")
    void createWithInvalidName() {
        assertThat(List.of("{\"name\": \" \"}", "{\"name\": \"" + "가".repeat(101) + "\"}"))
                .allSatisfy(body -> assertThat(mockMvc.post().uri("/api/auth/workspaces/{id}/projects", WORKSPACE)
                        .contentType(MediaType.APPLICATION_JSON).content(body).cookie(cookie()))
                        .hasStatus(HttpStatus.BAD_REQUEST)
                        .bodyJson()
                        .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003")));
        then(projectService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("목록은 서비스가 준 순서 그대로 data 배열이다")
    void list() {
        given(projectService.list(PUBLIC_ID, WORKSPACE)).willReturn(List.of(project(true), project(false)));

        assertThat(mockMvc.get().uri("/api/auth/workspaces/{id}/projects", WORKSPACE).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].archived", v -> assertThat(v).isEqualTo(true))
                .hasPathSatisfying("$.data[1].archived", v -> assertThat(v).isEqualTo(false));
    }

    @Test
    @DisplayName("수정은 본문을 해석하지 않고 그대로 넘긴다 — 키의 null 이 남는다")
    void patch() {
        ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
        given(projectService.patch(eq(PUBLIC_ID), eq(PROJECT), body.capture())).willReturn(project(true));

        assertThat(mockMvc.patch().uri("/api/auth/projects/{id}", PROJECT).contentType(MediaType.APPLICATION_JSON)
                .content("{\"brandDefaults\": {\"resultRetentionDays\": null}, \"archived\": true}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.archived", v -> assertThat(v).isEqualTo(true));
        assertThat(body.getValue().get("brandDefaults").has("resultRetentionDays")).isTrue();
        assertThat(body.getValue().get("brandDefaults").get("resultRetentionDays").isNull()).isTrue();
        assertThat(body.getValue().get("archived").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("멤버 목록은 운영 권한과 사진 권한을 따로 싣는다")
    void members() {
        given(projectService.members(PUBLIC_ID, PROJECT)).willReturn(List.of(member()));

        assertThat(mockMvc.get().uri("/api/auth/projects/{id}/members", PROJECT).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].userId", v -> assertThat(v).isEqualTo(MEMBER))
                .hasPathSatisfying("$.data[0].operations", v -> assertThat(v).asList().containsExactly("MANAGE_EVENT"))
                .hasPathSatisfying("$.data[0].permissions", v -> assertThat(v).asList().containsExactly("VIEW_PHOTOS"));
    }

    @Test
    @DisplayName("멤버 권한 정하기는 경로의 프로젝트·사용자와 본문의 두 권한 집합을 넘긴다")
    void putMember() {
        given(projectService.putMember(PUBLIC_ID, PROJECT, MEMBER, new ProjectDtos.MemberRequest(
                Set.of(OperationPermission.MANAGE_EVENT), Set.of(PhotoPermission.VIEW_PHOTOS)))).willReturn(member());

        assertThat(mockMvc.put().uri("/api/auth/projects/{id}/members/{userId}", PROJECT, MEMBER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"operations\": [\"MANAGE_EVENT\"], \"permissions\": [\"VIEW_PHOTOS\"]}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.userId", v -> assertThat(v).isEqualTo(MEMBER))
                .hasPathSatisfying("$.data.name", v -> assertThat(v).isEqualTo("운영자"));
    }

    @Test
    @DisplayName("권한 집합 하나가 빠지면 400 GEN-003 이고 서비스까지 가지 않는다")
    void putMemberWithoutPermissions() {
        assertThat(mockMvc.put().uri("/api/auth/projects/{id}/members/{userId}", PROJECT, MEMBER)
                .contentType(MediaType.APPLICATION_JSON).content("{\"operations\": [\"MANAGE_EVENT\"]}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(projectService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("멤버 빼기는 200 이고 경로의 프로젝트·사용자로 서비스를 부른다")
    void deleteMember() {
        assertThat(mockMvc.delete().uri("/api/auth/projects/{id}/members/{userId}", PROJECT, MEMBER).cookie(cookie()))
                .hasStatusOk();
        then(projectService).should().deleteMember(PUBLIC_ID, PROJECT, MEMBER);
    }

    @Test
    @DisplayName("공간 기본값 조회는 정한 필드만 싣는다")
    void workspaceDefaults() {
        given(projectService.workspaceDefaults(PUBLIC_ID, WORKSPACE)).willReturn(defaults());

        assertThat(mockMvc.get().uri("/api/auth/workspaces/{id}/brand-defaults", WORKSPACE).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.workspaceId", v -> assertThat(v).isEqualTo(WORKSPACE))
                .hasPathSatisfying("$.data.brandDefaults.resultRetentionDays", v -> assertThat(v).isEqualTo(60));
    }

    @Test
    @DisplayName("공간 기본값 수정은 본문을 그대로 머지 패치로 넘긴다")
    void patchWorkspaceDefaults() {
        ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
        given(projectService.patchWorkspaceDefaults(eq(PUBLIC_ID), eq(WORKSPACE), body.capture())).willReturn(defaults());

        assertThat(mockMvc.patch().uri("/api/auth/workspaces/{id}/brand-defaults", WORKSPACE)
                .contentType(MediaType.APPLICATION_JSON).content("{\"timezone\": null, \"resultRetentionDays\": 60}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.brandDefaults.resultRetentionDays", v -> assertThat(v).isEqualTo(60));
        assertThat(body.getValue().get("timezone").isNull()).isTrue();
        assertThat(body.getValue().get("resultRetentionDays").asInt()).isEqualTo(60);
    }

    @Test
    @DisplayName("비로그인은 401 AUTH-010 이고 서비스가 호출되지 않는다")
    void unauthenticated() {
        assertThat(mockMvc.get().uri("/api/auth/workspaces/{id}/projects", WORKSPACE))
                .hasStatus(HttpStatus.UNAUTHORIZED)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("AUTH-010"));
        then(projectService).shouldHaveNoInteractions();
    }

    private Cookie cookie() {
        return AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE);
    }

    private static ProjectDtos.Project project(boolean archived) {
        return new ProjectDtos.Project(PROJECT, WORKSPACE, "봄 시즌", InheritableSettings.empty(), archived,
                OffsetDateTime.parse("2026-10-26T10:00:00+09:00"));
    }

    private static ProjectDtos.Member member() {
        return new ProjectDtos.Member(MEMBER, "운영자", Set.of(OperationPermission.MANAGE_EVENT),
                Set.of(PhotoPermission.VIEW_PHOTOS), OffsetDateTime.parse("2026-10-26T10:00:00+09:00"));
    }

    private static ProjectDtos.WorkspaceDefaults defaults() {
        return new ProjectDtos.WorkspaceDefaults(WORKSPACE,
                new InheritableSettings(null, null, null, 60, null, null, null, null, null));
    }
}
