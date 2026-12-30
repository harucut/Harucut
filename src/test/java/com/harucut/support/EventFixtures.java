package com.harucut.support;

import com.harucut.event.dto.EventSettings;

import java.util.List;
import java.util.Map;

// 행사 설정 — 이름과 주소만 정하고 나머지는 기본값(null)으로 둔다
public final class EventFixtures {

    private EventFixtures() {
    }

    public static EventSettings settings(String name, String slug) {
        return settings(name, slug, null);
    }

    /** 프로젝트에 속한 행사 */
    public static EventSettings settings(String name, String slug, String projectId) {
        return new EventSettings(name, slug, null, null, null, null, null, null, null, null, null, null, projectId, null, null);
    }

    /** 게시에 필요한 최소 설정 PATCH — CLASSIC 한 가지, 그 발행본 하나(기본), 필수 동의 항목 하나("c") */
    public static Map<String, Object> publishable(Object frameVersionId) {
        return publishable(frameVersionId, "c", "t", "b");
    }

    /** 동의 항목의 코드·제목·본문을 정하는 판(버전 1, 필수) */
    public static Map<String, Object> publishable(Object frameVersionId, String consentCode, String consentTitle, String consentBody) {
        return Map.of(
                "allowedLayouts", List.of("CLASSIC"),
                "frames", List.of(Map.of("frameVersionId", frameVersionId, "layoutType", "CLASSIC", "isDefault", true)),
                "consentItems", List.of(Map.of("code", consentCode, "version", 1, "title", consentTitle, "required", true, "body", consentBody)));
    }
}
