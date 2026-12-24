package com.harucut.isolation;

import com.harucut.support.EventSetup;
import com.harucut.support.ParticipantClient;
import com.harucut.support.UploadStubs;
import static com.harucut.support.Images.png;
import com.harucut.support.EventFixtures;
import static com.harucut.support.ApiAssertions.data;
import com.harucut.booth.service.BoothDeviceService;
import com.harucut.config.RateLimiter;
import com.harucut.storage.service.FileStorageService;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * P3-6 격리 검수 (R5 21절, ADR-0009 §7-2) — 행사 자격(참가자 토큰·부스 토큰)은 그 행사 안에서만 쓰인다.
 * 고객 A 행사의 참가자·부스 기기가 고객 B 행사의 회차·작업·자산·발행본 id 로 참가·부스 API 를 부른다.
 * 대상은 계약에서 읽는다(회원 API 전수 검사와 같은 방식 — CrossTenantIsolationTest).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@DisplayName("격리 — 행사 자격의 교차 사용(계약 전수)")
class CrossEventCredentialIsolationTest {

    private static final String BOOTH = "X-Booth-Token";
    private static final String PARTICIPANT = ParticipantClient.TOKEN_HEADER;

    @Autowired private EventSetup eventSetup;
    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private BoothDeviceService boothDeviceService;

    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    private byte[] png;
    private ParticipantClient participant;
    private String participantA;
    private String boothA;
    private final Map<String, String> ids = new LinkedHashMap<>();
    private final Map<String, String> bodies = new LinkedHashMap<>();
    private final Map<String, String> ownerOf = new LinkedHashMap<>();

    record Live(String eventId, String slug, Long frameVersionId) {
    }

    @BeforeEach
    void twoLiveEvents() throws IOException {
        png = png();
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        UploadStubs.participantUploads(fileStorageService, png);
        participant = new ParticipantClient(mvc, objectMapper, png.length);

        Live a = live("a@a.com", "A사", "a-live");
        Live b = live("b@b.com", "B사", "b-live");

        // B — 부스 손님이 회차를 열고 4장을 올려 합성까지 했다, 다섯 번째 자산은 올리기만 했다
        String boothB = boothToken(b);
        String guestB = data(mvc.post().uri("/api/booth/participant-sessions").header(BOOTH, boothB).exchange(), 201)
                .path("participantToken").asString();
        participant.agree(guestB, b.eventId(), "photo");
        String runB = participant.startRun(guestB, b.eventId());
        List<String> assetsB = participant.uploadFour(guestB, b.eventId(), runB);
        String jobB = data(participant.post("/api/participant/events/" + b.eventId() + "/compose-jobs", guestB,
                ParticipantClient.composeBody(runB, b.frameVersionId(), assetsB, "k-b")), 202).path("jobId").asString();

        // A — BYOD 참가자(동의 완료)와 연결된 부스 기기
        participantA = participant.activeByodSession(a.slug(), a.eventId(), "photo");
        boothA = boothToken(a);

        ids.put("eventId", b.eventId());
        ids.put("captureRunId", runB);
        ids.put("jobId", jobB);
        ids.put("assetId", participant.uploadIntent(guestB, b.eventId(), runB, 0));
        ids.put("frameVersionId", b.frameVersionId().toString());
        bodies.put("POST /api/participant/events/{eventId}/compose-jobs", json(
                ParticipantClient.composeBody(runB, b.frameVersionId(), assetsB, "k-intrude")));
        bodies.put("POST /api/participant/events/{eventId}/text-preview", json(Map.of("captureRunId", runB,
                "frameVersionId", b.frameVersionId(), "text", "침입", "styleId", "pretendard-bold-dark")));
        bodies.put("POST /api/participant/events/{eventId}/consents",
                "{\"items\":[{\"code\":\"photo\",\"version\":1,\"decision\":\"AGREED\"}]}");
        bodies.put("POST /api/participant/events/{eventId}/upload-intents", json(Map.of("captureRunId", runB, "slotIndex", 1,
                "contentType", "PNG", "fileSize", png.length)));
        bodies.put("POST /api/booth/capture-runs/{captureRunId}/close", "{\"stateVersion\":1}");
        bodies.put("POST /api/booth/capture-runs/{captureRunId}/result-access", "{\"stateVersion\":1}");
    }

    @Test
    @DisplayName("A 행사의 참가자·부스 토큰으로 B 행사의 id 를 넣은 참가·부스 API 전부: 2xx 없음(403·404), B 의 자원 내용 노출 없음")
    void foreignEventIdsWithEventCredentials() throws IOException {
        List<String> violations = new ArrayList<>();
        int checked = 0;
        for (ApiContract.Endpoint endpoint : contract()) {
            String header = endpoint.template().startsWith("/api/booth/") ? BOOTH : PARTICIPANT;
            String token = header.equals(BOOTH) ? boothA : participantA;
            String body = bodies.get(endpoint.key());
            if (endpoint.hasBody() && body == null) {
                violations.add(endpoint.key() + " — 본문 견본이 없다(bodies 에 B 기준 유효 본문을 더할 것)");
                continue;
            }
            var request = mvc.method(HttpMethod.valueOf(endpoint.method().toUpperCase())).uri(ApiContract.resolve(endpoint, ids::get, ids::get))
                    .header(header, token);
            if (body != null) {
                request = request.contentType(MediaType.APPLICATION_JSON).content(body);
            }
            MvcTestResult result = request.exchange();
            checked++;
            int status = result.getResponse().getStatus();
            String response = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (status != 403 && status != 404) {
                violations.add(endpoint.key() + " → " + status + " " + response);
            }
            if (response.contains("B사") || response.contains("https://s3/")) {
                violations.add(endpoint.key() + " — 응답에 B 의 자원 노출: " + response);
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(10);
        assertThat(violations).isEmpty();
    }

    // 참가·부스 API 중 경로에 B 의 id 를 넣을 수 있는 것 전부
    private List<ApiContract.Endpoint> contract() throws IOException {
        List<ApiContract.Endpoint> endpoints = new ArrayList<>(ApiContract.endpoints(objectMapper,
                path -> (path.startsWith("/api/participant/") || path.startsWith("/api/booth/")) && path.contains("{")));
        // 부스의 회차 닫기는 그 손님 세션을 끝낸다 — 참가 API 를 먼저 부른다(본문 검증용으로 B 자격으로 돌려도 순서가 맞게)
        endpoints.sort(Comparator.comparing((ApiContract.Endpoint endpoint) -> endpoint.template().startsWith("/api/booth/")));
        return endpoints;
    }

    private Live live(String email, String workspaceName, String slug) {
        User owner = userRepository.save(User.localUser(email, "e", workspaceName + " 오너"));
        String workspaceId = eventSetup.organization(owner, workspaceName).workspaceId();
        Long frameVersionId = eventSetup.publishedFrame(owner, workspaceId, workspaceName + " 프레임").frameVersionId();
        String eventId = eventSetup.publishedEvent(owner, workspaceId, EventFixtures.settings(workspaceName + " 행사", slug),
                EventSetup.with(EventFixtures.publishable(frameVersionId, "photo", "사진 동의", "본문"), "boothEnabled", true)).eventId();
        ownerOf.put(eventId, owner.getPublicId());
        return new Live(eventId, slug, frameVersionId);
    }

    private String boothToken(Live event) {
        String code = boothDeviceService.create(ownerOf.get(event.eventId()), event.eventId(), "부스").pairingCode();
        return data(mvc.post().uri("/api/public/booth-pairings/redeem").contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("code", code))).exchange(), 200).path("boothToken").asString();
    }

    private String json(Object value) {
        return objectMapper.writeValueAsString(value);
    }
}
