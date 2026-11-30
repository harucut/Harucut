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
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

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

    public void unlink(NaverUnlinkRequest request) {
        String providerId = decryptor.verifyAndDecrypt(request);
        if (stale(request.timestamp())) {
            // 실패로 답하면 네이버가 다시 보낸다. 받았다고만 답하고 손대지 않는다.
            log.info("[naver-unlink] 오래된 통보라 처리하지 않는다. timestamp={}", request.timestamp());
            return;
        }

        User user = userRepository.findByProviderAndProviderId(Provider.NAVER, providerId)
                .orElseThrow(() -> new BusinessException(GlobalErrorCode.NOT_FOUND));

        userExitService.requestExit(user.getPublicId());
    }

    private boolean stale(String timestamp) {
        try {
            Instant sent = Instant.ofEpochSecond(Long.parseLong(timestamp.trim()));
            return sent.isBefore(clock.instant().minus(MAX_AGE));
        } catch (NumberFormatException e) {
            return true;
        }
    }
}
