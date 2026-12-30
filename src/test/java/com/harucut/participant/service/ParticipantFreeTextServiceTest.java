package com.harucut.participant.service;

import com.harucut.asset.entity.Asset;
import com.harucut.participant.dto.ParticipantDtos;
import com.harucut.text.FreeTextException;
import com.harucut.text.FreeTextRejection;
import com.harucut.text.TextRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;

@DisplayName("ParticipantFreeTextService.matches — 같은 멱등키 재요청의 문구 대조")
class ParticipantFreeTextServiceTest {

    private static final String STYLE = "pretendard-bold-dark";

    private final TextRenderer textRenderer = mock(TextRenderer.class);
    private final ParticipantFreeTextService service = new ParticipantFreeTextService(null, null, textRenderer, null);

    @Test
    @DisplayName("문구 없이 접수한 작업에는 문구 없는 재요청만 같다 — 한쪽에만 문구가 있으면 다른 요청이다")
    void presenceMustMatch() {
        assertThat(service.matches(Optional.empty(), null)).isTrue();
        assertThat(service.matches(Optional.empty(), new ParticipantDtos.FreeText("안녕", STYLE))).isFalse();
        assertThat(service.matches(Optional.of(snapshot("안녕", STYLE)), null)).isFalse();
        then(textRenderer).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("스타일이 다르면 문구를 보지 않고 다른 요청이다")
    void styleMustMatch() {
        assertThat(service.matches(Optional.of(snapshot("안녕", STYLE)), new ParticipantDtos.FreeText("안녕", "pretendard-bold-light"))).isFalse();
        then(textRenderer).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("문구는 렌더와 같은 정규화를 거친 뒤 저장된 스냅샷과 견준다 — 정책 한도는 보지 않는다(이미 접수된 문구다)")
    void comparesNormalizedText() {
        given(textRenderer.normalize(eq(" 안녕 \r\n"), any(), eq(Integer.MAX_VALUE), eq(Integer.MAX_VALUE)))
                .willReturn(new TextRenderer.Normalized("안녕", List.of("안녕")));
        given(textRenderer.normalize(eq("잘 가"), any(), anyInt(), anyInt())).willReturn(new TextRenderer.Normalized("잘 가", List.of("잘 가")));

        assertThat(service.matches(Optional.of(snapshot("안녕", STYLE)), new ParticipantDtos.FreeText(" 안녕 \r\n", STYLE))).isTrue();
        assertThat(service.matches(Optional.of(snapshot("안녕", STYLE)), new ParticipantDtos.FreeText("잘 가", STYLE))).isFalse();
    }

    @Test
    @DisplayName("정규화할 수 없는 문구(빈 문구 등)나 지금은 없는 스타일의 재요청은 오류가 아니라 '다른 요청'이다")
    void unusableRequestIsDifferent() {
        given(textRenderer.normalize(any(), any(), anyInt(), anyInt())).willThrow(new FreeTextException(FreeTextRejection.EMPTY));
        assertThat(service.matches(Optional.of(snapshot("안녕", STYLE)), new ParticipantDtos.FreeText("  ", STYLE))).isFalse();

        // 저장된 스냅샷의 스타일이 목록에서 빠진 뒤의 재요청
        assertThat(service.matches(Optional.of(snapshot("안녕", "retired-style")), new ParticipantDtos.FreeText("안녕", "retired-style"))).isFalse();
    }

    private static Asset snapshot(String text, String styleId) {
        return Asset.serverTextRender(Asset.newPublicId(), 1L, 2L, 3L, "uploads/events/e/text.png", 10, 100, 20, text, styleId,
                LocalDateTime.of(2026, 12, 25, 12, 0));
    }
}
