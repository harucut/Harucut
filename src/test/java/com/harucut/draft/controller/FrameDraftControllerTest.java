package com.harucut.draft.controller;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.draft.dto.DraftCreateRequest;
import com.harucut.draft.dto.DraftResponse;
import com.harucut.draft.dto.DraftUpdateRequest;
import com.harucut.draft.service.FrameDraftService;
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
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(FrameDraftController.class)
@DisplayName("FrameDraftController")
class FrameDraftControllerTest extends SecurityBeansMockSupport {

    private static final String PUBLIC_ID = "DraftUser001";
    private static final String BASE_URI = "/api/auth/user/frame-drafts";
    private static final String DRAFT_ID = "Dr3nQ7wE1tYu";

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private FrameDraftService frameDraftService;

    @Test
    @DisplayName("만들기는 201 이고 본문의 프레임·공간·문서·자산 목록을 넘긴다")
    void create() {
        ArgumentCaptor<DraftCreateRequest> request = ArgumentCaptor.forClass(DraftCreateRequest.class);
        given(frameDraftService.create(eq(PUBLIC_ID), request.capture())).willReturn(draft(1, true));

        assertThat(mockMvc.post().uri(BASE_URI).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"frameId": 7, "workspaceId": "Ws1aB2cD3eF4", "document": {"layers": [1, 2]}, "assetIds": ["As8kLm2Pq9Xz"]}
                        """).cookie(cookie()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.draftId", v -> assertThat(v).isEqualTo(DRAFT_ID))
                .hasPathSatisfying("$.data.revision", v -> assertThat(v).isEqualTo(1))
                .hasPathSatisfying("$.data.document.layers", v -> assertThat(v).asList().containsExactly(1, 2));
        assertThat(request.getValue().frameId()).isEqualTo(7L);
        assertThat(request.getValue().workspaceId()).isEqualTo("Ws1aB2cD3eF4");
        assertThat(request.getValue().document().get("layers")).hasSize(2);
        assertThat(request.getValue().assetIds()).containsExactly("As8kLm2Pq9Xz");
    }

    @Test
    @DisplayName("문서 없는 만들기는 400 GEN-003 이고 서비스까지 가지 않는다")
    void createWithoutDocument() {
        assertThat(mockMvc.post().uri(BASE_URI).contentType(MediaType.APPLICATION_JSON).content("{\"frameId\": 7}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(frameDraftService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("목록은 쿼리의 frameId·workspaceId 를 글자 그대로 넘기고, 문서는 싣지 않는다")
    void list() {
        given(frameDraftService.list(PUBLIC_ID, "new", "Ws1aB2cD3eF4")).willReturn(List.of(draft(2, false)));

        assertThat(mockMvc.get().uri(BASE_URI + "?frameId=new&workspaceId=Ws1aB2cD3eF4").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].draftId", v -> assertThat(v).isEqualTo(DRAFT_ID))
                .doesNotHavePath("$.data[0].document");
    }

    @Test
    @DisplayName("쿼리를 생략하면 둘 다 null 로 넘긴다")
    void listWithoutFilters() {
        given(frameDraftService.list(PUBLIC_ID, null, null)).willReturn(List.of(draft(2, false)));

        assertThat(mockMvc.get().uri(BASE_URI).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].revision", v -> assertThat(v).isEqualTo(2));
    }

    @Test
    @DisplayName("단건은 문서를 싣는다")
    void get() {
        given(frameDraftService.get(PUBLIC_ID, DRAFT_ID)).willReturn(draft(4, true));

        assertThat(mockMvc.get().uri(BASE_URI + "/" + DRAFT_ID).cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.revision", v -> assertThat(v).isEqualTo(4))
                .hasPathSatisfying("$.data.frameId", v -> assertThat(v).isEqualTo(7))
                .hasPathSatisfying("$.data.document.layers", v -> assertThat(v).asList().containsExactly(1, 2));
    }

    @Test
    @DisplayName("저장은 경로의 초안과 본문의 revision·문서·자산 목록을 넘긴다")
    void update() {
        ArgumentCaptor<DraftUpdateRequest> request = ArgumentCaptor.forClass(DraftUpdateRequest.class);
        given(frameDraftService.update(eq(PUBLIC_ID), eq(DRAFT_ID), request.capture())).willReturn(draft(4, true));

        assertThat(mockMvc.put().uri(BASE_URI + "/" + DRAFT_ID).contentType(MediaType.APPLICATION_JSON)
                .content("{\"revision\": 3, \"document\": {\"layers\": []}, \"assetIds\": []}").cookie(cookie()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.revision", v -> assertThat(v).isEqualTo(4));
        assertThat(request.getValue().revision()).isEqualTo(3);
        assertThat(request.getValue().document().get("layers")).isEmpty();
        assertThat(request.getValue().assetIds()).isEmpty();
    }

    @Test
    @DisplayName("revision 없는 저장은 400 GEN-003 이고 서비스까지 가지 않는다")
    void updateWithoutRevision() {
        assertThat(mockMvc.put().uri(BASE_URI + "/" + DRAFT_ID).contentType(MediaType.APPLICATION_JSON)
                .content("{\"document\": {}}").cookie(cookie()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
        then(frameDraftService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("삭제는 200 이고 경로의 초안으로 서비스를 부른다")
    void delete() {
        assertThat(mockMvc.delete().uri(BASE_URI + "/" + DRAFT_ID).cookie(cookie())).hasStatusOk();
        then(frameDraftService).should().delete(PUBLIC_ID, DRAFT_ID);
    }

    @Test
    @DisplayName("비로그인은 401 AUTH-010 이고 서비스가 호출되지 않는다")
    void unauthenticated() {
        assertThat(mockMvc.get().uri(BASE_URI))
                .hasStatus(HttpStatus.UNAUTHORIZED)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("AUTH-010"));
        then(frameDraftService).shouldHaveNoInteractions();
    }

    private Cookie cookie() {
        return AccessCookies.of(jwtTokenService, PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE);
    }

    private DraftResponse draft(int revision, boolean withDocument) {
        JsonNode document = withDocument ? objectMapper.readTree("{\"layers\": [1, 2]}") : null;
        return new DraftResponse(DRAFT_ID, 7L, revision, LocalDateTime.of(2026, 10, 26, 10, 0), document);
    }
}
