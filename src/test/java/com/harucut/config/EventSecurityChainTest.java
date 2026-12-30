package com.harucut.config;

import com.harucut.media.entity.MediaShare;
import com.harucut.media.repository.MediaShareRepository;
import com.harucut.storage.service.FileStorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.time.Duration;
import java.util.Optional;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/*
 * 행사 체인의 거절 응답 — 자격이 없을 때(진입점)와 자격은 맞지만 그 경로가 허용되지 않을 때(거절 핸들러)가 같은 「경로에 맞는 코드」를 쓴다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("행사 보안 체인 — 거절 응답")
class EventSecurityChainTest {

    @Autowired private MockMvcTester mvc;

    @MockitoBean private MediaShareRepository mediaShareRepository;
    @MockitoBean private RateLimiter rateLimiter;
    @MockitoBean private FileStorageService fileStorageService;

    @Test
    @DisplayName("자격이 없으면 경로에 맞는 코드: 참가자 401 PART-001, 결과 401 RESULT-001, 공유 404 MEDIA-002, 부스 403 BOOTH-003 — 자격 종류가 없는 닫힌 경로는 403 GEN-021")
    void entryPointCodes() {
        assertCode(mvc.get().uri("/api/participant/me").exchange(), 401, "PART-001");
        assertCode(mvc.get().uri("/api/public/results/me").exchange(), 401, "RESULT-001");
        assertCode(mvc.get().uri("/api/public/media-shares").exchange(), 404, "MEDIA-002");
        assertCode(mvc.get().uri("/api/booth/me").exchange(), 403, "BOOTH-003");
        assertCode(mvc.delete().uri("/api/public/events/some-slug").exchange(), 403, "GEN-021");
    }

    @Test
    @DisplayName("맞는 공유 토큰이어도 허용되지 않은 경로·메서드는 거절 핸들러가 같은 MEDIA-002 로 답한다")
    void accessDeniedUsesPathCode() {
        MediaShare share = mock(MediaShare.class);
        given(share.getId()).willReturn(1L);
        given(mediaShareRepository.findByToken("share-token")).willReturn(Optional.of(share));

        assertCode(mvc.get().uri("/api/public/media-shares/extra").header(HttpHeaders.AUTHORIZATION, "Bearer share-token").exchange(),
                404, "MEDIA-002");
        assertCode(mvc.post().uri("/api/public/media-shares").header(HttpHeaders.AUTHORIZATION, "Bearer share-token").exchange(),
                404, "MEDIA-002");
    }

    @Test
    @DisplayName("틀린 공유·결과 토큰이 상한을 넘으면 경로 코드 대신 429 GEN-061")
    void tooManyMisses() {
        given(mediaShareRepository.findByToken("wrong")).willReturn(Optional.empty());
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any(Duration.class))).willReturn(true);
        assertCode(mvc.get().uri("/api/public/media-shares").header(HttpHeaders.AUTHORIZATION, "Bearer wrong").exchange(), 404, "MEDIA-002");

        given(rateLimiter.tryAcquire(eq("media-share-miss"), anyString(), anyInt(), any(Duration.class))).willReturn(false);
        assertCode(mvc.get().uri("/api/public/media-shares").header(HttpHeaders.AUTHORIZATION, "Bearer wrong").exchange(), 429, "GEN-061");
    }
}
