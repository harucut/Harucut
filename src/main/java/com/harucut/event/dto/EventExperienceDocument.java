package com.harucut.event.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.harucut.event.entity.EventExperienceVersion;
import com.harucut.frame.enums.FrameType;

import java.util.List;
import java.util.Optional;
import tools.jackson.databind.ObjectMapper;

/**
 * 행사 설정 중 "참가 경험" 부분의 JSON 문서 — event.settings_draft(초안)와 event_experience_version.settings_json(발행본)이
 * 같은 모양을 쓴다. 발행본에는 editPolicy 가 채워진다 — 자유 문구가 켜졌으면 FREE_TEXT, 아니면 FIXED(R5 D06).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record EventExperienceDocument(
        List<FrameType> allowedLayouts,
        List<EventSettings.FrameRef> frames,
        List<EventSettings.ConsentItem> consentItems,
        PageTheme theme,
        String editPolicy,
        FreeTextPolicy freeText,
        String inputPolicy
) {
    /** 촬영 입력 정책 — 카메라 촬영만. 파일 반입 경로가 없다는 것을 발행본에 남긴다(R5 L545, F46) */
    public static final String CAMERA_ONLY = "CAMERA_ONLY";
    public static final String FIXED = "FIXED";
    public static final String FREE_TEXT = "FREE_TEXT";

    public EventExperienceDocument(List<FrameType> allowedLayouts, List<EventSettings.FrameRef> frames,
                                   List<EventSettings.ConsentItem> consentItems, PageTheme theme, String editPolicy,
                                   FreeTextPolicy freeText) {
        this(allowedLayouts, frames, consentItems, theme, editPolicy, freeText, null);
    }

    /** 게시된 경험 버전의 문서 */
    public static EventExperienceDocument of(EventExperienceVersion version, ObjectMapper objectMapper) {
        return objectMapper.readValue(version.getSettingsJson(), EventExperienceDocument.class);
    }

    // 발행본에는 켜진 정책만 남긴다 — 끈 정책({enabled:false})은 FIXED 와 같다
    public EventExperienceDocument published() {
        boolean free = freeText != null && freeText.on();
        return new EventExperienceDocument(allowedLayouts, frames, consentItems, theme, free ? FREE_TEXT : FIXED,
                free ? freeText : null, CAMERA_ONLY);
    }

    /** 참가자가 쓸 수 있는 자유 문구 정책 — 발행본이 FREE_TEXT 일 때만 */
    public Optional<FreeTextPolicy> offeredFreeText() {
        return FREE_TEXT.equals(editPolicy) && freeText != null && freeText.on()
                ? Optional.of(freeText) : Optional.empty();
    }
}
