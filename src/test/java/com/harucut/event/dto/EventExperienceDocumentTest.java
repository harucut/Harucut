package com.harucut.event.dto;

import com.harucut.frame.enums.FrameType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("EventExperienceDocument — 발행본의 편집 정책")
class EventExperienceDocumentTest {

    private static final FreeTextPolicy ON = new FreeTextPolicy(true, new FreeTextPolicy.Box(0.1, 0.8, 0.8, 0.1),
            List.of("pretendard-bold-dark"), null, null);
    private static final FreeTextPolicy OFF = new FreeTextPolicy(false, null, null, null, null);

    @Test
    @DisplayName("published: 켠 정책이면 FREE_TEXT 와 그 정책, 끈 정책·정책 없음이면 FIXED 이고 정책을 남기지 않는다. 입력 정책은 늘 CAMERA_ONLY")
    void published() {
        assertThat(draft(ON).published()).satisfies(doc -> {
            assertThat(doc.editPolicy()).isEqualTo("FREE_TEXT");
            assertThat(doc.freeText()).isEqualTo(ON);
            assertThat(doc.inputPolicy()).isEqualTo("CAMERA_ONLY");
            assertThat(doc.allowedLayouts()).containsExactly(FrameType.CLASSIC);
        });
        for (FreeTextPolicy policy : new FreeTextPolicy[]{OFF, null}) {
            assertThat(draft(policy).published()).satisfies(doc -> {
                assertThat(doc.editPolicy()).isEqualTo("FIXED");
                assertThat(doc.freeText()).isNull();
                assertThat(doc.inputPolicy()).isEqualTo("CAMERA_ONLY");
            });
        }
    }

    @Test
    @DisplayName("offeredFreeText: editPolicy 가 FREE_TEXT 이고 켠 정책이 있을 때만 — 초안(editPolicy 없음)·FIXED·정책 없음·끈 정책은 비어 있다")
    void offeredFreeText() {
        assertThat(draft(ON).published().offeredFreeText()).contains(ON);
        assertThat(draft(ON).offeredFreeText()).isEmpty();                                   // 초안 — editPolicy 가 아직 없다
        assertThat(document("FIXED", ON).offeredFreeText()).isEmpty();
        assertThat(document("FREE_TEXT", null).offeredFreeText()).isEmpty();
        assertThat(document("FREE_TEXT", OFF).offeredFreeText()).isEmpty();
    }

    private static EventExperienceDocument draft(FreeTextPolicy freeText) {
        return document(null, freeText);
    }

    private static EventExperienceDocument document(String editPolicy, FreeTextPolicy freeText) {
        return new EventExperienceDocument(List.of(FrameType.CLASSIC), List.of(), List.of(), null, editPolicy, freeText);
    }
}
