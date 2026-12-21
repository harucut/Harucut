package com.harucut.auth.oauth2.unlink;

import com.harucut.auth.dto.NaverUnlinkRequest;
import com.harucut.auth.service.UserExitService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.DateTimeException;

/**
 * 인바운드 unlink — 사용자가 네이버 쪽에서 연동을 끊으면 네이버가 웹훅으로 알려온다.
 * 통보를 놓치면 로그인 수단을 잃은 계정에 과금만 계속되므로, 받은 즉시 탈퇴 요청으로 전환한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NaverOAuth2UnlinkService {

    /**
     * 이보다 오래된 통보는 받기만 하고 처리하지 않는다(2026-11-30 보안 점검). 서명에 시각이 들어가지만 그 시각을 보지 않아서,
     * 늦게 온 중복 통보나 다시 보낸 옛 통보가 그사이 다시 연결·복구한 계정을 또 탈퇴로 돌렸다.
     */
    static final Duration MAX_AGE = Duration.ofHours(1);

    private final NaverUniqueIdDecryptor decryptor;
    private final UserRepository userRepository;
    private final UserExitService userExitService;
    private final Clock clock;
    private final StringRedisTemplate redisTemplate;

    private static final String SEEN_PREFIX = "naver-unlink:seen:";

    public void unlink(NaverUnlinkRequest request) {
        String providerId = decryptor.verifyAndDecrypt(request);
        if (stale(request.timestamp())) {
            // 실패로 답하면 네이버가 다시 보낸다. 받았다고만 답하고 손대지 않는다.
            log.info("[naver-unlink] 오래된 통보라 처리하지 않는다. timestamp={}", request.timestamp());
            return;
        }
        if (alreadyHandled(request.signature())) {
            log.info("[naver-unlink] 이미 처리한 통보라 받기만 한다.");
            return;
        }

        try {
            User user = userRepository.findByProviderAndProviderId(Provider.NAVER, providerId)
                    .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));
            userExitService.requestExit(user.getPublicId());
        } catch (RuntimeException e) {
            // 처리하지 못했으면 표식을 거둔다 — 남겨 두면 네이버가 다시 보낸 통보를 중복으로 보고 버린다(Codex 리뷰 #78)
            forget(request.signature());
            throw e;
        }
    }

    /** 시각보다 이만큼 앞선(미래) 통보도 받지 않는다 — 서버 시계 차이만 봐준다. */
    static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(5);
    /** 이보다 크면 밀리초다. 초 단위 epoch 는 서기 5000년대에야 이 값에 닿는다. */
    private static final long MILLIS_THRESHOLD = 100_000_000_000L;

    /**
     * 받아들이는 창(1시간) 안에 같은 서명 통보가 다시 오면 받기만 한다(Codex 리뷰 #78). 그사이 다시 연결·복구한 계정을 또
     * 탈퇴로 돌리지 않게. 서명은 시각까지 묶으므로 통보마다 다르다. Redis 가 죽으면 처음 받은 것으로 본다 — 해제 통보를 놓치는
     * 쪽이 더 나쁘다.
     */
    private boolean alreadyHandled(String signature) {
        try {
            Boolean first = redisTemplate.opsForValue()
                    .setIfAbsent(SEEN_PREFIX + signature, "1", MAX_AGE.plus(MAX_CLOCK_SKEW));
            return Boolean.FALSE.equals(first);
        } catch (RuntimeException e) {
            log.warn("[naver-unlink] 중복 확인 실패 — 처리한다", e);
            return false;
        }
    }

    private void forget(String signature) {
        try {
            redisTemplate.delete(SEEN_PREFIX + signature);
        } catch (RuntimeException e) {
            log.warn("[naver-unlink] 표식 지우기 실패 — 창이 지나면 사라진다", e);
        }
    }

    /*
     * 요청 DTO 는 밀리초라고 적었고, 예전 시험 값은 초 단위다 — 둘 다 받는다(Codex 리뷰 #78: 밀리초를 초로 읽으면 먼 미래가 돼
     * 옛 통보도 새것으로 보였다). 범위를 벗어나거나 숫자가 아니면 오래된 것과 같이 처리하지 않는다.
     */
    private boolean stale(String timestamp) {
        try {
            long value = Long.parseLong(timestamp.trim());
            Instant sent = value > MILLIS_THRESHOLD ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
            Instant now = clock.instant();
            return sent.isBefore(now.minus(MAX_AGE)) || sent.isAfter(now.plus(MAX_CLOCK_SKEW));
        } catch (NumberFormatException | DateTimeException e) {
            return true;
        }
    }
}
