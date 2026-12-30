package com.harucut.booth.service;

import com.harucut.asset.service.AssetService;
import com.harucut.audit.service.AuditLogService;
import com.harucut.booth.dto.BoothDtos;
import com.harucut.booth.entity.BoothDevice;
import com.harucut.booth.entity.BoothPairing;
import com.harucut.booth.enums.BoothDeviceStatus;
import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.booth.repository.BoothDeviceRepository;
import com.harucut.booth.repository.BoothPairingRepository;
import com.harucut.booth.security.BoothPrincipal;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.config.RateLimiter;
import com.harucut.event.dto.PublicEventResponse;
import com.harucut.event.entity.Event;
import com.harucut.event.exception.EventErrorCode;
import com.harucut.event.repository.EventRepository;
import com.harucut.event.service.PublicEventService;
import com.harucut.media.entity.ComposeJob;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.media.repository.ComposeJobRepository;
import com.harucut.participant.config.ParticipationProperties;
import com.harucut.participant.entity.CaptureRun;
import com.harucut.participant.enums.CaptureRunStatus;
import com.harucut.participant.repository.CaptureRunRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.participant.service.ParticipantService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/*
 * 연결 코드 교환·회차 조회·닫기의 갈래 — 겹친 요청(이미 소비된 코드, 이미 잠긴 거래)처럼 통합 시험이 만들기 어려운 순간을 저장소 목으로 고정한다.
 * 큰 흐름은 BoothFlowIntegrationTest.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("BoothService — 연결 코드 교환·회차의 갈래")
class BoothServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 12, 0);
    private static final long DEVICE_ID = 7L;
    private static final long PAIRING_ID = 70L;
    private static final long EVENT_ID = 3L;

    @Mock private BoothDeviceRepository deviceRepository;
    @Mock private BoothPairingRepository pairingRepository;
    @Mock private EventRepository eventRepository;
    @Mock private CaptureRunRepository captureRunRepository;
    @Mock private ComposeJobRepository composeJobRepository;
    @Mock private ParticipantSessionRepository sessionRepository;
    @Mock private ParticipantService participantService;
    @Mock private AssetService assetService;
    @Mock private PublicEventService publicEventService;
    @Mock private RateLimiter rateLimiter;
    @Mock private AuditLogService auditLogService;
    @Mock private Event event;

    private final ParticipationProperties properties = new ParticipationProperties(Duration.ofHours(12), Duration.ofMinutes(30),
            Duration.ofMinutes(30), 30, Duration.ofMinutes(10), 5, 20, true, 10, 60, 16);
    private final BoothPrincipal principal = new BoothPrincipal(DEVICE_ID, "DevicePublic", EVENT_ID);
    private BoothService service;
    private BoothDevice device;

    @BeforeEach
    void setUp() {
        service = new BoothService(deviceRepository, pairingRepository, eventRepository, captureRunRepository, composeJobRepository,
                sessionRepository, participantService, assetService, publicEventService, rateLimiter, auditLogService, properties,
                Clock.fixed(NOW.atZone(ZONE).toInstant(), ZONE));
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        device = BoothDevice.pending(1L, EVENT_ID, "입구 부스");
        ReflectionTestUtils.setField(device, "id", DEVICE_ID);
        given(deviceRepository.findById(DEVICE_ID)).willReturn(Optional.of(device));
        given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
        given(event.getPublicId()).willReturn("EventPublic1");
        given(event.getWorkspaceId()).willReturn(1L);
        given(event.getId()).willReturn(EVENT_ID);
    }

    // ── 연결 코드 교환 ──────────────────────

    @Test
    @DisplayName("빈도 제한: IP 상한(분당 30)이나 서비스 전체 상한(그 10배)에 걸리면 429 — 거래를 읽지도 않는다")
    void rateLimits() {
        given(rateLimiter.tryAcquire("booth-pairing", "1.1.1.1", 30, Duration.ofMinutes(1))).willReturn(false);
        assertCode(() -> service.redeem("ABCD-2345", "1.1.1.1"), GlobalErrorCode.TOO_MANY_REQUESTS);
        then(rateLimiter).should(never()).tryAcquire(eq("booth-pairing-all"), anyString(), anyInt(), any());

        given(rateLimiter.tryAcquire("booth-pairing", "1.1.1.1", 30, Duration.ofMinutes(1))).willReturn(true);
        given(rateLimiter.tryAcquire("booth-pairing-all", "all", 300, Duration.ofMinutes(1))).willReturn(false);
        assertCode(() -> service.redeem("ABCD-2345", "1.1.1.1"), GlobalErrorCode.TOO_MANY_REQUESTS);
        then(pairingRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("코드 모양: 공백·하이픈·소문자는 정리해서 받고, 8자가 아니거나 쓰지 않는 글자(0·1·8·9·기호)가 있으면 BOOTH-001 — 거래를 읽지 않는다")
    void codeShape() {
        for (String bad : new String[]{"ABCD-234", "ABCD-23456", "", "ABCD-2340", "ABCD-2341", "ABCD-234!", "가나다라-마바사아"}) {
            assertCode(() -> service.redeem(bad, "ip"), BoothErrorCode.PAIRING_CODE_INVALID);
        }
        then(pairingRepository).shouldHaveNoInteractions();

        openPairing("ABCD", "2345");
        given(pairingRepository.redeem(PAIRING_ID)).willReturn(1);
        BoothDtos.RedeemResponse response = service.redeem(" abcd - 2345 ", "ip");

        assertThat(response.deviceId()).isEqualTo(device.getPublicId());
        assertThat(response.eventId()).isEqualTo("EventPublic1");
        assertThat(device.getStatus()).isEqualTo(BoothDeviceStatus.ACTIVE);
        assertThat(device.getLastSeenAt()).isEqualTo(NOW);
        // 돌려준 토큰의 해시만 기기에 남는다
        assertThat(ReflectionTestUtils.getField(device, "tokenHash")).isEqualTo(OpaqueTokens.hash(response.boothToken()));
        then(auditLogService).should().record(null, 1L, EVENT_ID, "BOOTH_PAIRED", "BOOTH_DEVICE", String.valueOf(DEVICE_ID), null);
    }

    @Test
    @DisplayName("열린 거래가 없으면 BOOTH-001, 실패 한도로 잠긴 거래가 남아 있으면 BOOTH-002 — 만료된 거래는 후보에서 빠진다")
    void noOpenPairing() {
        given(pairingRepository.findAllByLookupOrderByIdDesc("ABCD")).willReturn(List.of());
        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.PAIRING_CODE_INVALID);

        BoothPairing locked = pairing("ABCD", "2345", NOW.plusMinutes(5));
        ReflectionTestUtils.setField(locked, "failedAttempts", 5);
        locked.close();
        given(pairingRepository.findAllByLookupOrderByIdDesc("ABCD")).willReturn(List.of(locked));
        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.PAIRING_LOCKED);

        // 만료 시각과 같은 순간부터는 후보가 아니다 — 잠긴 거래였어도 그냥 틀린 코드다
        BoothPairing expiredLocked = pairing("ABCD", "2345", NOW);
        ReflectionTestUtils.setField(expiredLocked, "failedAttempts", 5);
        expiredLocked.close();
        given(pairingRepository.findAllByLookupOrderByIdDesc("ABCD")).willReturn(List.of(expiredLocked, pairing("ABCD", "2345", NOW)));
        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.PAIRING_CODE_INVALID);
        then(pairingRepository).should(never()).redeem(anyLong());
        then(pairingRepository).should(never()).fail(anyLong(), anyInt());
    }

    @Test
    @DisplayName("틀린 비밀: 행에서 1회 세고 BOOTH-001 — 이 오답으로 한도에 닿아 잠겼으면 BOOTH-002 와 감사 기록 하나")
    void wrongSecret() {
        BoothPairing pairing = openPairing("ABCD", "2345");
        given(pairingRepository.fail(PAIRING_ID, 5)).willReturn(1);
        given(pairingRepository.lockById(PAIRING_ID)).willReturn(Optional.of(pairing));

        assertCode(() -> service.redeem("ABCD7777", "ip"), BoothErrorCode.PAIRING_CODE_INVALID);
        then(auditLogService).shouldHaveNoInteractions();

        BoothPairing nowLocked = pairing("ABCD", "2345", NOW.plusMinutes(5));
        ReflectionTestUtils.setField(nowLocked, "failedAttempts", 5);
        nowLocked.close();
        given(pairingRepository.lockById(PAIRING_ID)).willReturn(Optional.of(nowLocked));
        assertCode(() -> service.redeem("ABCD7777", "ip"), BoothErrorCode.PAIRING_LOCKED);
        then(auditLogService).should().record(null, 1L, EVENT_ID, "BOOTH_PAIRING_LOCKED", "BOOTH_DEVICE", String.valueOf(DEVICE_ID), null);
        then(pairingRepository).should(never()).redeem(anyLong());
    }

    @Test
    @DisplayName("틀린 비밀이 겹쳤다: 다른 요청이 먼저 거래를 잠갔으면(내 오답은 세지지 않았다) BOOTH-002 지만 감사는 다시 남기지 않는다 — 거래가 사라졌으면 BOOTH-001")
    void wrongSecretAfterAnotherRequestLocked() {
        openPairing("ABCD", "2345");
        BoothPairing lockedByOther = pairing("ABCD", "2345", NOW.plusMinutes(5));
        ReflectionTestUtils.setField(lockedByOther, "failedAttempts", 5);
        lockedByOther.close();
        given(pairingRepository.fail(PAIRING_ID, 5)).willReturn(0);
        given(pairingRepository.lockById(PAIRING_ID)).willReturn(Optional.of(lockedByOther));

        assertCode(() -> service.redeem("ABCD7777", "ip"), BoothErrorCode.PAIRING_LOCKED);
        then(auditLogService).shouldHaveNoInteractions();

        given(pairingRepository.lockById(PAIRING_ID)).willReturn(Optional.empty());
        assertCode(() -> service.redeem("ABCD7777", "ip"), BoothErrorCode.PAIRING_CODE_INVALID);
        then(auditLogService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("같은 코드가 동시에 두 번: 먼저 소비한 쪽만 연결되고 진 쪽은 BOOTH-001 — 기기 토큰을 바꾸지 않는다")
    void concurrentRedeemLoses() {
        openPairing("ABCD", "2345");
        given(pairingRepository.redeem(PAIRING_ID)).willReturn(0);

        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.PAIRING_CODE_INVALID);

        assertThat(device.getStatus()).isEqualTo(BoothDeviceStatus.PENDING_PAIRING);
        assertThat(ReflectionTestUtils.getField(device, "tokenHash")).isNull();
        then(auditLogService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("코드는 맞지만 기기가 회수됐거나 없으면 403 BOOTH-003 — 토큰을 내주지 않는다")
    void revokedOrMissingDevice() {
        openPairing("ABCD", "2345");
        given(pairingRepository.redeem(PAIRING_ID)).willReturn(1);
        device.revoke();
        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.DEVICE_UNAVAILABLE);
        assertThat(ReflectionTestUtils.getField(device, "tokenHash")).isNull();

        given(deviceRepository.findById(DEVICE_ID)).willReturn(Optional.empty());
        assertCode(() -> service.redeem("ABCD2345", "ip"), BoothErrorCode.DEVICE_UNAVAILABLE);
    }

    // ── 기기 화면 ──────────────────────

    @Test
    @DisplayName("me: 마지막 접속 시각을 남기고 행사 참가 정보를 싣는다 — 게시 전·보관 종료(404)면 event 없이 답하고, 다른 오류는 그대로 올린다")
    void me() {
        PublicEventResponse view = mock(PublicEventResponse.class);
        given(publicEventService.view(event)).willReturn(view);
        BoothDtos.MeResponse response = service.me(principal);
        assertThat(response.event()).isSameAs(view);
        assertThat(response.deviceId()).isEqualTo(device.getPublicId());
        assertThat(response.name()).isEqualTo("입구 부스");
        assertThat(device.getLastSeenAt()).isEqualTo(NOW);

        given(publicEventService.view(event)).willThrow(new BusinessException(GlobalErrorCode.NOT_FOUND));
        assertThat(service.me(principal).event()).isNull();

        org.mockito.BDDMockito.willThrow(new BusinessException(EventErrorCode.PARTICIPATION_SUSPENDED)).given(publicEventService).view(event);
        assertCode(() -> service.me(principal), EventErrorCode.PARTICIPATION_SUSPENDED);
    }

    @Test
    @DisplayName("회수됐거나 없는 기기는 me·다음 손님 모두 403 BOOTH-003, 행사가 사라진 기기의 다음 손님도 BOOTH-003")
    void unavailableDevice() {
        given(eventRepository.findById(EVENT_ID)).willReturn(Optional.empty());
        assertCode(() -> service.nextParticipant(principal), BoothErrorCode.DEVICE_UNAVAILABLE);

        device.revoke();
        assertCode(() -> service.me(principal), BoothErrorCode.DEVICE_UNAVAILABLE);
        assertCode(() -> service.nextParticipant(principal), BoothErrorCode.DEVICE_UNAVAILABLE);
        given(deviceRepository.findById(DEVICE_ID)).willReturn(Optional.empty());
        assertCode(() -> service.me(principal), BoothErrorCode.DEVICE_UNAVAILABLE);
        then(participantService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("다음 손님: 이 기기·행사로 참가자 세션을 만든다")
    void nextParticipant() {
        service.nextParticipant(principal);
        then(participantService).should().createBoothSession(event, DEVICE_ID);
    }

    @Test
    @DisplayName("current: 보낸 version 이 서버 stateVersion 과 같을 때만 작업을 싣는다(없거나 다르면 회차만) — 만료된 회차·회차 없음은 null")
    void current() {
        CaptureRun run = run(NOW.plusMinutes(1));
        given(captureRunRepository.findByActiveBoothDeviceId(DEVICE_ID)).willReturn(Optional.of(run));
        ComposeJob job = mock(ComposeJob.class);
        given(job.getId()).willReturn(55L);
        given(job.getStatus()).willReturn(ComposeStatus.DONE);
        given(composeJobRepository.findFirstByCaptureRunIdOrderByIdDesc(900L)).willReturn(Optional.of(job));

        BoothDtos.RunView matching = service.current(principal, run.getStateVersion());
        assertThat(matching.job()).isEqualTo(new BoothDtos.RunView.Job(55L, ComposeStatus.DONE));
        assertThat(matching.captureRunId()).isEqualTo(run.getPublicId());
        assertThat(matching.status()).isEqualTo(CaptureRunStatus.ACTIVE);
        assertThat(service.current(principal, run.getStateVersion() + 1).job()).isNull();
        assertThat(service.current(principal, null).job()).isNull();
        // 아직 접수한 작업이 없으면 version 이 맞아도 job 이 없다
        given(composeJobRepository.findFirstByCaptureRunIdOrderByIdDesc(900L)).willReturn(Optional.empty());
        assertThat(service.current(principal, run.getStateVersion()).job()).isNull();

        given(captureRunRepository.findByActiveBoothDeviceId(DEVICE_ID)).willReturn(Optional.of(run(NOW)));
        assertThat(service.current(principal, 0)).isNull();
        given(captureRunRepository.findByActiveBoothDeviceId(DEVICE_ID)).willReturn(Optional.empty());
        assertThat(service.current(principal, 0)).isNull();
    }

    @Test
    @DisplayName("close: 회차를 닫고 손님 세션을 회수하고 묶이지 않은 입력을 치운다 — 이미 닫힌 회차는 닫은 시각을 덮지 않고 같은 정리만 한다")
    void close() {
        CaptureRun run = run(NOW.plusMinutes(1));
        given(captureRunRepository.findByPublicId(run.getPublicId())).willReturn(Optional.of(run));

        BoothDtos.RunView closed = service.close(principal, run.getPublicId(), run.getStateVersion());
        assertThat(closed.status()).isEqualTo(CaptureRunStatus.CLOSED);
        assertThat(closed.job()).isNull();
        assertThat(run.getClosedAt()).isEqualTo(NOW);
        then(sessionRepository).should().revokeAllByParticipantId(11L);
        then(assetService).should().discardUnboundInputs(900L);

        ReflectionTestUtils.setField(run, "closedAt", NOW.minusMinutes(9));
        service.close(principal, run.getPublicId(), run.getStateVersion());
        assertThat(run.getClosedAt()).isEqualTo(NOW.minusMinutes(9));
        then(sessionRepository).should(org.mockito.Mockito.times(2)).revokeAllByParticipantId(11L);
        then(composeJobRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("close: 다른 기기의 회차·없는 회차는 404, stateVersion 이 다르면 409 BOOTH-005 — 아무것도 정리하지 않는다")
    void closeRejections() {
        CaptureRun run = run(NOW.plusMinutes(1));
        given(captureRunRepository.findByPublicId(run.getPublicId())).willReturn(Optional.of(run));

        assertCode(() -> service.close(principal, run.getPublicId(), run.getStateVersion() + 1), BoothErrorCode.STATE_VERSION_CONFLICT);
        assertCode(() -> service.close(new BoothPrincipal(8L, "Other", EVENT_ID), run.getPublicId(), run.getStateVersion()), GlobalErrorCode.NOT_FOUND);
        assertCode(() -> service.close(principal, "NoSuchRun", 0), GlobalErrorCode.NOT_FOUND);
        assertThat(run.getStatus()).isEqualTo(CaptureRunStatus.ACTIVE);
        then(sessionRepository).shouldHaveNoInteractions();
        then(assetService).shouldHaveNoInteractions();
    }

    // ── helpers ──────────────────────────────

    private BoothPairing openPairing(String lookup, String secret) {
        BoothPairing pairing = pairing(lookup, secret, NOW.plusMinutes(5));
        given(pairingRepository.findAllByLookupOrderByIdDesc(lookup)).willReturn(List.of(pairing));
        return pairing;
    }

    private static BoothPairing pairing(String lookup, String secret, LocalDateTime expiresAt) {
        BoothPairing pairing = new BoothPairing(DEVICE_ID, lookup, OpaqueTokens.hash(secret), expiresAt);
        ReflectionTestUtils.setField(pairing, "id", PAIRING_ID);
        return pairing;
    }

    private static CaptureRun run(LocalDateTime expiresAt) {
        CaptureRun run = CaptureRun.start(11L, EVENT_ID, 5L, DEVICE_ID, expiresAt);
        ReflectionTestUtils.setField(run, "id", 900L);
        return run;
    }
}
