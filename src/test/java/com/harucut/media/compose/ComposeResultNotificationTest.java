package com.harucut.media.compose;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.json.JsonTest;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import static com.harucut.media.compose.ComposeNotifications.JOB_ID;
import static com.harucut.media.compose.ComposeNotifications.RESULT_KEY;
import static com.harucut.media.compose.ComposeNotifications.THUMB_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

// wire 검증이다. JSON(ComposeNotifications)은 실제 Destination 통지에서 그대로 가져온 모양이고,
// 우리가 안 쓰는 필드(version·timestamp·functionArn·responseContext·stackTrace)를
// 일부러 전부 남겨뒀다 — 그것들이 있어도 파싱이 되어야 이 설계가 성립한다.
//
// @JsonTest 로 스프링이 만든 ObjectMapper 를 그대로 쓴다. 소비자가 주입받는 것과 같은 매퍼여야
// 의미가 있다 — JsonMapper.builder().build() 로 직접 만들면 모르는 필드 관용이 보장되지 않는다
@JsonTest
@ActiveProfiles("test")
@DisplayName("ComposeResultNotification")
class ComposeResultNotificationTest {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("성공 통지에서 jobId와 결과 key를 꺼낸다 — responsePayload가 {\"ok\":true}여도 깨지지 않는다")
    void parsesSuccessNotification() {
        ComposeResultNotification notification = objectMapper.readValue(
                ComposeNotifications.json("Success", 1, """
                        "responseContext": { "statusCode": 200, "executedVersion": "$LATEST" },
                        "responsePayload": { "ok": true }"""),
                ComposeResultNotification.class);

        assertThat(notification.condition()).isEqualTo("Success");
        assertThat(notification.requestContext().requestId()).isEqualTo("b57694bf-8ef0-42e4-aac7-c6997d00c6c2");
        assertThat(notification.jobId()).isEqualTo(JOB_ID);
        assertThat(notification.requestPayload().resultKey()).isEqualTo(RESULT_KEY);
        assertThat(notification.requestPayload().thumbnailKey()).isEqualTo(THUMB_KEY);
        // 스펙도 통째로 돌아온다 — 다형성 배경(@JsonTypeInfo)이 통지를 왕복해도 살아남는지가 핵심
        assertThat(notification.requestPayload().spec().canvasHeight()).isEqualTo(1200);
    }

    @Test
    @DisplayName("영구 실패 통지에서 사유를 조립한다 — stackTrace는 버린다")
    void parsesRetriesExhaustedNotification() {
        ComposeResultNotification notification = objectMapper.readValue(
                ComposeNotifications.json("RetriesExhausted", 3, """
                        "responseContext": { "statusCode": 200, "executedVersion": "$LATEST",
                                             "functionError": "Unhandled" },
                        "responsePayload": {
                          "errorMessage": "The specified key does not exist. (Service: S3, Status Code: 404)",
                          "errorType": "software.amazon.awssdk.services.s3.model.NoSuchKeyException",
                          "stackTrace": [
                            "software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handleErrorResponse(CombinedResponseHandler.java:125)",
                            "software.amazon.awssdk.core.internal.http.CombinedResponseHandler.handleResponse(CombinedResponseHandler.java:82)"
                          ]
                        }"""),
                ComposeResultNotification.class);

        assertThat(notification.condition()).isEqualTo("RetriesExhausted");
        assertThat(notification.jobId()).isEqualTo(JOB_ID);
        assertThat(notification.failureReason())
                .startsWith("software.amazon.awssdk.services.s3.model.NoSuchKeyException: ")
                .contains("The specified key does not exist.")
                // failure_reason 은 255자에서 잘린다(ComposeJob.truncateFailureReason) — 스택이 섞이면 원인이 잘려 나간다
                .doesNotContain("CombinedResponseHandler");
    }

    @Test
    @DisplayName("responsePayload 없는 통지도 읽는다 — EventAgeExceeded는 함수가 돌지도 않았다")
    void parsesNotificationWithoutResponsePayload() {
        ComposeResultNotification notification = objectMapper.readValue(
                ComposeNotifications.json("EventAgeExceeded", 3, """
                        "responseContext": null"""),
                ComposeResultNotification.class);

        assertThat(notification.condition()).isEqualTo("EventAgeExceeded");
        assertThat(notification.jobId()).isEqualTo(JOB_ID);
        // 소비자가 이 값을 부르지는 않지만(PENDING 유지 분기), NPE로 죽으면 메시지가 DLQ로 샌다
        assertThatCode(notification::failureReason).doesNotThrowAnyException();
        assertThat(notification.failureReason()).isEqualTo("EventAgeExceeded");
        // 응답이 없으면 실패 종류도 꾸미지 않는다
        assertThat(notification.failureCode()).isEqualTo(ComposeFailureCode.UNKNOWN);
        assertThat(notification.result()).isNull();
    }

    @Test
    @DisplayName("계약 2 성공 통지에서 체크섬 쌍·시도 번호·입력 지문을 읽고, 계약은 우리가 보낸 payload 의 값을 쓴다(응답의 contract 는 읽지 않는다)")
    void parsesVerifiedPairResult() {
        ComposeResultNotification notification = objectMapper.readValue(
                ComposeNotifications.json("Success", 1, """
                        "responsePayload": { "ok": true, "resultSha256": "UkVT", "thumbnailSha256": "VEhVTUI=",
                                             "attemptNo": 2, "contract": 9, "inputFingerprint": "fp" }""")
                        .replace("\"thumbnailKey\": \"" + THUMB_KEY + "\"",
                                "\"thumbnailKey\": \"" + THUMB_KEY + "\", \"attemptNo\": 2, \"contract\": 2"),
                ComposeResultNotification.class);

        assertThat(notification.result())
                .isEqualTo(new ComposeLambdaResult(true, "UkVT", "VEhVTUI=", 2, 2, "fp"));
        assertThat(notification.requestPayload().verifiedPair()).isTrue();
    }

    @Test
    @DisplayName("예전 계약 성공 통지({\"ok\":true})의 결과는 체크섬·계약이 전부 null 이다")
    void legacySuccessResultHasNoChecksums() {
        ComposeResultNotification notification = objectMapper.readValue(
                ComposeNotifications.json("Success", 1, """
                        "responsePayload": { "ok": true }"""),
                ComposeResultNotification.class);

        assertThat(notification.result()).isEqualTo(new ComposeLambdaResult(true, null, null, null, null, null));
        assertThat(notification.requestPayload().verifiedPair()).isFalse();
    }

    @Test
    @DisplayName("실패 종류: 머리말 코드 → 그 코드, 시간 초과 문구 → TIMED_OUT, 문구가 없으면 UNKNOWN 이고 사유는 condition 으로 떨어진다")
    void failureCodeAndReason() {
        var timedOut = new ComposeResultNotification(new ComposeResultNotification.RequestContext("RetriesExhausted", "r-1"), null,
                new ComposeResultNotification.ResponsePayload("Sandbox.Timedout", "RequestId: x Error: Task timed out after 90.00 seconds",
                        null, null, null, null));
        assertThat(timedOut.failureCode()).isEqualTo(ComposeFailureCode.TIMED_OUT);
        assertThat(timedOut.failureReason()).isEqualTo("Sandbox.Timedout: RequestId: x Error: Task timed out after 90.00 seconds");

        var noMessage = new ComposeResultNotification(new ComposeResultNotification.RequestContext("RetriesExhausted", "r-1"), null,
                new ComposeResultNotification.ResponsePayload("Runtime.ExitError", null, null, null, null, null));
        assertThat(noMessage.failureCode()).isEqualTo(ComposeFailureCode.UNKNOWN);
        assertThat(noMessage.failureReason()).isEqualTo("RetriesExhausted");
    }

    @Test
    @DisplayName("requestContext·requestPayload 가 없는 통지는 예외 없이 null 로 읽힌다 — 소비자가 「jobId 없는 통지」로 건너뛴다")
    void emptyNotificationReadsAsNulls() {
        ComposeResultNotification empty = objectMapper.readValue("{}", ComposeResultNotification.class);

        assertThat(empty.condition()).isNull();
        assertThat(empty.jobId()).isNull();
        assertThat(empty.result()).isNull();
        assertThat(empty.failureReason()).isNull();
        assertThat(empty.failureCode()).isEqualTo(ComposeFailureCode.UNKNOWN);

        // 응답만 있고 요청 payload 가 없는 경우 — 계약을 알 수 없어 null
        var responseOnly = new ComposeResultNotification(null, null,
                new ComposeResultNotification.ResponsePayload(null, null, "UkVT", "VEhVTUI=", 1, "fp"));
        assertThat(responseOnly.result()).isEqualTo(new ComposeLambdaResult(true, "UkVT", "VEhVTUI=", 1, null, "fp"));
    }
}
