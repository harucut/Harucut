package com.harucut.auth.oauth2.unlink;

import com.harucut.auth.dto.NaverUnlinkRequest;
import com.harucut.auth.service.UserExitService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.time.Duration;
import org.mockito.Answers;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
@DisplayName("NaverOAuth2UnlinkService")
class NaverOAuth2UnlinkServiceTest {

    private static final NaverUnlinkRequest REQUEST =
            new NaverUnlinkRequest("client-id", "encrypted", "1755450000", "signature");

    @Mock
    private NaverUniqueIdDecryptor decryptor;

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserExitService userExitService;

    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    private StringRedisTemplate redisTemplate;

    private NaverOAuth2UnlinkService service;

    @BeforeEach
    void setUp() {
        // 기본은 처음 보는 통보다
        lenient().when(redisTemplate.opsForValue().setIfAbsent(
                anyString(), anyString(),
                any(Duration.class))).thenReturn(true);
        service = new NaverOAuth2UnlinkService(decryptor, userRepository, userExitService, clockAt(1755450000L + 60), redisTemplate);
    }

    // 2026-11-30 보안 점검 — 늦게 온 중복·재전송 통보가 다시 연결한 계정을 또 탈퇴로 돌리던 일
    // Codex 리뷰 #78 — 밀리초를 초로 읽으면 먼 미래가 되어 옛 통보도 새것으로 보였다
    @Test
    @DisplayName("밀리초 시각도 읽는다 — 한 시간 지난 밀리초 통보와 먼 미래 시각은 처리하지 않고, 방금 것은 처리한다")
    void readsMillisecondTimestamps() {
        long now = 1755450000L;
        NaverUnlinkRequest oldMillis = new NaverUnlinkRequest("client-id", "encrypted", String.valueOf((now - 2 * 3600) * 1000), "signature");
        NaverUnlinkRequest future = new NaverUnlinkRequest("client-id", "encrypted", String.valueOf((now + 3600) * 1000), "signature");
        NaverUnlinkRequest freshMillis = new NaverUnlinkRequest("client-id", "encrypted", String.valueOf((now - 30) * 1000), "signature");
        given(decryptor.verifyAndDecrypt(any())).willReturn("naver-123");
        User user = UserFixtures.socialUser("naver@harucut.com", Provider.NAVER, "naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123")).willReturn(Optional.of(user));
        NaverOAuth2UnlinkService at = new NaverOAuth2UnlinkService(decryptor, userRepository, userExitService, clockAt(now), redisTemplate);

        at.unlink(oldMillis);
        at.unlink(future);
        then(userExitService).shouldHaveNoInteractions();

        at.unlink(freshMillis);
        then(userExitService).should().requestExit(user.getPublicId());
    }

    // Codex 리뷰 #78 — 받아들이는 창 안에서 같은 서명 통보가 다시 오면 다시 연결한 계정을 또 탈퇴로 돌렸다
    @Test
    @DisplayName("이미 처리한 통보(같은 서명)가 다시 오면 받기만 하고 탈퇴로 돌리지 않는다")
    void ignoresDuplicateNotification() {
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        given(redisTemplate.opsForValue().setIfAbsent(
                eq("naver-unlink:seen:signature"), anyString(),
                any(Duration.class))).willReturn(false);

        service.unlink(REQUEST);

        then(userRepository).shouldHaveNoInteractions();
        then(userExitService).shouldHaveNoInteractions();
    }

    // Codex 리뷰 #78 — 처리하다 실패해도 표식이 남아, 네이버가 다시 보낸 통보를 중복으로 보고 버렸다
    @Test
    @DisplayName("처리하다 실패하면 처리 표식을 거둬 다시 온 통보를 처리할 수 있게 한다")
    void forgetsMarkerWhenHandlingFails() {
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123"))
                .willThrow(new TransientDataAccessResourceException("db down"));

        assertThatThrownBy(() -> service.unlink(REQUEST))
                .isInstanceOf(TransientDataAccessResourceException.class);

        then(redisTemplate).should().delete("naver-unlink:seen:signature");
        then(userExitService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("한 시간보다 오래된 통보는 받기만 하고 탈퇴로 돌리지 않는다")
    void ignoresStaleNotification() {
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        NaverOAuth2UnlinkService later = new NaverOAuth2UnlinkService(
                decryptor, userRepository, userExitService, clockAt(1755450000L + 2 * 3600), redisTemplate);

        later.unlink(REQUEST);

        then(userRepository).shouldHaveNoInteractions();
        then(userExitService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("복호화한 providerId의 사용자를 탈퇴 요청으로 전환한다")
    void convertsNotificationToExitRequest() {
        User user = UserFixtures.socialUser("naver@harucut.com", Provider.NAVER, "naver-123");
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123"))
                .willReturn(Optional.of(user));

        service.unlink(REQUEST);

        then(userExitService).should().requestExit(user.getPublicId());
    }

    @Test
    @DisplayName("해당 사용자가 없으면 GEN-031이고 탈퇴 요청은 없다")
    void unknownProviderId() {
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-999");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-999"))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> service.unlink(REQUEST))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);

        then(userExitService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("중복 확인(Redis)이 실패하면 처음 받은 통보로 보고 처리한다 — 해제 통보를 놓치는 쪽이 더 나쁘다")
    void redisFailureDoesNotDropNotification() {
        User user = UserFixtures.socialUser("naver@harucut.com", Provider.NAVER, "naver-123");
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123")).willReturn(Optional.of(user));
        given(redisTemplate.opsForValue().setIfAbsent(eq("naver-unlink:seen:signature"), anyString(), any(Duration.class)))
                .willThrow(new RedisConnectionFailureException("down"));

        service.unlink(REQUEST);

        then(userExitService).should().requestExit(user.getPublicId());
    }

    @Test
    @DisplayName("중복 표식은 서명별로 창(1시간) + 시계 차이(5분) 동안 남긴다")
    void markerOutlivesAcceptanceWindow() {
        User user = UserFixtures.socialUser("naver@harucut.com", Provider.NAVER, "naver-123");
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123")).willReturn(Optional.of(user));

        service.unlink(REQUEST);

        then(redisTemplate.opsForValue()).should().setIfAbsent("naver-unlink:seen:signature", "1", Duration.ofMinutes(65));
    }

    @Test
    @DisplayName("처리 실패 뒤 표식을 거두는 것까지 실패해도 원래 실패가 그대로 올라간다")
    void forgetFailureKeepsOriginalError() {
        given(decryptor.verifyAndDecrypt(REQUEST)).willReturn("naver-999");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-999")).willReturn(Optional.empty());
        given(redisTemplate.delete("naver-unlink:seen:signature")).willThrow(new RedisConnectionFailureException("down"));

        assertThatThrownBy(() -> service.unlink(REQUEST))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-number", "", "17554500.5", "-9223372036854775808"})
    @DisplayName("시각이 숫자가 아니거나 표현할 수 없는 값이면 오래된 통보처럼 받기만 한다 — 중복 표식도 남기지 않는다")
    void unreadableTimestampIsIgnored(String timestamp) {
        NaverUnlinkRequest request = new NaverUnlinkRequest("client-id", "encrypted", timestamp, "signature");
        given(decryptor.verifyAndDecrypt(request)).willReturn("naver-123");

        service.unlink(request);

        then(userRepository).shouldHaveNoInteractions();
        then(userExitService).shouldHaveNoInteractions();
        then(redisTemplate.opsForValue()).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("받아들이는 창은 과거 1시간·미래 5분까지(경계 포함)다 — 시각 앞뒤 공백은 뗀다")
    void acceptanceWindowBoundaries() {
        long now = 1755450000L;
        User user = UserFixtures.socialUser("naver@harucut.com", Provider.NAVER, "naver-123");
        given(decryptor.verifyAndDecrypt(any())).willReturn("naver-123");
        given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-123")).willReturn(Optional.of(user));
        NaverOAuth2UnlinkService at = new NaverOAuth2UnlinkService(decryptor, userRepository, userExitService, clockAt(now), redisTemplate);

        at.unlink(sentAt(now - 3600 - 1));
        at.unlink(sentAt(now + 300 + 1));
        then(userExitService).shouldHaveNoInteractions();

        at.unlink(sentAt(now - 3600));
        at.unlink(sentAt(now + 300));
        at.unlink(new NaverUnlinkRequest("client-id", "encrypted", " " + now + " ", "signature"));
        then(userExitService).should(times(3)).requestExit(user.getPublicId());
    }

    private static NaverUnlinkRequest sentAt(long epochSecond) {
        return new NaverUnlinkRequest("client-id", "encrypted", String.valueOf(epochSecond), "signature");
    }

    private static Clock clockAt(long epochSecond) {
        return Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
    }
}
