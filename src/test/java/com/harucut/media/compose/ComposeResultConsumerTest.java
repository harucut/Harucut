package com.harucut.media.compose;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.harucut.media.service.ComposeService;
import com.harucut.storage.config.AwsProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.json.JsonTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageSystemAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.harucut.media.compose.ComposeNotifications.JOB_ID;
import static com.harucut.media.compose.ComposeNotifications.RESULT_KEY;
import static com.harucut.media.compose.ComposeNotifications.THUMB_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;

// 이 소비자가 PENDING -> DONE/FAILED 를 쓰는 유일한 코드인데 테스트가 하나도 없었다.
// 실제 수명주기(start/stop)와 실제 롱폴링 루프를 태운다 — SqsClient 만 목이다.
//
// 스프링이 만든 ObjectMapper 를 쓰는 것이 중요하다. 이 매퍼가 "모르는 필드를 무시"하기
// 때문에 통지의 version·timestamp·responseContext 를 record 에 안 적어도 파싱된다.
// 직접 만든 매퍼로 바꾸면 조용히 깨진다
@JsonTest
@ActiveProfiles("test")
@DisplayName("ComposeResultConsumer")
class ComposeResultConsumerTest {

    private static final String QUEUE_URL = "https://sqs.test/queue";

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ComposeService composeService;

    private final ComposeOutputVerifier outputVerifier = mock(ComposeOutputVerifier.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private ComposeResultConsumer consumer;
    private SqsClient sqsClient;

    @AfterEach
    void tearDown() {
        if (consumer != null && consumer.isRunning()) {
            consumer.stop();
        }
    }

    // ── 기동 관문 ──────────────────────────────

    @Test
    @DisplayName("큐 URL 이 비어 있으면 기동에서 죽는다 — 통지를 조용히 흘리는 것보다 낫다")
    void failsFastWithoutQueueUrl() {
        assertThatThrownBy(() -> new ComposeResultConsumer(
                mock(SqsClient.class), objectMapper, composeService, metrics(), mock(ComposeOutputVerifier.class), properties(""), 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("compose-result-queue-url");
    }

    @Test
    @DisplayName("SQS 설정 묶음이 없거나 큐 URL 이 null 이어도 기동에서 죽는다")
    void failsFastWithoutSqsProperties() {
        for (AwsProperties.Sqs sqs : new AwsProperties.Sqs[]{null, new AwsProperties.Sqs(null), new AwsProperties.Sqs("  ")}) {
            AwsProperties properties = new AwsProperties("ap-northeast-2", new AwsProperties.S3("harucuts3"),
                    new AwsProperties.Lambda("harucut-compose"), sqs);

            assertThatThrownBy(() -> new ComposeResultConsumer(
                    mock(SqsClient.class), objectMapper, composeService, metrics(), outputVerifier, properties, 1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("compose-result-queue-url");
        }
    }

    @Test
    @DisplayName("소비자 수는 1 이상이어야 한다 — 0 은 기동에서 죽는다")
    void rejectsZeroWorkers() {
        assertThatThrownBy(() -> new ComposeResultConsumer(mock(SqsClient.class), objectMapper,
                composeService, metrics(), outputVerifier, properties(QUEUE_URL), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compose.result-consumer.workers");
    }

    @Test
    @DisplayName("두 소비자가 동시에 처리하던 통지는 종료 요청 후에도 각각 완료한 뒤 삭제한다")
    void handlesTwoNotificationsConcurrently() throws Exception {
        String first = notification("Success", "\"responsePayload\":{\"ok\":true}");
        String second = first.replace("\"jobId\": 231", "\"jobId\": 232");
        var pending = new ConcurrentLinkedQueue<>(List.of(
                Message.builder().body(first).receiptHandle("receipt-231").build(),
                Message.builder().body(second).receiptHandle("receipt-232").build()));
        var handling = new CountDownLatch(2);
        var allowCompletion = new CountDownLatch(1);
        var deleted = new CountDownLatch(2);
        sqsClient = mock(SqsClient.class);
        given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(call -> {
            Message message = pending.poll();
            if (message == null) {
                Thread.sleep(20);
                return ReceiveMessageResponse.builder().build();
            }
            return ReceiveMessageResponse.builder().messages(message).build();
        });
        given(composeService.completeJob(anyLong(), anyString(), anyString())).willAnswer(call -> {
            handling.countDown();
            return allowCompletion.await(10, TimeUnit.SECONDS);
        });
        given(sqsClient.deleteMessage(any(DeleteMessageRequest.class))).willAnswer(call -> {
            deleted.countDown();
            return null;
        });

        start(2);
        CompletableFuture<Void> stopping;
        try {
            assertThat(handling.await(5, TimeUnit.SECONDS)).isTrue();
            stopping = CompletableFuture.runAsync(consumer::stop);
            await().atMost(Duration.ofSeconds(5)).until(() -> !consumer.isRunning());
            then(sqsClient).should(never()).deleteMessage(any(DeleteMessageRequest.class));
        } finally {
            allowCompletion.countDown();
        }
        stopping.get(5, TimeUnit.SECONDS);
        assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
        then(composeService).should().completeJob(231L, RESULT_KEY, THUMB_KEY);
        then(composeService).should().completeJob(232L, RESULT_KEY, THUMB_KEY);
        ArgumentCaptor<DeleteMessageRequest> requests = ArgumentCaptor.forClass(DeleteMessageRequest.class);
        then(sqsClient).should(times(2)).deleteMessage(requests.capture());
        assertThat(requests.getAllValues()).extracting(DeleteMessageRequest::receiptHandle)
                .containsExactlyInAnyOrder("receipt-231", "receipt-232");
    }

    // ── 통지 처리 ──────────────────────────────

    @Nested
    @DisplayName("condition 분기")
    class Conditions {

        @Test
        @DisplayName("작업 행이 없으면(탈퇴) 결과를 지우고 통지를 끝낸다 — 재전달을 돌다 DLQ 로 가지 않는다")
        void discardsWhenJobGone() throws Exception {
            given(composeService.discardIfJobGone(anyLong(), any(), any())).willReturn(true);

            CountDownLatch deleted = runWith(notification("Success", """
                    "responsePayload":{"ok":true}"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should(never()).completeJob(anyLong(), any(), any());
        }

        @Test
        @DisplayName("Success 는 Job 을 완료로 확정하고 메시지를 지운다")
        void successCompletesJobAndDeletesMessage() throws Exception {
            CountDownLatch deleted = runWith(notification("Success", """
                    "responsePayload": { "ok": true }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().completeJob(JOB_ID, RESULT_KEY, THUMB_KEY);
            then(composeService).should(never()).sameInput(anyLong(), any());   // 예전 계약은 지문·체크섬을 대조하지 않는다
            then(outputVerifier).shouldHaveNoInteractions();
            assertThat(notified("success")).isEqualTo(1);
        }

        // 보류 영역(옛 서버 호환) — 운영 코드는 그대로 두고 지금 동작만 고정한다
        @Test
        @DisplayName("jobId 없는 통지(전환 이전 서버가 보낸 payload)는 아무것도 확정하지 않고 지운다 — no_job_id 로 센다")
        void notificationWithoutJobIdIsSkippedAndDeleted() throws Exception {
            CountDownLatch deleted = runWith(notification("Success", """
                    "responsePayload": { "ok": true }""").replace("\"jobId\": 231,", ""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).shouldHaveNoInteractions();
            assertThat(notified("no_job_id")).isEqualTo(1);
            assertThat(notified("success")).isZero();
        }

        @Test
        @DisplayName("requestPayload 가 통째로 없는 통지도 같은 길이다 — NPE 로 DLQ 에 보내지 않는다")
        void notificationWithoutRequestPayloadIsSkipped() throws Exception {
            CountDownLatch deleted = runWith("""
                    { "requestContext": { "condition": "Success" }, "responsePayload": { "ok": true } }""");

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).shouldHaveNoInteractions();
            assertThat(notified("no_job_id")).isEqualTo(1);
        }

        @Test
        @DisplayName("깨진 본문은 지우지 않는다 — 재전달을 돌다 DLQ 로 가서 사람이 본다")
        void malformedBodyIsKept() throws Exception {
            CountDownLatch received = new CountDownLatch(2);   // 깨진 메시지 1번 + 그 뒤 빈 폴링 1번 = 처리가 끝났다
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                received.countDown();
                if (received.getCount() == 1) {
                    return response("{not-json");
                }
                Thread.sleep(20);
                return ReceiveMessageResponse.builder().messages(List.of()).build();
            });

            start();

            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
            then(sqsClient).should(never()).deleteMessage(any(DeleteMessageRequest.class));
            then(composeService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("RetriesExhausted 는 영구 실패로 확정한다 — 함수가 최초 1회 + 재시도 2회를 다 썼다")
        void retriesExhaustedFailsJob() throws Exception {
            CountDownLatch deleted = runWith(notification("RetriesExhausted", """
                    "responsePayload": {
                      "errorMessage": "The specified key does not exist.",
                      "errorType": "software.amazon.awssdk.services.s3.model.NoSuchKeyException"
                    }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().failJob(JOB_ID,
                    "software.amazon.awssdk.services.s3.model.NoSuchKeyException: The specified key does not exist.",
                    ComposeFailureCode.UNKNOWN, null);
            then(composeService).should(never()).completeJob(anyLong(), anyString(), anyString());
            // 서비스가 반영하지 않은 실패(이미 끝났거나 지난 시도 — 목의 기본값 false)는 영구 실패로 세지 않는다
            assertThat(notified("retries_exhausted")).isZero();
        }

        @Test
        @DisplayName("서비스가 반영한 영구 실패만 retries_exhausted 로 센다")
        void appliedFailureIsCounted() throws Exception {
            given(composeService.failJob(eq(JOB_ID), anyString(), any(), isNull())).willReturn(true);

            CountDownLatch deleted = runWith(notification("RetriesExhausted", """
                    "responsePayload": { "errorMessage": "[RENDER_FAILED] x", "errorType": "E" }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(notified("retries_exhausted")).isEqualTo(1);
            assertThat(notified("transient")).isZero();
        }

        @Test
        @DisplayName("실패 종류: 실행기가 문구 머리말로 실은 코드를 그대로 남긴다 — 코드 없는 옛 실행기의 실패는 UNKNOWN(다른 종류로 꾸미지 않는다)")
        void failureCodeFromNotification() throws Exception {
            CountDownLatch deleted = runWith(notification("RetriesExhausted", """
                    "responsePayload": {
                      "errorMessage": "[SOURCE_UNREADABLE] 이미지 형식을 인식할 수 없다",
                      "errorType": "com.harucut.media.compose.ComposeFailureException"
                    }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().failJob(eq(JOB_ID), anyString(), eq(ComposeFailureCode.SOURCE_UNREADABLE), isNull());
        }

        @Test
        @DisplayName("출력 계약 2 성공: 저장된 한 쌍을 대조해 같을 때만 체크섬과 함께 완료로 확정한다")
        void verifiedPairCompletes() throws Exception {
            given(composeService.sameInput(eq(JOB_ID), any())).willReturn(true);
            given(outputVerifier.verified(any(), any())).willReturn(true);
            CountDownLatch deleted = runWith(verifiedNotification("Success", 2, """
                    "responsePayload": { "ok": true, "resultSha256": "UkVT", "thumbnailSha256": "VEhVTUI=", "attemptNo": 2, "contract": 2 }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().completeJob(JOB_ID, RESULT_KEY, THUMB_KEY, "UkVT", "VEhVTUI=");
            ArgumentCaptor<ComposeLambdaResult> result = ArgumentCaptor.captor();
            then(outputVerifier).should().verified(any(), result.capture());
            assertThat(result.getValue().resultSha256()).isEqualTo("UkVT");
            then(composeService).should(never()).completeJob(anyLong(), anyString(), anyString());   // 예전 계약 길로 새지 않는다
            assertThat(notified("success")).isEqualTo(1);
        }

        @Test
        @DisplayName("출력 계약 2 성공인데 입력 지문이 이 작업의 것이 아니면 공개하지 않고 OUTPUT_CONFLICT 최종 실패(R5 L492, O41)")
        void otherInputFails() throws Exception {
            given(composeService.sameInput(eq(JOB_ID), any())).willReturn(false);
            given(outputVerifier.verified(any(), any())).willReturn(true);   // 저장된 쌍은 맞아도 다른 입력의 실행이면 받지 않는다
            CountDownLatch deleted = runWith(verifiedNotification("Success", 2, """
                    "responsePayload": { "ok": true, "resultSha256": "UkVT", "thumbnailSha256": "VEhVTUI=", "attemptNo": 2, "inputFingerprint": "other" }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().failJob(eq(JOB_ID), anyString(), eq(ComposeFailureCode.OUTPUT_CONFLICT));
            then(composeService).should(never()).completeJob(anyLong(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("출력 계약 2 성공인데 저장된 쌍이 다르거나 검증할 수 없으면 공개하지 않고 OUTPUT_CONFLICT 최종 실패")
        void unverifiedPairFails() throws Exception {
            given(composeService.sameInput(eq(JOB_ID), any())).willReturn(true);
            given(outputVerifier.verified(any(), any())).willReturn(false);
            CountDownLatch deleted = runWith(verifiedNotification("Success", 1, """
                    "responsePayload": { "ok": true }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().failJob(eq(JOB_ID), anyString(), eq(ComposeFailureCode.OUTPUT_CONFLICT));
            then(composeService).should(never()).completeJob(anyLong(), anyString(), anyString(), any(), any());
            then(composeService).should(never()).completeJob(anyLong(), anyString(), anyString());
            assertThat(notified("retries_exhausted")).isEqualTo(1);
            assertThat(notified("success")).isZero();
        }

        @Test
        @DisplayName("출력 계약 2 성공인데 응답 본문이 없으면 지문 없이 대조해 거절한다 — NPE 로 재전달을 돌지 않는다")
        void verifiedPairWithoutResponsePayloadFails() throws Exception {
            given(composeService.sameInput(JOB_ID, null)).willReturn(false);
            CountDownLatch deleted = runWith(verifiedNotification("Success", 1, """
                    "responseContext": null"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().sameInput(JOB_ID, null);
            then(composeService).should().failJob(eq(JOB_ID), anyString(), eq(ComposeFailureCode.OUTPUT_CONFLICT));
            then(outputVerifier).shouldHaveNoInteractions();   // 지문에서 이미 걸렸다
        }

        @Test
        @DisplayName("실패 통지는 payload 의 시도 번호와 함께 넘긴다 — 지난 시도의 늦은 실패는 서비스가 반영하지 않는다")
        void failurePassesAttempt() throws Exception {
            CountDownLatch deleted = runWith(verifiedNotification("RetriesExhausted", 1, """
                    "responsePayload": { "errorMessage": "[RENDER_FAILED] x", "errorType": "E" }"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().failJob(eq(JOB_ID), anyString(), eq(ComposeFailureCode.RENDER_FAILED), eq(1));
        }

        // 이 분기가 개선 전 30% 유실의 재발 방지선이다.
        // 여기서 failJob 을 부르면 재시도 가능한 실패가 영구 손실이 된다
        // EventAgeExceeded 같은 일시적 condition 도, AWS 가 나중에 추가할 모르는 condition 도 같은 길이다
        @ParameterizedTest
        @ValueSource(strings = {"EventAgeExceeded", "SomethingAwsAddsIn2027"})
        @DisplayName("Success·RetriesExhausted 가 아닌 condition 은 아무것도 확정하지 않는다 — PENDING 으로 두고 재실행에 맡긴다")
        void otherConditionsLeaveJobPending(String condition) throws Exception {
            CountDownLatch deleted = runWith(notification(condition, """
                    "responseContext": null"""));

            assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();
            then(composeService).should().discardIfJobGone(JOB_ID, RESULT_KEY, THUMB_KEY);
            then(composeService).shouldHaveNoMoreInteractions();
            assertThat(notified("transient")).isEqualTo(1);
        }

        @Test
        @DisplayName("requestContext 가 없는 통지(condition 을 모름)도 일시적으로 본다 — debug 로그를 켜 둔 서버에서도 처리 시간 로그 때문에 실패하지 않는다")
        void missingRequestContextIsTransientEvenWithDebugLogging() throws Exception {
            Logger logger = (Logger) LoggerFactory.getLogger(ComposeResultConsumer.class);
            Level before = logger.getLevel();
            logger.setLevel(Level.DEBUG);
            try {
                String body = notification("Success", """
                        "responsePayload": { "ok": true }""");
                String withoutContext = body.substring(0, body.indexOf("\"requestContext\""))
                        + body.substring(body.indexOf("\"requestPayload\""));
                CountDownLatch deleted = runWith(withoutContext);
                assertThat(deleted.await(5, TimeUnit.SECONDS)).isTrue();

                // 같은 설정에서 평범한 성공 통지도 지워진다
                consumer.stop();
                CountDownLatch deletedSuccess = runWith(body);
                assertThat(deletedSuccess.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                logger.setLevel(before);
            }
            assertThat(notified("transient")).isEqualTo(1);
            assertThat(notified("success")).isEqualTo(1);
            then(composeService).should(never()).failJob(anyLong(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("실패 처리")
    class Failures {

        @Test
        @DisplayName("처리에 실패하면 메시지를 지우지 않는다 — 재전달되고 결국 DLQ 로 간다")
        void keepsMessageWhenHandlingFails() throws Exception {
            willThrow(new IllegalStateException("합성 Job이 사라졌다"))
                    .given(composeService).completeJob(anyLong(), anyString(), anyString());
            CountDownLatch attempted = new CountDownLatch(1);
            AtomicBoolean deleteCalled = new AtomicBoolean(false);

            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class)))
                    .willAnswer(invocation -> {
                        if (attempted.getCount() > 0) {
                            attempted.countDown();
                            return response(notification("Success", """
                                    "responsePayload": { "ok": true }"""));
                        }
                        Thread.sleep(20);
                        return ReceiveMessageResponse.builder().messages(List.of()).build();
                    });
            given(sqsClient.deleteMessage(any(DeleteMessageRequest.class)))
                    .willAnswer(invocation -> {
                        deleteCalled.set(true);
                        return null;
                    });

            start();
            assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200);   // 지웠다면 이 사이에 지웠다

            assertThat(deleteCalled)
                    .as("지워버리면 통지가 사라지고 Job 은 PENDING 으로 남아 재실행에 떠넘겨진다")
                    .isFalse();
        }

        @Test
        @DisplayName("수신이 계속 실패해도 소비자 스레드가 죽지 않는다 — 백오프 후 다시 시도한다")
        void survivesReceiveFailure() throws Exception {
            CountDownLatch attempts = new CountDownLatch(2);
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class)))
                    .willAnswer(invocation -> {
                        attempts.countDown();
                        throw new RuntimeException("자격증명 만료");
                    });

            start();

            // 백오프가 5초라 두 번째 시도까지 기다린다. 스레드가 죽었다면 영원히 1로 남는다
            assertThat(attempts.await(8, TimeUnit.SECONDS))
                    .as("여기서 안 잡으면 스레드가 죽고 소비가 영영 멈춘다")
                    .isTrue();
            assertThat(consumer.isRunning()).isTrue();
        }
    }

    @Nested
    @DisplayName("롱폴링 파라미터")
    class PollingParameters {

        @Test
        @DisplayName("대기·가시성 타임아웃을 요청에 명시한다 — 큐 속성에 의존하지 않는다")
        void specifiesWaitAndVisibilityExplicitly() throws Exception {
            CountDownLatch received = new CountDownLatch(1);
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class)))
                    .willAnswer(invocation -> {
                        received.countDown();
                        Thread.sleep(20);
                        return ReceiveMessageResponse.builder().messages(List.of()).build();
                    });

            start();
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();

            ArgumentCaptor<ReceiveMessageRequest> captor =
                    ArgumentCaptor.captor();
            then(sqsClient).should(atLeastOnce())
                    .receiveMessage(captor.capture());
            ReceiveMessageRequest request = captor.getValue();

            assertThat(request.queueUrl()).isEqualTo(QUEUE_URL);
            // 20 은 SQS 롱폴링 상한이자 SqsClient 소켓 타임아웃(30초)보다 짧아야 하는 값이다
            assertThat(request.waitTimeSeconds()).isEqualTo(20);
            assertThat(request.visibilityTimeout()).isEqualTo(30);
            assertThat(request.maxNumberOfMessages()).isEqualTo(10);
            assertThat(request.messageSystemAttributeNames()).contains(MessageSystemAttributeName.SENT_TIMESTAMP);
        }
    }

    @Nested
    @DisplayName("수명주기 — 시작·정지")
    class Lifecycle {

        @Test
        @DisplayName("시작 전의 정지는 아무것도 하지 않고, 이미 도는 소비자를 다시 시작해도 폴링이 늘지 않는다")
        void stopBeforeStartAndDoubleStart() throws Exception {
            CountDownLatch polling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger polls = new AtomicInteger();
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                polls.incrementAndGet();
                polling.countDown();
                release.await(10, TimeUnit.SECONDS);
                return ReceiveMessageResponse.builder().build();
            });
            consumer = new ComposeResultConsumer(sqsClient, objectMapper, composeService,
                    metrics(), outputVerifier, properties(QUEUE_URL), 1);

            consumer.stop();
            assertThat(consumer.isRunning()).isFalse();

            try {
                consumer.start();
                assertThat(polling.await(5, TimeUnit.SECONDS)).isTrue();
                consumer.start();
                Thread.sleep(200);   // 두 번째 start 가 스레드를 더 띄웠다면 이 사이에 폴링이 하나 더 들어온다
                assertThat(polls).hasValue(1);
                assertThat(consumer.isRunning()).isTrue();
            } finally {
                release.countDown();
            }
        }

        @Test
        @DisplayName("정지를 요청하면 받아 둔 묶음의 남은 메시지는 시작하지 않는다 — 처리 중이던 것만 끝내고, 나머지는 가시성 타임아웃 뒤 다시 온다")
        void stopSkipsRestOfBatch() throws Exception {
            String first = notification("Success", "\"responsePayload\":{\"ok\":true}");
            String second = first.replace("\"jobId\": 231", "\"jobId\": 232");
            CountDownLatch handling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean sent = new AtomicBoolean();
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                if (sent.compareAndSet(false, true)) {
                    return ReceiveMessageResponse.builder().messages(
                            Message.builder().body(first).receiptHandle("receipt-231").build(),
                            Message.builder().body(second).receiptHandle("receipt-232").build()).build();
                }
                Thread.sleep(20);
                return ReceiveMessageResponse.builder().build();
            });
            given(composeService.completeJob(anyLong(), anyString(), anyString())).willAnswer(invocation -> {
                handling.countDown();
                return release.await(10, TimeUnit.SECONDS);
            });

            start();
            CompletableFuture<Void> stopping;
            try {
                assertThat(handling.await(5, TimeUnit.SECONDS)).isTrue();
                stopping = CompletableFuture.runAsync(consumer::stop);
                await().atMost(Duration.ofSeconds(5)).until(() -> !consumer.isRunning());
            } finally {
                release.countDown();
            }
            stopping.get(5, TimeUnit.SECONDS);

            then(composeService).should().completeJob(231L, RESULT_KEY, THUMB_KEY);
            then(composeService).should(never()).completeJob(eq(232L), anyString(), anyString());
            ArgumentCaptor<DeleteMessageRequest> requests = ArgumentCaptor.forClass(DeleteMessageRequest.class);
            then(sqsClient).should().deleteMessage(requests.capture());
            assertThat(requests.getValue().receiptHandle()).isEqualTo("receipt-231");
            assertThat(requests.getValue().queueUrl()).isEqualTo(QUEUE_URL);
        }

        @Test
        @DisplayName("정지 중에 수신이 예외로 끝나면 백오프(5초) 없이 바로 멈춘다 — 종료가 그만큼 늦어지지 않는다")
        void receiveFailureDuringStopExitsWithoutBackoff() throws Exception {
            CountDownLatch polling = new CountDownLatch(1);
            CountDownLatch fail = new CountDownLatch(1);
            AtomicInteger polls = new AtomicInteger();
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                polls.incrementAndGet();
                polling.countDown();
                fail.await(10, TimeUnit.SECONDS);
                throw new RuntimeException("연결이 닫혔다");
            });

            start();
            assertThat(polling.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Void> stopping = CompletableFuture.runAsync(consumer::stop);
            await().atMost(Duration.ofSeconds(5)).until(() -> !consumer.isRunning());
            fail.countDown();

            stopping.get(3, TimeUnit.SECONDS);   // 백오프를 탔다면 5초가 걸린다
            assertThat(polls).hasValue(1);
        }

        @Test
        @DisplayName("재촉받은(인터럽트된) 정지는 기다리지 않고 즉시 끊는다 — 수신 실패 백오프 중이던 스레드도 깨어나 끝나고, 인터럽트 표시는 남긴다")
        void interruptedStopCutsBackoffShort() throws Exception {
            CountDownLatch failed = new CountDownLatch(1);
            AtomicInteger polls = new AtomicInteger();
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                if (polls.incrementAndGet() == 1) {
                    failed.countDown();
                    throw new RuntimeException("자격증명 만료");
                }
                Thread.sleep(20);
                return ReceiveMessageResponse.builder().build();
            });
            start();
            assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200);   // 5초 백오프에 들어갔다

            assertThat(stopFromInterruptedThread()).as("인터럽트 표시를 되살린다").isTrue();
            assertThat(consumer.isRunning()).isFalse();

            // 백오프 스레드가 깨어나 끝났으면 곧바로 다시 시작할 수 있다 — 안 깨어났다면 5초 동안 「아직 종료 중」이다
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThatCode(consumer::start).doesNotThrowAnyException());
            assertThat(consumer.isRunning()).isTrue();
        }

        @Test
        @DisplayName("이전 소비자가 아직 처리 중이면 다시 시작하지 않는다 — 두 벌이 겹쳐 돌지 않게. 처리 중이던 통지는 끝까지 가고, 그 뒤에는 시작된다")
        void startWhilePreviousStillTerminatingIsRejected() throws Exception {
            CountDownLatch handling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            given(composeService.completeJob(anyLong(), anyString(), anyString())).willAnswer(invocation -> {
                handling.countDown();
                awaitIgnoringInterrupts(release);
                return true;
            });
            CountDownLatch deleted = runWith(notification("Success", """
                    "responsePayload": { "ok": true }"""));
            try {
                assertThat(handling.await(5, TimeUnit.SECONDS)).isTrue();
                stopFromInterruptedThread();

                assertThatThrownBy(() -> consumer.start())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("아직 종료 중");
                assertThat(consumer.isRunning()).isFalse();
            } finally {
                release.countDown();
            }

            assertThat(deleted.await(5, TimeUnit.SECONDS)).as("처리 중이던 통지는 삭제까지 끝낸다").isTrue();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThatCode(consumer::start).doesNotThrowAnyException());
            assertThat(consumer.isRunning()).isTrue();
        }

        // 운영 상수(롱폴링 20초 + 5초, 강제 종료 뒤 5초)를 그대로 기다린다 — 약 30초가 걸리는 시험이다.
        // 이 상한이 깨지면 종료가 stop_grace_period(60초)를 넘겨 컨테이너가 강제로 죽는다
        @Test
        @DisplayName("끝내 안 멈추는 소비자는 25초 뒤 인터럽트로 끊고 5초만 더 기다린 뒤 정지를 끝낸다 — 종료가 30초 남짓을 넘지 않는다")
        void stopGivesUpOnStuckWorker() throws Exception {
            CountDownLatch polling = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean();
            sqsClient = mock(SqsClient.class);
            given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).willAnswer(invocation -> {
                polling.countDown();
                interrupted.set(awaitIgnoringInterrupts(release));
                return ReceiveMessageResponse.builder().build();
            });
            start();
            assertThat(polling.await(5, TimeUnit.SECONDS)).isTrue();
            try {
                long startedAt = System.nanoTime();
                consumer.stop();
                Duration took = Duration.ofNanos(System.nanoTime() - startedAt);

                assertThat(took).isBetween(Duration.ofSeconds(29), Duration.ofSeconds(45));
                assertThat(consumer.isRunning()).isFalse();
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(5)).untilTrue(interrupted);   // 25초 뒤 shutdownNow 가 인터럽트를 보냈다
        }
    }

    // ── fixtures ──────────────────────────────

    // 통지 하나를 흘려보내고, 그 메시지가 삭제되면 열리는 래치를 돌려준다.
    // 삭제 = "이 통지는 처리가 끝났다"는 소비자의 유일한 신호다
    private CountDownLatch runWith(String body) {
        CountDownLatch deleted = new CountDownLatch(1);
        AtomicBoolean sent = new AtomicBoolean(false);

        sqsClient = mock(SqsClient.class);
        given(sqsClient.receiveMessage(any(ReceiveMessageRequest.class)))
                .willAnswer(invocation -> {
                    if (sent.compareAndSet(false, true)) {
                        return response(body);
                    }
                    Thread.sleep(20);
                    return ReceiveMessageResponse.builder().messages(List.of()).build();
                });
        given(sqsClient.deleteMessage(any(DeleteMessageRequest.class)))
                .willAnswer(invocation -> {
                    deleted.countDown();
                    return null;
                });

        start();
        return deleted;
    }

    private void start() {
        start(1);
    }

    private void start(int workers) {
        consumer = new ComposeResultConsumer(sqsClient, objectMapper, composeService,
                metrics(), outputVerifier, properties(QUEUE_URL), workers);
        consumer.start();
    }

    private static ReceiveMessageResponse response(String body) {
        return ReceiveMessageResponse.builder()
                .messages(Message.builder()
                        .messageId("msg-1").receiptHandle("receipt-1").body(body).build())
                .build();
    }

    // 같은 레지스트리에 다시 등록해도 같은 카운터가 나온다 — 소비자가 센 값을 시험이 읽는다
    private ComposeMetrics metrics() {
        return new ComposeMetrics(registry);
    }

    private double notified(String condition) {
        return registry.get("harucut.compose.notifications").tag("condition", condition).counter().count();
    }

    // 인터럽트를 삼키고 끝까지 기다린다 — 「shutdownNow 에도 안 멈추는 처리」를 만든다. 인터럽트를 받았는지는 돌려준다
    private static boolean awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
    }

    // 인터럽트가 걸린 스레드에서 stop 을 부른다 — 종료 훅이 재촉받는 상황. stop 이 돌아온 뒤 인터럽트 표시가 남아 있었는지 돌려준다
    private boolean stopFromInterruptedThread() throws InterruptedException {
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread stopper = new Thread(() -> {
            Thread.currentThread().interrupt();
            consumer.stop();
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        stopper.start();
        stopper.join(5_000);
        assertThat(stopper.isAlive()).as("인터럽트된 stop 은 기다리지 않고 돌아온다").isFalse();
        return stillInterrupted.get();
    }

    private static AwsProperties properties(String queueUrl) {
        return new AwsProperties("ap-northeast-2",
                new AwsProperties.S3("harucuts3"),
                new AwsProperties.Lambda("harucut-compose"),
                new AwsProperties.Sqs(queueUrl));
    }

    private static String notification(String condition, String tail) {
        return ComposeNotifications.json(condition, 1, tail);
    }

    // 출력 계약 2 payload — 시도 번호·계약이 실린다
    private static String verifiedNotification(String condition, int attemptNo, String tail) {
        return notification(condition, tail).replace("\"thumbnailKey\": \"" + THUMB_KEY + "\"",
                "\"thumbnailKey\": \"" + THUMB_KEY + "\", \"attemptNo\": " + attemptNo + ", \"contract\": 2");
    }
}
