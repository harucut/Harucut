package com.harucut.booth.service;

import com.harucut.asset.service.AssetService;
import com.harucut.audit.service.AuditLogService;
import com.harucut.booth.dto.BoothDtos;
import com.harucut.booth.entity.BoothDevice;
import com.harucut.booth.entity.BoothPairing;
import com.harucut.booth.enums.PairingStatus;
import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.booth.repository.BoothDeviceRepository;
import com.harucut.booth.repository.BoothPairingRepository;
import com.harucut.entitlement.entity.Entitlement;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.event.entity.Event;
import com.harucut.event.service.EventService;
import com.harucut.participant.config.ParticipationProperties;
import com.harucut.participant.entity.CaptureRun;
import com.harucut.participant.repository.CaptureRunRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/*
 * 기기 등록의 갈래 — 교착 재시도·기기 수 상한·연결 코드 lookup 고르기. 통합 시험(H2)에서는 교착과 lookup 충돌이 나지 않아 저장소 목으로 고정한다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("BoothDeviceService — 기기 등록의 갈래")
class BoothDeviceServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 12, 0);

    @Mock private BoothDeviceRepository deviceRepository;
    @Mock private BoothPairingRepository pairingRepository;
    @Mock private CaptureRunRepository captureRunRepository;
    @Mock private ParticipantSessionRepository sessionRepository;
    @Mock private EventService eventService;
    @Mock private EntitlementService entitlementService;
    @Mock private WorkspaceRepository workspaceRepository;
    @Mock private AssetService assetService;
    @Mock private AuditLogService auditLogService;
    @Mock private UserRepository userRepository;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private Event event;

    private final ParticipationProperties properties = new ParticipationProperties(Duration.ofHours(12), Duration.ofMinutes(30),
            Duration.ofMinutes(30), 30, 1000, Duration.ofMinutes(10), 5, 2, true, 10, 60, 16);
    private BoothDeviceService service;

    @BeforeEach
    void setUp() {
        service = new BoothDeviceService(deviceRepository, pairingRepository, captureRunRepository, sessionRepository, eventService,
                entitlementService, workspaceRepository, assetService, auditLogService, userRepository, properties,
                Clock.fixed(NOW.atZone(ZONE).toInstant(), ZONE), transactionManager);
        given(event.getId()).willReturn(3L);
        given(event.getWorkspaceId()).willReturn(1L);
        given(eventService.requireOperable("user", "event")).willReturn(event);
        given(entitlementService.applicable(event)).willReturn(Optional.empty());
        given(deviceRepository.lockUnrevokedIds(3L)).willReturn(List.of());
        given(deviceRepository.save(any())).willAnswer(invocation -> invocation.getArgument(0));
        given(pairingRepository.findAllByBoothDeviceIdAndStatus(any(), any())).willReturn(List.of());
    }

    @Test
    @DisplayName("등록: 공간 행을 잠근 뒤 기기를 세고, 이름의 앞뒤 공백을 떼어 저장하며, 10분짜리 연결 코드(XXXX-XXXX)의 비밀은 해시로만 남긴다")
    void create() {
        BoothDtos.DeviceResponse response = service.create("user", "event", "  입구 부스 ");

        assertThat(response.name()).isEqualTo("입구 부스");
        assertThat(response.pairingCode()).matches("[A-Z2-7]{4}-[A-Z2-7]{4}");
        assertThat(response.pairingExpiresAt().toLocalDateTime()).isEqualTo(NOW.plusMinutes(10));
        var inOrder = org.mockito.Mockito.inOrder(workspaceRepository, deviceRepository);
        inOrder.verify(workspaceRepository).lockById(1L);
        inOrder.verify(deviceRepository).lockUnrevokedIds(3L);
        inOrder.verify(deviceRepository).save(any());
        ArgumentCaptor<BoothPairing> pairing = ArgumentCaptor.forClass(BoothPairing.class);
        then(pairingRepository).should().save(pairing.capture());
        String[] code = response.pairingCode().split("-");
        assertThat(pairing.getValue().getLookup()).isEqualTo(code[0]);
        assertThat(pairing.getValue().getSecretHash()).isEqualTo(com.harucut.common.utils.OpaqueTokens.hash(code[1])).doesNotContain(code[1]);
        assertThat(pairing.getValue().getExpiresAt()).isEqualTo(NOW.plusMinutes(10));
        then(auditLogService).should().record(null, 1L, 3L, "BOOTH_DEVICE_CREATED", "BOOTH_DEVICE", response.deviceId(), null);
    }

    @Test
    @DisplayName("기기 수 상한: 이용권에 부스 수가 있으면 그 값, 없으면(이용권이 없거나 값이 비었으면) 설정값 — 상한에 닿으면 403 BOOTH-006 이고 저장하지 않는다")
    void deviceLimit() {
        // 설정값 2: 1대까지는 되고 2대면 막힌다
        given(deviceRepository.lockUnrevokedIds(3L)).willReturn(List.of(1L));
        assertThat(service.create("user", "event", "둘째")).isNotNull();
        given(deviceRepository.lockUnrevokedIds(3L)).willReturn(List.of(1L, 2L));
        assertCode(() -> service.create("user", "event", "셋째"), BoothErrorCode.DEVICE_LIMIT);

        // 이용권의 부스 수 3 이 설정값을 대신한다
        Entitlement entitlement = mock(Entitlement.class);
        given(entitlement.getMaxBoothDevices()).willReturn(3);
        given(entitlementService.applicable(event)).willReturn(Optional.of(entitlement));
        assertThat(service.create("user", "event", "셋째")).isNotNull();
        given(deviceRepository.lockUnrevokedIds(3L)).willReturn(List.of(1L, 2L, 3L));
        assertCode(() -> service.create("user", "event", "넷째"), BoothErrorCode.DEVICE_LIMIT);

        // 이용권에 부스 수가 없으면 다시 설정값
        given(entitlement.getMaxBoothDevices()).willReturn(null);
        given(deviceRepository.lockUnrevokedIds(3L)).willReturn(List.of(1L, 2L));
        assertCode(() -> service.create("user", "event", "셋째"), BoothErrorCode.DEVICE_LIMIT);
        then(deviceRepository).should(times(2)).save(any());
    }

    @Test
    @DisplayName("회수: 진행 중이던 회차를 닫고, 합성에 묶이지 않은 그 회차의 입력을 지운다 — 진행 중인 회차가 없으면 지울 것도 없다")
    void revokeDiscardsUnboundInputs() {
        BoothDevice device = BoothDevice.pending(1L, 3L, "부스");
        ReflectionTestUtils.setField(device, "id", 9L);
        given(deviceRepository.findByPublicId(device.getPublicId())).willReturn(Optional.of(device));
        CaptureRun run = mock(CaptureRun.class);
        given(run.getId()).willReturn(77L);
        given(captureRunRepository.findByActiveBoothDeviceId(9L)).willReturn(Optional.of(run), Optional.empty());

        service.revoke("user", device.getPublicId());
        then(run).should().close(NOW);
        then(assetService).should().discardUnboundInputs(77L);

        service.revoke("user", device.getPublicId());
        then(assetService).shouldHaveNoMoreInteractions();
    }

    @Test
    @DisplayName("교착으로 롤백되면 트랜잭션 전체를 다시 한다(처음 포함 3번) — 세 번 다 지면 그 예외를 올린다")
    void retriesOnDeadlock() {
        given(workspaceRepository.lockById(1L))
                .willThrow(new CannotAcquireLockException("교착 1"))
                .willThrow(new CannotAcquireLockException("교착 2"))
                .willReturn(Optional.empty());

        assertThat(service.create("user", "event", "부스").pairingCode()).isNotBlank();
        then(workspaceRepository).should(times(3)).lockById(1L);
        // 시도마다 새 트랜잭션 — 진 시도는 롤백된다
        then(transactionManager).should(times(3)).getTransaction(any());
        then(transactionManager).should(times(2)).rollback(any());
        then(transactionManager).should(times(1)).commit(any());

        given(workspaceRepository.lockById(1L)).willThrow(new CannotAcquireLockException("계속 교착"));
        assertThatThrownBy(() -> service.create("user", "event", "부스")).isInstanceOf(CannotAcquireLockException.class);
        then(workspaceRepository).should(times(6)).lockById(1L);
        then(deviceRepository).should(times(1)).save(any());
    }

    @Test
    @DisplayName("연결 코드 lookup: 열린 거래와 겹치면 다시 뽑는다 — 20번 다 겹치면 코드를 내지 않고 실패한다")
    void lookupAvoidsOpenPairings() {
        given(pairingRepository.existsByLookupAndStatus(anyString(), any())).willReturn(true, true, false);
        BoothDtos.DeviceResponse response = service.create("user", "event", "부스");
        ArgumentCaptor<String> tried = ArgumentCaptor.forClass(String.class);
        then(pairingRepository).should(times(3)).existsByLookupAndStatus(tried.capture(), org.mockito.ArgumentMatchers.eq(PairingStatus.OPEN));
        assertThat(response.pairingCode()).startsWith(tried.getAllValues().get(2) + "-");

        given(pairingRepository.existsByLookupAndStatus(anyString(), any())).willReturn(true);
        assertThatThrownBy(() -> service.create("user", "event", "부스")).isInstanceOf(IllegalStateException.class);
        then(pairingRepository).should(times(23)).existsByLookupAndStatus(anyString(), any());
        then(pairingRepository).should(times(1)).save(any());
    }

    @Test
    @DisplayName("재발급: 열려 있던 이전 코드를 닫고 새 코드를 낸다")
    void reissueClosesOpenCodes() {
        BoothDevice device = BoothDevice.pending(1L, 3L, "입구");
        BoothPairing old = new BoothPairing(null, "ABCD", "hash", NOW.plusMinutes(3));
        given(deviceRepository.findByPublicId(device.getPublicId())).willReturn(Optional.of(device));
        given(pairingRepository.findAllByBoothDeviceIdAndStatus(any(), any())).willReturn(Collections.singletonList(old));

        BoothDtos.DeviceResponse response = service.reissueCode("user", device.getPublicId());

        assertThat(old.getStatus()).isEqualTo(PairingStatus.CLOSED);
        assertThat(response.pairingCode()).isNotBlank();
        then(eventService).should().requireOperable("user", 3L);
        then(deviceRepository).should(never()).save(any());
    }
}
