package com.harucut.export;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.event.entity.Event;
import com.harucut.event.repository.EventRepository;
import com.harucut.event.service.EventService;
import com.harucut.export.entity.ExportJob;
import com.harucut.export.entity.ExportJobItem;
import com.harucut.export.enums.ExportScope;
import com.harucut.export.repository.ExportJobItemRepository;
import com.harucut.export.repository.ExportJobRepository;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import com.harucut.support.AccessCookies;
import com.harucut.support.CommitsRows;
import com.harucut.support.ComposeFixtures;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.harucut.support.ApiAssertions.assertCode;
import static com.harucut.support.ApiAssertions.data;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

/*
 * 묶음 받기의 「무효면 그 자리에서 EXPIRED 로 바꾸고 410」 이 **커밋돼 남는지**를 실제 트랜잭션 경계로 본다.
 * 시험에 @Transactional 이 없다 — 요청 하나가 제 트랜잭션을 열고 닫으며, 410 을 던진 뒤의 상태를 다른 트랜잭션(JDBC)으로 다시 읽는다.
 * (@Transactional 시험에서는 바깥 트랜잭션이 살아 있어, noRollbackFor 가 빠져도 EXPIRED 가 보인다 — 그 차이를 여기서 잡는다.)
 * 커밋된 행이 남으므로 이 문맥은 따로 쓴다(properties 가 캐시 키를 가른다 — 다른 시험의 DB 에 행을 남기지 않는다).
 */
@CommitsRows
@SpringBootTest(properties = "harucut.test.context=export-receive-commit")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("묶음 받기 — 무효 판정이 커밋돼 남는다(실제 트랜잭션 경계)")
class ExportReceiveCommitIntegrationTest {

    @Autowired private MockMvcTester mvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private EventSetup eventSetup;
    @Autowired private EventService eventService;
    @Autowired private EventRepository eventRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ParticipantRepository participantRepository;
    @Autowired private ComposeJobRepository composeJobRepository;
    @Autowired private ExportJobRepository exportJobRepository;
    @Autowired private ExportJobItemRepository itemRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;

    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private S3Deleter s3Deleter;

    private TransactionTemplate transaction;
    private User owner;
    private EventSetup.Org org;
    private Event event;
    private ComposeJob photo;

    @BeforeEach
    void committedEventWithOnePhoto() {
        given(fileStorageService.shortDownloadUrl(anyString(), anyString())).willReturn("https://s3/zip");
        given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));
        transaction = new TransactionTemplate(transactionManager);
        String unique = UUID.randomUUID().toString().substring(0, 8);
        transaction.executeWithoutResult(status -> {
            owner = userRepository.save(User.localUser("commit-" + unique + "@harucut.com", "e", "오너"));
            org = eventSetup.organization(owner, "웨딩홀 " + unique);
            event = eventRepository.findByPublicId(eventService.create(owner.getPublicId(), org.workspaceId(),
                    EventFixtures.settings("커밋 행사", "commit-" + unique)).eventId()).orElseThrow();
            Participant participant = participantRepository.save(Participant.byod(event.getId()));
            photo = composeJobRepository.save(ComposeJob.forParticipant(participant.getId(), "uploads/events/e/", 1L, "k-" + unique,
                    List.of("a", "b", "c", "d"), ComposeFixtures.spec(), event.getId(), null, null, 41L));
            composeJobRepository.markDone(photo.getId(), "uploads/events/e/results/" + unique + ".jpg", null, null,
                    ComposeStatus.PENDING, ComposeStatus.DONE);
        });
    }

    @Test
    @DisplayName("행사 묶음: 기한이 지난 묶음을 받으면 410 EXPORT-002, 그 뒤에도 EXPIRED 가 남고 객체 삭제를 예약했다 — 다시 받아도 410")
    void eventExportPastDeadlineStaysExpired() {
        ExportJob export = doneExport(ExportJob.pending(event.getWorkspaceId(), event.getId(), event.getPublicId(), owner.getId(), 1),
                LocalDateTime.now().minusMinutes(1));

        assertCode(receiveEvent(export), 410, "EXPORT-002");

        assertThat(committedStatus(export)).isEqualTo("EXPIRED");
        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
        // 감사에는 받은 기록이 없다(무효 판정은 URL 을 내주기 전이다)
        assertThat(audits("EXPORT_DOWNLOADED", export)).isZero();
        assertCode(receiveEvent(export), 410, "EXPORT-002");
    }

    @Test
    @DisplayName("행사 묶음: 기한은 남았지만 담긴 사진이 지워진 묶음을 받으면 410 EXPORT-002, 그 뒤에도 EXPIRED 가 남는다")
    void eventExportWithDeletedPhotoStaysExpired() {
        ExportJob export = doneExport(ExportJob.pending(event.getWorkspaceId(), event.getId(), event.getPublicId(), owner.getId(), 1),
                LocalDateTime.now().plusHours(1));
        // 사진함 삭제는 묶음을 그 자리에서 무효로 한다 — 여기서는 그 길을 지나지 않고 사진 행만 지워진 상태를 만든다(보관 종료 정리와 같은 모양)
        jdbcTemplate.update("update compose_job set deleted_at = ? where compose_job_id = ?", LocalDateTime.now(), photo.getId());

        assertCode(receiveEvent(export), 410, "EXPORT-002");

        assertThat(committedStatus(export)).isEqualTo("EXPIRED");
        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
    }

    @Test
    @DisplayName("행사 묶음: 유효하면 200 과 URL, 상태는 DONE 그대로이고 받은 기록이 감사에 커밋된다(무효 판정 경로와 대조)")
    void eventExportStillValidIsReceived() {
        ExportJob export = doneExport(ExportJob.pending(event.getWorkspaceId(), event.getId(), event.getPublicId(), owner.getId(), 1),
                LocalDateTime.now().plusHours(1));

        assertThat(data(receiveEvent(export), 200).path("url").asString()).isEqualTo("https://s3/zip");

        assertThat(committedStatus(export)).isEqualTo("DONE");
        assertThat(audits("EXPORT_DOWNLOADED", export)).isEqualTo(1);
        then(s3Deleter).should(never()).deleteAfterCommit(List.of(export.getS3Key()));
    }

    @Test
    @DisplayName("여러 행사 묶음(공간): 기한이 지난 묶음을 받으면 410 EXPORT-002, 그 뒤에도 EXPIRED 가 남고 객체 삭제를 예약했다")
    void multiExportPastDeadlineStaysExpired() {
        ExportJob export = doneExport(ExportJob.pendingMulti(ExportScope.WORKSPACE, org.id(), org.workspaceId(), null, owner.getId(), 1),
                LocalDateTime.now().minusMinutes(1));

        assertCode(receiveWorkspace(export), 410, "EXPORT-002");

        assertThat(committedStatus(export)).isEqualTo("EXPIRED");
        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
        assertCode(receiveWorkspace(export), 410, "EXPORT-002");
    }

    @Test
    @DisplayName("여러 행사 묶음(공간): 담긴 사진이 지워진 묶음을 받으면 410 EXPORT-002, 그 뒤에도 EXPIRED 가 남는다")
    void multiExportWithDeletedPhotoStaysExpired() {
        ExportJob export = doneExport(ExportJob.pendingMulti(ExportScope.WORKSPACE, org.id(), org.workspaceId(), null, owner.getId(), 1),
                LocalDateTime.now().plusHours(1));
        jdbcTemplate.update("update compose_job set deleted_at = ? where compose_job_id = ?", LocalDateTime.now(), photo.getId());

        assertCode(receiveWorkspace(export), 410, "EXPORT-002");

        assertThat(committedStatus(export)).isEqualTo("EXPIRED");
        then(s3Deleter).should().deleteAfterCommit(List.of(export.getS3Key()));
    }

    @Test
    @DisplayName("여러 행사 묶음(공간): 유효하면 200 과 URL, 상태는 DONE 그대로")
    void multiExportStillValidIsReceived() {
        ExportJob export = doneExport(ExportJob.pendingMulti(ExportScope.WORKSPACE, org.id(), org.workspaceId(), null, owner.getId(), 1),
                LocalDateTime.now().plusHours(1));

        assertThat(data(receiveWorkspace(export), 200).path("url").asString()).isEqualTo("https://s3/zip");

        assertThat(committedStatus(export)).isEqualTo("DONE");
        then(s3Deleter).should(never()).deleteAfterCommit(List.of(export.getS3Key()));
    }

    // ── helpers ──────────────────────────────

    // 사진 한 장을 담아 다 만든(DONE) 묶음을 커밋해 둔다 — 작업자를 거치지 않는다(접수 이벤트를 내지 않아 비동기 압축이 끼어들지 않는다)
    private ExportJob doneExport(ExportJob pending, LocalDateTime expiresAt) {
        return transaction.execute(status -> {
            ExportJob saved = exportJobRepository.save(pending);
            itemRepository.save(new ExportJobItem(saved.getId(), photo.getId(), 0));
            LocalDateTime now = LocalDateTime.now();
            assertThat(exportJobRepository.claim(saved.getId(), now)).isEqualTo(1);
            assertThat(exportJobRepository.complete(saved.getId(), 10L, expiresAt, now)).isEqualTo(1);
            return saved;
        });
    }

    private MvcTestResult receiveEvent(ExportJob export) {
        return post("/api/auth/events/" + event.getPublicId() + "/exports/" + export.getPublicId() + "/download");
    }

    private MvcTestResult receiveWorkspace(ExportJob export) {
        return post("/api/auth/workspaces/" + org.workspaceId() + "/exports/" + export.getPublicId() + "/download");
    }

    private MvcTestResult post(String uri) {
        return mvc.post().uri(uri).header(HttpHeaders.AUTHORIZATION, AccessCookies.bearer(jwtTokenService, owner)).exchange();
    }

    // 요청의 트랜잭션이 끝난 뒤 다른 연결로 읽은 값 — 커밋된 것만 보인다
    private String committedStatus(ExportJob export) {
        return jdbcTemplate.queryForObject("select status from export_job where export_job_id = ?", String.class, export.getId());
    }

    private int audits(String action, ExportJob export) {
        return jdbcTemplate.queryForObject("select count(*) from audit_log where action = ? and target_id = ?", Integer.class,
                action, export.getPublicId());
    }
}
