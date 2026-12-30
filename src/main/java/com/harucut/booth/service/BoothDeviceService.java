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
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.entitlement.entity.Entitlement;
import com.harucut.entitlement.service.EntitlementService;
import com.harucut.event.entity.Event;
import com.harucut.event.service.EventService;
import com.harucut.participant.config.ParticipationProperties;
import com.harucut.participant.repository.CaptureRunRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import com.harucut.common.utils.Times;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 운영자의 부스 기기 관리 (ADR-0007 §4) — 등록·연결 코드 발급·회수. 권한은 행사 공간의 OWNER·ADMIN.
 *
 * <p>연결 코드는 base32 8자 {@code XXXX-XXXX}. 앞 4자는 거래를 찾는 lookup(비밀 아님), 뒤 4자가 비밀이다.
 * 열린 거래끼리는 lookup 이 겹치지 않게 발급하고, 비밀은 해시로만 남긴다.
 */
@Slf4j
@Service
@Transactional
@RequiredArgsConstructor
public class BoothDeviceService {

    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int LOOKUP_ATTEMPTS = 20;
    // 교착으로 롤백된 기기 생성을 다시 하는 횟수(처음 포함)
    private static final int DEADLOCK_ATTEMPTS = 3;

    private final BoothDeviceRepository deviceRepository;
    private final BoothPairingRepository pairingRepository;
    private final CaptureRunRepository captureRunRepository;
    private final ParticipantSessionRepository sessionRepository;
    private final EventService eventService;
    private final EntitlementService entitlementService;
    private final WorkspaceRepository workspaceRepository;
    private final AssetService assetService;
    private final AuditLogService auditLogService;
    private final UserRepository userRepository;
    private final ParticipationProperties properties;
    private final Clock clock;
    private final PlatformTransactionManager transactionManager;

    /**
     * 기기 수 상한은 공간 잠금 뒤 기기 행을 잠금 읽기로 센다. 다른 공간의 두 행사가 동시에 기기를 만들면 그 읽기가
     * idx_booth_device_event_id 의 같은 빈 구간에 gap lock 을 함께 잡고 서로의 insert 를 기다려 교착될 수 있다 —
     * MySQL 이 한쪽을 롤백하면 트랜잭션 전체를 다시 한다(데이터는 그대로, 사용자에게는 보이지 않는다).
     * 시도마다 새 트랜잭션이어야 다시 할 수 있으므로 여기서는 트랜잭션을 열지 않는다(바깥 트랜잭션이 있으면 그 안에서 한 번)
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public BoothDtos.DeviceResponse create(String userPublicId, String eventPublicId, String name) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        for (int attempt = 1; ; attempt++) {
            try {
                return transaction.execute(status -> createOnce(userPublicId, eventPublicId, name));
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= DEADLOCK_ATTEMPTS) {
                    throw e;
                }
                log.info("[부스] 기기 생성 교착 — 다시 시도 {}/{}", attempt + 1, DEADLOCK_ATTEMPTS);
            }
        }
    }

    private BoothDtos.DeviceResponse createOnce(String userPublicId, String eventPublicId, String name) {
        Event event = eventService.requireOperable(userPublicId, eventPublicId);
        // 적용 이용권의 부스 수가 설정값을 대신한다(ADR-0008 §6-2)
        int limit = entitlementService.applicable(event).map(Entitlement::getMaxBoothDevices)
                .filter(Objects::nonNull).orElse(properties.maxBoothDevicesPerEvent());
        // 동시에 두 대를 만들어도 상한을 넘지 않게 공간 행을 잠근 뒤 잠금 읽기로 센다
        workspaceRepository.lockById(event.getWorkspaceId());
        if (deviceRepository.lockUnrevokedIds(event.getId()).size() >= limit) {
            throw new BusinessException(BoothErrorCode.DEVICE_LIMIT);
        }
        BoothDevice device = deviceRepository.save(BoothDevice.pending(event.getWorkspaceId(), event.getId(), name.strip()));
        audit(userPublicId, device, "BOOTH_DEVICE_CREATED");
        return withNewCode(device);
    }

    @Transactional(readOnly = true)
    public List<BoothDtos.DeviceResponse> list(String userPublicId, String eventPublicId) {
        Event event = eventService.requireOperable(userPublicId, eventPublicId);
        return deviceRepository.findAllByEventIdOrderByIdAsc(event.getId()).stream()
                .map(device -> BoothDtos.DeviceResponse.of(device, null, null, Times.offset(device.getLastSeenAt(), clock)))
                .toList();
    }

    /** 연결 코드 재발급 — 이전 코드는 닫힌다. 이미 연결된 기기의 토큰은 새 코드가 교환될 때 무효가 된다(기기 교체) */
    public BoothDtos.DeviceResponse reissueCode(String userPublicId, String devicePublicId) {
        BoothDevice device = operableDevice(userPublicId, devicePublicId);
        if (device.isRevoked()) {
            throw new BusinessException(BoothErrorCode.DEVICE_UNAVAILABLE);
        }
        audit(userPublicId, device, "BOOTH_CODE_REISSUED");
        return withNewCode(device);
    }

    /** 회수 — 토큰 무효, 열린 코드 닫기, 진행 중 회차 종료(합성에 묶이지 않은 입력은 지운다), 그 기기로 만든 참가자 세션 회수 */
    public BoothDtos.DeviceResponse revoke(String userPublicId, String devicePublicId) {
        BoothDevice device = operableDevice(userPublicId, devicePublicId);
        LocalDateTime now = LocalDateTime.now(clock);
        device.revoke();
        pairingRepository.findAllByBoothDeviceIdAndStatus(device.getId(), PairingStatus.OPEN).forEach(BoothPairing::close);
        captureRunRepository.findByActiveBoothDeviceId(device.getId()).ifPresent(run -> {
            run.close(now);
            assetService.discardUnboundInputs(run.getId());
        });
        sessionRepository.revokeAllByBoothDeviceId(device.getId());
        audit(userPublicId, device, "BOOTH_DEVICE_REVOKED");
        return BoothDtos.DeviceResponse.of(device, null, null, Times.offset(device.getLastSeenAt(), clock));
    }

    private void audit(String userPublicId, BoothDevice device, String action) {
        Long actorId = userRepository.findByPublicId(userPublicId).map(User::getId).orElse(null);
        auditLogService.record(actorId, device.getWorkspaceId(), device.getEventId(), action, "BOOTH_DEVICE",
                device.getPublicId(), null);
    }

    private BoothDevice operableDevice(String userPublicId, String devicePublicId) {
        BoothDevice device = deviceRepository.findByPublicId(devicePublicId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
        eventService.requireOperable(userPublicId, device.getEventId());
        return device;
    }

    private BoothDtos.DeviceResponse withNewCode(BoothDevice device) {
        pairingRepository.findAllByBoothDeviceIdAndStatus(device.getId(), PairingStatus.OPEN).forEach(BoothPairing::close);
        String lookup = freeLookup();
        String secret = random(4);
        LocalDateTime expiresAt = LocalDateTime.now(clock).plus(properties.pairingCodeTtl());
        pairingRepository.save(new BoothPairing(device.getId(), lookup, OpaqueTokens.hash(secret), expiresAt));
        return BoothDtos.DeviceResponse.of(device, lookup + "-" + secret, Times.offset(expiresAt, clock), Times.offset(device.getLastSeenAt(), clock));
    }

    // 열린 거래와 겹치지 않는 lookup. 32^4 ≈ 100만 칸에 열린 거래는 많아야 수백이라 거의 첫 시도에 끝난다
    private String freeLookup() {
        for (int i = 0; i < LOOKUP_ATTEMPTS; i++) {
            String lookup = random(4);
            if (!pairingRepository.existsByLookupAndStatus(lookup, PairingStatus.OPEN)) {
                return lookup;
            }
        }
        throw new IllegalStateException("연결 코드 lookup 을 고르지 못했다");
    }

    private static String random(int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return value.toString();
    }
}
