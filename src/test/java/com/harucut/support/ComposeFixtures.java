package com.harucut.support;

import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.enums.FrameType;
import com.harucut.media.compose.ComposeRequestedEvent;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.media.compose.ImageFormat;

import java.util.List;

// 합성 스펙 — CLASSIC 2000×6000, 단색 배경, 누끼·레이어 없음. 시험이 스펙의 내용을 보지 않을 때 쓴다
public final class ComposeFixtures {

    /** 원본 4장 — 소유 검사를 타지 않는 시험용(ComposeJob.create 는 개수만 본다) */
    public static final List<String> SOURCE_KEYS = List.of(
            "uploads/users/abc/fourcuts/sources/1.jpg",
            "uploads/users/abc/fourcuts/sources/2.jpg",
            "uploads/users/abc/fourcuts/sources/3.jpg",
            "uploads/users/abc/fourcuts/sources/4.jpg");

    private ComposeFixtures() {
    }

    /** 접수 이벤트 — 결과·썸네일 key 는 jobId 에서 정해진다. 출력 계약·시도 번호·입력 지문은 없다 */
    public static ComposeRequestedEvent requested(Long jobId) {
        return new ComposeRequestedEvent(jobId, spec(), SOURCE_KEYS,
                "uploads/users/abc/fourcuts/job-" + jobId + ".png",
                "uploads/users/abc/fourcuts/job-" + jobId + "-thumb.jpg",
                ImageFormat.PNG, null, null, null);
    }

    public static ComposeSpec spec() {
        return spec("#FFF");
    }

    public static ComposeSpec spec(String backgroundColor) {
        return spec(backgroundColor, List.of());
    }

    public static ComposeSpec spec(String backgroundColor, List<ComposeSpec.Layer> layers) {
        return new ComposeSpec(2000, 6000, new BackgroundAttributes.Color(backgroundColor),
                FrameType.CLASSIC.getLayout().slots(), List.of(false, false, false, false), layers, null);
    }

    /** 배치·자산 정보가 없는 이미지 배경 — 기본 배치(COVER·중앙·전체) */
    public static BackgroundAttributes.Image imageBackground(String key, double opacity) {
        return new BackgroundAttributes.Image(key, opacity, null, null, null, null, null, null);
    }
}
