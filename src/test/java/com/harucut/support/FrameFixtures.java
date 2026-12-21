package com.harucut.support;

import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.dto.FrameCreateRequest;
import com.harucut.frame.enums.FrameType;

import java.util.List;

// 프레임 저장 요청 — 흰 배경·컴포넌트 없는 CLASSIC. 시험이 프레임의 모양을 보지 않을 때 쓴다
public final class FrameFixtures {

    private FrameFixtures() {
    }

    /** 개인 프레임 */
    public static FrameCreateRequest classic(String title, String previewKey) {
        return classic(title, previewKey, null);
    }

    /** workspaceId 가 null 이 아니면 그 조직 공간의 프레임 */
    public static FrameCreateRequest classic(String title, String previewKey, String workspaceId) {
        return new FrameCreateRequest(title, null, previewKey, FrameType.CLASSIC, null, null,
                new BackgroundAttributes.Color("#FFFFFF"), null, List.of(), null, workspaceId);
    }
}
