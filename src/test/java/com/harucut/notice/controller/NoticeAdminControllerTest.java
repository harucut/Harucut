package com.harucut.notice.controller;

import static org.mockito.BDDMockito.given;
import java.util.List;
import java.time.LocalDateTime;
import com.harucut.notice.dto.UpdateNoticeRequest;
import com.harucut.notice.dto.NoticeAdminResponse;
import com.harucut.common.response.PageResponse;
import com.harucut.auth.security.AccountStateGuard;
import com.harucut.terms.service.TermsConsentGuard;
import com.harucut.notice.service.NoticeAdminService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.then;

@WebMvcTest(NoticeAdminController.class)
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class NoticeAdminControllerTest {

    // WebMvcConfig 의 약관 동의 인터셉터가 요구한다 — 기본값 false 라 동의 강제는 걸리지 않는다
    @MockitoBean
    private TermsConsentGuard termsConsentGuard;

    @MockitoBean
    private AccountStateGuard accountStateGuard;

    @Autowired
    private MockMvcTester mockMvc;

    @MockitoBean
    private NoticeAdminService noticeAdminService;

    @Test
    @DisplayName("title이 없으면 GEN-003과 함께 어느 필드가 문제인지 알려준다")
    void missingTitle() {
        assertThat(post("""
                {"content":"본문","pinned":false}
                """))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", f -> assertThat(f).isEqualTo("title"))
                .hasPathSatisfying("$.data[0].message", m -> assertThat(m).isEqualTo("제목은 필수입니다."));

        then(noticeAdminService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("title이 201자면 GEN-003을 반환한다")
    void titleTooLong() {
        assertThat(post(bodyWithTitle("a".repeat(201))))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].message", m -> assertThat(m).isEqualTo("제목은 200자 이하여야 합니다."));

        then(noticeAdminService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("title이 정확히 200자면 통과한다")
    void titleAtLimit() {
        assertThat(post(bodyWithTitle("a".repeat(200)))).hasStatusOk();

        then(noticeAdminService).should().createNotice(any());
    }

    private MvcTestResult post(String body) {
        return mockMvc.post().uri("/api/admin/notices")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .exchange();
    }

    private String bodyWithTitle(String title) {
        return """
                {"title":"%s","content":"본문","pinned":false}
                """.formatted(title);
    }

    @Test
    @DisplayName("게시·게시 취소·삭제는 경로의 noticeId 로 서비스를 부르고 200 이다")
    void publishUnpublishDelete() {
        assertThat(mockMvc.patch().uri("/api/admin/notices/7/publish")).hasStatusOk();
        then(noticeAdminService).should().publishNotice(7L);

        assertThat(mockMvc.patch().uri("/api/admin/notices/8/unpublish")).hasStatusOk();
        then(noticeAdminService).should().unPublishNotice(8L);

        assertThat(mockMvc.delete().uri("/api/admin/notices/9")).hasStatusOk();
        then(noticeAdminService).should().deleteNotice(9L);
    }

    @Test
    @DisplayName("수정은 경로의 noticeId 와 본문 세 필드를 그대로 넘긴다")
    void update() {
        assertThat(mockMvc.patch().uri("/api/admin/notices/7").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"새 제목\",\"content\":\"새 본문\",\"pinned\":true}"))
                .hasStatusOk();

        then(noticeAdminService).should().updateNotice(7L, new UpdateNoticeRequest("새 제목", "새 본문", true));
    }

    // 문서(UpdateNoticeRequest·CreateNoticeRequest 의 pinned 설명)는 「생략하면 false」라고 적지만 실제로는 본문 해석 단계에서 거절된다 —
    // Jackson 3 은 원시 타입 생성자 인자가 빠지면 실패한다. 지금 동작을 고정한다(공지는 정리 제외 영역이라 운영 코드는 그대로)
    @Test
    @DisplayName("수정·생성 요청에서 pinned 를 빼면 false 로 덮이지 않고 400 GEN-006 로 거절된다 — 서비스를 부르지 않는다")
    void pinnedOmitted() {
        assertThat(mockMvc.patch().uri("/api/admin/notices/7").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"새 제목\",\"content\":\"새 본문\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-006"));
        assertThat(post("{\"title\":\"제목\",\"content\":\"본문\"}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-006"));

        then(noticeAdminService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("수정 요청에 본문이 없으면 GEN-003 이고 서비스를 부르지 않는다")
    void updateValidation() {
        assertThat(mockMvc.patch().uri("/api/admin/notices/7").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"새 제목\",\"pinned\":true}"))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", c -> assertThat(c).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", f -> assertThat(f).isEqualTo("content"));

        then(noticeAdminService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("관리자 목록은 page/size 기본값 0·10 으로 부르고, 초안도 noticeId·published 와 함께 PageResponse 로 나온다")
    void list() {
        given(noticeAdminService.listAllNotice(0, 10)).willReturn(new PageResponse<>(
                List.of(new NoticeAdminResponse(3L, "aB3dE7fG9h", "초안", "본문", true, false, null),
                        new NoticeAdminResponse(2L, "zZ3dE7fG9h", "게시됨", "본문", false, true, LocalDateTime.of(2026, 7, 22, 10, 0))),
                2L, 1, 0, 10));

        assertThat(mockMvc.get().uri("/api/admin/notices"))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.totalElements", v -> assertThat(v).isEqualTo(2))
                .hasPathSatisfying("$.data.content[0].noticeId", v -> assertThat(v).isEqualTo(3))
                .hasPathSatisfying("$.data.content[0].publicId", v -> assertThat(v).isEqualTo("aB3dE7fG9h"))
                .hasPathSatisfying("$.data.content[0].pinned", v -> assertThat(v).isEqualTo(true))
                .hasPathSatisfying("$.data.content[0].published", v -> assertThat(v).isEqualTo(false))
                .hasPathSatisfying("$.data.content[1].published", v -> assertThat(v).isEqualTo(true))
                .hasPathSatisfying("$.data.content[1].publishedAt", v -> assertThat(v).isEqualTo("2026-07-22T10:00:00"));

        given(noticeAdminService.listAllNotice(2, 5)).willReturn(new PageResponse<>(List.of(), 2L, 1, 2, 5));
        assertThat(mockMvc.get().uri("/api/admin/notices?page=2&size=5"))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.number", v -> assertThat(v).isEqualTo(2))
                .hasPathSatisfying("$.data.size", v -> assertThat(v).isEqualTo(5));
    }
}
