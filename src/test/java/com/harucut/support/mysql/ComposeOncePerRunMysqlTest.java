package com.harucut.support.mysql;

import com.harucut.asset.repository.AssetRepository;
import com.harucut.config.RateLimiter;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.media.compose.ComposeFailureCode;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.media.service.ComposeService;
import com.harucut.storage.service.FileStorageService;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.support.Images;
import com.harucut.support.ParticipantClient;
import com.harucut.support.UploadStubs;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * 회차 하나는 결과 하나 — 서로 다른 멱등키·사진으로 동시에 접수해도 작업은 하나다. 접수끼리는 회차 행으로 줄을 서고,
 * 뒤에 온 쪽이 REPEATABLE READ 스냅샷이 아니라 방금 커밋된 작업을 봐야 한다.
 */
@MysqlTest
@AutoConfigureMockMvc
@DisplayName("회차당 합성 하나·입력 행 정리 — 실제 MySQL")
class ComposeOncePerRunMysqlTest {

    @Container
    @ServiceConnection
    static MySQLContainer mysql = MysqlContainers.mysql();

    @Autowired private EventSetup eventSetup;
    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private ComposeJobRepository composeJobRepository;
    @Autowired private ComposeService composeService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    private ParticipantClient client;
    private String slug;
    private String eventId;
    private Long frameVersionId;

    @BeforeEach
    void setUp() {
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        byte[] png = Images.png();
        UploadStubs.participantUploads(fileStorageService, png);
        client = new ParticipantClient(mvc, objectMapper, png.length);
        User operator = userRepository.save(User.localUser(UUID.randomUUID() + "@once.test", "e", "운영자"));
        String workspaceId = eventSetup.organization(operator, "팀").workspaceId();
        FrameVersionResponse frame = eventSetup.publishedFrame(operator, workspaceId);
        frameVersionId = frame.frameVersionId();
        slug = "once-" + UUID.randomUUID().toString().substring(0, 8);
        eventId = eventSetup.publishedEvent(operator, workspaceId, EventFixtures.settings("행사", slug),
                EventFixtures.publishable(frameVersionId)).eventId();
    }

    @Test
    @DisplayName("같은 회차에 다른 사진·다른 키로 동시에 접수하면 하나만 접수되고 다른 하나는 409 PART-009 — 사용량도 한 번만 예약한다")
    void concurrentSubmissions() throws Exception {
        for (int round = 0; round < 5; round++) {
            String token = client.activeByodSession(slug, eventId, "c");
            String runId = client.startRun(token, eventId);
            List<String> first = client.uploadFour(token, eventId, runId);
            List<String> second = client.uploadFour(token, eventId, runId);
            long jobs = composeJobRepository.count();
            long reserved = count("usage_reservation");

            CountDownLatch start = new CountDownLatch(1);
            CompletableFuture<MvcTestResult> a = submit(start, token, runId, first, "a");
            CompletableFuture<MvcTestResult> b = submit(start, token, runId, second, "b");
            start.countDown();

            List<Integer> statuses = new ArrayList<>(List.of(status(a), status(b)));
            assertThat(statuses).containsExactlyInAnyOrder(202, 409);
            MvcTestResult loser = status(a) == 409 ? a.get() : b.get();
            assertThat(loser.getResponse().getContentAsString()).contains("PART-009").contains("jobId");
            assertThat(composeJobRepository.count()).isEqualTo(jobs + 1);
            assertThat(count("usage_reservation")).isEqualTo(reserved + 1);
        }
    }

    @Test
    @DisplayName("여러 회차가 한꺼번에 접수해도 서로 막거나 교착하지 않는다")
    void differentRunsDoNotCollide() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<MvcTestResult>> submissions = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String token = client.activeByodSession(slug, eventId, "c");
            String runId = client.startRun(token, eventId);
            submissions.add(submit(start, token, runId, client.uploadFour(token, eventId, runId), "k"));
        }
        start.countDown();

        for (CompletableFuture<MvcTestResult> submission : submissions) {
            assertThat(status(submission)).isEqualTo(202);
        }
    }

    @Test
    @DisplayName("기한 지난 입력 행 정리는 다른 회차의 입력을 잠그지 않는다 — 진행 중인 촬영이 자기 입력 행을 쥐고 있어도 기다리지 않는다")
    void cleanupDoesNotWaitForOtherInputs() throws Exception {
        String doneToken = client.activeByodSession(slug, eventId, "c");
        String doneRun = client.startRun(doneToken, eventId);
        List<String> settled = client.uploadFour(doneToken, eventId, doneRun);
        MvcTestResult accepted = client.post("/api/participant/events/" + eventId + "/compose-jobs", doneToken,
                ParticipantClient.composeBody(doneRun, frameVersionId, settled, "old"));
        Long jobId = objectMapper.readTree(accepted.getResponse().getContentAsByteArray()).path("data").path("jobId").asLong();
        composeService.failJob(jobId, "시험", ComposeFailureCode.UNKNOWN);
        jdbcTemplate.update("update compose_job set created_at = ? where compose_job_id = ?", LocalDateTime.now().minusDays(40), jobId);

        String busyToken = client.activeByodSession(slug, eventId, "c");
        List<String> busy = client.uploadFour(busyToken, eventId, client.startRun(busyToken, eventId));

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.queryForList("select asset_id from asset where public_id = ? for update", busy.get(0));
            CompletableFuture<Integer> cleanup = CompletableFuture.supplyAsync(() -> {
                List<Long> ids = assetRepository.findSettledCaptureInputIds(LocalDateTime.now().minusDays(30), PageRequest.of(0, 100));
                new TransactionTemplate(transactionManager).executeWithoutResult(inner -> assetRepository.deleteAllByIdInBatch(ids));
                return ids.size();
            });
            assertThat(cleanup).succeedsWithin(5, TimeUnit.SECONDS).isEqualTo(4);
        });
        assertThat(assetRepository.findAllByPublicIdIn(settled)).isEmpty();
        assertThat(assetRepository.findAllByPublicIdIn(busy)).hasSize(4);
    }

    private CompletableFuture<MvcTestResult> submit(CountDownLatch start, String token, String runId, List<String> assets, String key) {
        return CompletableFuture.supplyAsync(() -> {
            Races.await(start);
            return client.post("/api/participant/events/" + eventId + "/compose-jobs", token,
                    ParticipantClient.composeBody(runId, frameVersionId, assets, key));
        });
    }

    private static int status(CompletableFuture<MvcTestResult> submission) throws Exception {
        return submission.get(30, TimeUnit.SECONDS).getResponse().getStatus();
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Long.class);
    }
}
