package com.harucut.support;

import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.enums.FrameType;
import com.harucut.media.compose.ComposeSpec;

import java.util.List;

// 합성 스펙 — CLASSIC 2000×6000, 단색 배경, 누끼·레이어 없음. 시험이 스펙의 내용을 보지 않을 때 쓴다
public final class ComposeFixtures {

    private ComposeFixtures() {
    }

    public static ComposeSpec spec() {
        return spec("#FFF");
    }

    public static ComposeSpec spec(String backgroundColor) {
        return new ComposeSpec(2000, 6000, new BackgroundAttributes.Color(backgroundColor),
                FrameType.CLASSIC.getLayout().slots(), List.of(false, false, false, false), List.of());
    }
}
