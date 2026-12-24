package com.harucut.support;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.harucut.support.ApiAssertions.data;

/**
 * 참가자 토큰(X-Participant-Token)으로 참가 API 를 부르는 시험용 클라이언트 — 세션 → 동의 → 회차 → 입력 4장까지의 준비 단계.
 * 단계마다 성공 상태(201·200)를 확인한다. 실패를 보려는 시험은 {@link #post} 나 MockMvcTester 로 직접 부른다.
 */
public final class ParticipantClient {

    public static final String TOKEN_HEADER = "X-Participant-Token";

    private final MockMvcTester mvc;
    private final ObjectMapper objectMapper;
    private final int uploadSize;

    /** @param uploadSize 업로드 허가를 청할 때 알리는 파일 크기(바이트) — 저장소 목이 답하는 크기와 같아야 완료 확인을 지난다 */
    public ParticipantClient(MockMvcTester mvc, ObjectMapper objectMapper, int uploadSize) {
        this.mvc = mvc;
        this.objectMapper = objectMapper;
        this.uploadSize = uploadSize;
    }

    /** 참가자 토큰을 실은 JSON POST */
    public MvcTestResult post(String uri, String token, Object body) {
        return mvc.post().uri(uri).header(TOKEN_HEADER, token)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)).exchange();
    }

    /** 개인 휴대폰(BYOD) 세션 요청 — 응답째 */
    public MvcTestResult requestByodSession(String slug) {
        return mvc.post().uri("/api/public/events/{slug}/sessions", slug)
                .contentType(MediaType.APPLICATION_JSON).content("{\"channel\":\"BYOD\"}").exchange();
    }

    /** BYOD 세션을 받고 그 동의 항목(버전 1)에 동의한 ACTIVE 참가자 토큰 */
    public String activeByodSession(String slug, String eventId, String consentCode) {
        String token = data(requestByodSession(slug), 201).path("participantToken").asString();
        agree(token, eventId, consentCode);
        return token;
    }

    /** 동의 항목 하나(버전 1)에 동의 */
    public void agree(String token, String eventId, String consentCode) {
        data(post("/api/participant/events/" + eventId + "/consents", token,
                Map.of("items", List.of(Map.of("code", consentCode, "version", 1, "decision", "AGREED")))), 200);
    }

    /** 회차를 열고 captureRunId 를 돌려준다 */
    public String startRun(String token, String eventId) {
        return data(mvc.post().uri("/api/participant/events/{id}/capture-runs", eventId)
                .header(TOKEN_HEADER, token).exchange(), 201).path("captureRunId").asString();
    }

    /** 그 칸의 업로드 허가를 받고 assetId 를 돌려준다(완료 확인 전) */
    public String uploadIntent(String token, String eventId, String runId, int slot) {
        return data(post("/api/participant/events/" + eventId + "/upload-intents", token,
                Map.of("captureRunId", runId, "slotIndex", slot, "contentType", "PNG", "fileSize", uploadSize)), 201)
                .path("assetId").asString();
    }

    /** 네 칸(0~3)에 입력을 올리고 완료 확인까지 — 칸 순서대로 assetId */
    public List<String> uploadFour(String token, String eventId, String runId) {
        List<String> assetIds = new ArrayList<>();
        for (int slot = 0; slot < 4; slot++) {
            String assetId = uploadIntent(token, eventId, runId, slot);
            data(mvc.post().uri("/api/participant/assets/{id}/complete", assetId).header(TOKEN_HEADER, token).exchange(), 200);
            assetIds.add(assetId);
        }
        return assetIds;
    }

    /** 합성 요청 본문 */
    public static Map<String, Object> composeBody(String runId, Long frameVersionId, List<String> assetIds, String idempotencyKey) {
        return Map.of("captureRunId", runId, "frameVersionId", frameVersionId, "sourceAssetIds", assetIds, "idempotencyKey", idempotencyKey);
    }
}
