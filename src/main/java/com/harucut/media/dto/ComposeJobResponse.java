package com.harucut.media.dto;

import com.harucut.media.compose.ComposeFailureCode;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import io.swagger.v3.oas.annotations.media.Schema;

// 폴링 응답 — PENDING이면 mediaId·failureReason이 null이라 NON_NULL 직렬화로 빠진다
@Schema(description = "합성 작업 상태")
public record ComposeJobResponse(

        @Schema(description = "작업 ID. 이 값으로 폴링한다", example = "12")
        Long jobId,

        @Schema(description = """
                `PENDING` 진행 중 (1~2초 간격으로 다시 조회) ·
                `DONE` 완료 — `mediaId` 가 함께 온다 ·
                `FAILED` 실패 — `failureReason` 이 함께 온다

                진행률이나 `RUNNING` 은 없다. 셋 중 하나다.""",
                example = "PENDING")
        ComposeStatus status,

        @Schema(description = """
                완성된 사진의 미디어 ID. **`DONE` 일 때만 실린다** — 아니면 키 자체가 없다.
                이 값으로 보관함·다운로드 API 를 그대로 쓴다.""",
                example = "1")
        Long mediaId,

        @Schema(description = "실패 사유. **`FAILED` 일 때만 실린다.** 사용자에게 그대로 보여줄 문구는 아니다",
                example = "원본 이미지를 읽을 수 없습니다")
        String failureReason,

        @Schema(description = """
                실패 종류. **`FAILED` 일 때만 실린다** — 화면 문구는 이 값으로 고른다.
                `SOURCE_MISSING` 원본이 저장소에 없음(만료·삭제) · `SOURCE_UNREADABLE` 원본을 읽을 수 없음(손상·형식) ·
                `ASSET_MISSING` 프레임·배경 자산 없음 · `ASSET_UNREADABLE` 자산을 읽을 수 없음 · `TIMED_OUT` 시간 초과 ·
                `RENDER_FAILED` 그 밖의 렌더 실패 · `OUTPUT_CONFLICT` 저장된 결과·썸네일 쌍을 검증하지 못함 ·
                `DISPATCH_EXHAUSTED` 재접수 횟수·총 기한 초과(일시 장애가 풀리지 않음, 원본이 지워져 다시 촬영) · `UNKNOWN` 종류를 알리지 않는 실행기의 실패.
                이 값이 생기기 전에 실패한 작업은 키가 없다.""",
                example = "SOURCE_UNREADABLE")
        ComposeFailureCode failureCode,

        @Schema(description = "개인 합성이 DONE이고 결과 사진을 열 수 있을 때 발급하는 원본 표시용 임시 URL")
        String viewUrl,

        @Schema(description = "표시 URL과 함께 내려주는 보관함의 현재 파일명")
        String displayName
) {
    public static ComposeJobResponse from(ComposeJob job) {
        return from(job, null, null);
    }

    public static ComposeJobResponse from(ComposeJob job, String viewUrl, String displayName) {
        return new ComposeJobResponse(
                job.getId(), job.getStatus(), job.getMediaId(), job.getFailureReason(), job.getFailureCode(),
                viewUrl, displayName);
    }
}
