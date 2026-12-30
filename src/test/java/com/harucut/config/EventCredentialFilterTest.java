package com.harucut.config;

import com.harucut.booth.entity.BoothDevice;
import com.harucut.booth.enums.BoothDeviceStatus;
import com.harucut.booth.repository.BoothDeviceRepository;
import com.harucut.booth.security.BoothPrincipal;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.media.entity.MediaShare;
import com.harucut.media.repository.MediaShareRepository;
import com.harucut.media.service.MediaSharePrincipal;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.entity.ParticipantSession;
import com.harucut.participant.enums.ParticipantChannel;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.result.entity.ResultAccess;
import com.harucut.result.repository.ResultAccessRepository;
import com.harucut.result.service.ResultPrincipal;
import com.harucut.support.FixedClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

/*
 * 경로마다 정해진 헤더 하나만 읽는지, 무효한 자격은 인증 없이 넘기는지, 틀린 결과·공유 토큰만 세는지 — 필터 하나를 목 저장소로 본다.
 * 진입점이 쓰는 코드(PART-001 등)는 각 흐름의 통합 시험과 EventSecurityChainTest 가 본다.
 */
@DisplayName("EventCredentialFilter — 단위")
class EventCredentialFilterTest {

    private static final int MISSES_PER_MINUTE = 30;

    private final ParticipantSessionRepository sessionRepository = mock(ParticipantSessionRepository.class);
    private final ParticipantRepository participantRepository = mock(ParticipantRepository.class);
    private final ResultAccessRepository resultAccessRepository = mock(ResultAccessRepository.class);
    private final BoothDeviceRepository boothDeviceRepository = mock(BoothDeviceRepository.class);
    private final MediaShareRepository mediaShareRepository = mock(MediaShareRepository.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);
    private final ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
    private final EventCredentialFilter filter = new EventCredentialFilter(sessionRepository, participantRepository, resultAccessRepository,
            boothDeviceRepository, mediaShareRepository, rateLimiter, clientIpResolver, MISSES_PER_MINUTE,
            new TransactionTemplate(new NoopTransactionManager()), FixedClockConfig.at(FixedClockConfig.FIXED_NOW));

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("참가자: 헤더가 없거나 공백이면 조회하지 않는다, 쓸 수 있는 세션이면 ROLE_PARTICIPANT(토큰은 공백을 떼고 해시로 찾는다)")
    void participant() throws Exception {
        assertThat(run(request("/api/participant/me")).authentication).isNull();
        assertThat(run(header(request("/api/participant/me"), EventCredentialFilter.PARTICIPANT_HEADER, "   ")).authentication).isNull();
        then(sessionRepository).shouldHaveNoInteractions();

        ParticipantSession session = mock(ParticipantSession.class);
        given(session.usable(FixedClockConfig.FIXED_NOW)).willReturn(true);
        given(session.getId()).willReturn(3L);
        given(session.getParticipantId()).willReturn(4L);
        Participant participant = mock(Participant.class);
        given(participant.getId()).willReturn(4L);
        given(participant.getPublicId()).willReturn("part-public");
        given(participant.getEventId()).willReturn(7L);
        given(participant.getChannel()).willReturn(ParticipantChannel.BOOTH);
        given(participant.getBoothDeviceId()).willReturn(9L);
        given(sessionRepository.findByTokenHash(OpaqueTokens.hash("session-token"))).willReturn(Optional.of(session));
        given(participantRepository.findById(4L)).willReturn(Optional.of(participant));

        Authentication authentication = run(header(request("/api/participant/me"), EventCredentialFilter.PARTICIPANT_HEADER, " session-token ")).authentication;

        assertThat(authentication.getPrincipal()).isEqualTo(new ParticipantPrincipal(3L, 4L, "part-public", 7L, ParticipantChannel.BOOTH, 9L));
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_PARTICIPANT");
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getCredentials()).isNull();
    }

    @Test
    @DisplayName("참가자: 만료·회수된 세션, 참가자 행이 사라진 세션, 모르는 토큰은 인증 없이 넘긴다 — 틀린 시도를 세지 않는다")
    void participantInvalid() throws Exception {
        // 참가자 행은 멀쩡한데 세션만 만료·회수됐다 — 세션 판정만으로 막혀야 한다
        ParticipantSession stale = mock(ParticipantSession.class);
        given(stale.usable(FixedClockConfig.FIXED_NOW)).willReturn(false);
        given(stale.getParticipantId()).willReturn(6L);
        given(participantRepository.findById(6L)).willReturn(Optional.of(mock(Participant.class)));
        ParticipantSession orphan = mock(ParticipantSession.class);
        given(orphan.usable(FixedClockConfig.FIXED_NOW)).willReturn(true);
        given(orphan.getParticipantId()).willReturn(5L);
        given(sessionRepository.findByTokenHash(OpaqueTokens.hash("stale"))).willReturn(Optional.of(stale));
        given(sessionRepository.findByTokenHash(OpaqueTokens.hash("orphan"))).willReturn(Optional.of(orphan));
        given(sessionRepository.findByTokenHash(OpaqueTokens.hash("unknown"))).willReturn(Optional.empty());
        given(participantRepository.findById(5L)).willReturn(Optional.empty());

        for (String token : new String[] {"stale", "orphan", "unknown"}) {
            Result result = run(header(request("/api/participant/me"), EventCredentialFilter.PARTICIPANT_HEADER, token));
            assertThat(result.authentication).as(token).isNull();
            assertThat(result.request.getAttribute(EventCredentialFilter.RATE_LIMITED)).isNull();
        }
        then(rateLimiter).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("결과 토큰: Bearer 로 온 회수되지 않은 토큰이면 ROLE_RESULT_ACCESS — 참가자·부스 헤더는 이 경로에서 읽지 않는다")
    void resultAccess() throws Exception {
        ResultAccess access = mock(ResultAccess.class);
        given(access.revoked()).willReturn(false);
        given(access.getId()).willReturn(11L);
        given(access.getComposeJobId()).willReturn(12L);
        given(resultAccessRepository.findByTokenHash(OpaqueTokens.hash("result-token"))).willReturn(Optional.of(access));

        Authentication authentication = run(header(request("/api/public/results/me"), HttpHeaders.AUTHORIZATION, "Bearer result-token ")).authentication;

        assertThat(authentication.getPrincipal()).isEqualTo(new ResultPrincipal(11L, 12L));
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_RESULT_ACCESS");
        then(rateLimiter).shouldHaveNoInteractions();

        // 다른 종류의 헤더만 온 결과 경로 — 읽지 않고, 토큰을 내지 않았으니 세지도 않는다
        Result other = run(header(request("/api/public/results/me"), EventCredentialFilter.PARTICIPANT_HEADER, "session-token"));
        assertThat(other.authentication).isNull();
        then(sessionRepository).shouldHaveNoInteractions();
        then(rateLimiter).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("결과 토큰: 헤더를 냈는데 틀리면(Bearer 아님·모르는 토큰·회수됨) IP 별로 세고, 상한을 넘으면 요청에 429 표시를 남긴다 — IP 상한이 먼저, 다음이 전체 상한(10배)")
    void resultAccessMisses() throws Exception {
        ResultAccess revoked = mock(ResultAccess.class);
        given(revoked.revoked()).willReturn(true);
        given(resultAccessRepository.findByTokenHash(OpaqueTokens.hash("revoked"))).willReturn(Optional.of(revoked));
        given(resultAccessRepository.findByTokenHash(OpaqueTokens.hash("unknown"))).willReturn(Optional.empty());
        given(clientIpResolver.resolve(any())).willReturn("1.2.3.4");
        Duration minute = Duration.ofMinutes(1);
        given(rateLimiter.tryAcquire("result-token-miss", "1.2.3.4", MISSES_PER_MINUTE, minute)).willReturn(true);
        given(rateLimiter.tryAcquire("result-token-miss-all", "all", MISSES_PER_MINUTE * 10, minute)).willReturn(true);

        for (String header : new String[] {"Basic abc", "Bearer unknown", "Bearer revoked"}) {
            Result result = run(header(request("/api/public/results/me"), HttpHeaders.AUTHORIZATION, header));
            assertThat(result.authentication).as(header).isNull();
            assertThat(result.request.getAttribute(EventCredentialFilter.RATE_LIMITED)).as(header).isNull();
        }
        then(rateLimiter).should(org.mockito.Mockito.times(3)).tryAcquire("result-token-miss", "1.2.3.4", MISSES_PER_MINUTE, minute);
        then(rateLimiter).should(org.mockito.Mockito.times(3)).tryAcquire("result-token-miss-all", "all", MISSES_PER_MINUTE * 10, minute);

        // 전체 상한만 넘었다
        given(rateLimiter.tryAcquire("result-token-miss-all", "all", MISSES_PER_MINUTE * 10, minute)).willReturn(false);
        assertThat(run(header(request("/api/public/results/me"), HttpHeaders.AUTHORIZATION, "Bearer unknown")).request
                .getAttribute(EventCredentialFilter.RATE_LIMITED)).isEqualTo(Boolean.TRUE);

        // IP 상한을 넘었다 — 전체 상한은 더 묻지 않는다
        org.mockito.Mockito.clearInvocations(rateLimiter);
        given(rateLimiter.tryAcquire("result-token-miss", "1.2.3.4", MISSES_PER_MINUTE, minute)).willReturn(false);
        assertThat(run(header(request("/api/public/results/me"), HttpHeaders.AUTHORIZATION, "Bearer unknown")).request
                .getAttribute(EventCredentialFilter.RATE_LIMITED)).isEqualTo(Boolean.TRUE);
        then(rateLimiter).should(never()).tryAcquire(org.mockito.ArgumentMatchers.eq("result-token-miss-all"), anyString(), anyInt(), any());

        // 헤더가 아예 없으면 세지 않는다
        org.mockito.Mockito.clearInvocations(rateLimiter);
        assertThat(run(request("/api/public/results/me")).request.getAttribute(EventCredentialFilter.RATE_LIMITED)).isNull();
        then(rateLimiter).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("공유 링크: 토큰 원문으로 찾아 ROLE_MEDIA_SHARE, 틀린 토큰은 결과 토큰과 따로(media-share-miss) 센다 — 헤더 없음·Bearer 아님은 조회하지 않는다")
    void mediaShare() throws Exception {
        MediaShare share = mock(MediaShare.class);
        given(share.getId()).willReturn(21L);
        given(mediaShareRepository.findByToken("share-token")).willReturn(Optional.of(share));
        given(mediaShareRepository.findByToken("unknown")).willReturn(Optional.empty());
        given(clientIpResolver.resolve(any())).willReturn("1.2.3.4");
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);

        Authentication authentication = run(header(request("/api/public/media-shares"), HttpHeaders.AUTHORIZATION, "Bearer  share-token ")).authentication;
        assertThat(authentication.getPrincipal()).isEqualTo(new MediaSharePrincipal(21L));
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_MEDIA_SHARE");
        then(rateLimiter).shouldHaveNoInteractions();

        assertThat(run(request("/api/public/media-shares")).authentication).isNull();
        then(rateLimiter).shouldHaveNoInteractions();

        assertThat(run(header(request("/api/public/media-shares"), HttpHeaders.AUTHORIZATION, "Token share-token")).authentication).isNull();
        assertThat(run(header(request("/api/public/media-shares"), HttpHeaders.AUTHORIZATION, "Bearer unknown")).authentication).isNull();
        then(mediaShareRepository).should(never()).findByToken("Token share-token");
        then(rateLimiter).should(org.mockito.Mockito.times(2)).tryAcquire("media-share-miss", "1.2.3.4", MISSES_PER_MINUTE, Duration.ofMinutes(1));
        then(rateLimiter).should(never()).tryAcquire(org.mockito.ArgumentMatchers.eq("result-token-miss"), anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("부스: 헤더가 없거나 공백이면 조회하지 않는다, ACTIVE 기기만 ROLE_BOOTH — 회수·미배정 상태나 모르는 토큰은 인증 없이 넘긴다")
    void booth() throws Exception {
        assertThat(run(request("/api/booth/me")).authentication).isNull();
        assertThat(run(header(request("/api/booth/me"), EventCredentialFilter.BOOTH_HEADER, " ")).authentication).isNull();
        then(boothDeviceRepository).shouldHaveNoInteractions();

        BoothDevice active = mock(BoothDevice.class);
        given(active.getStatus()).willReturn(BoothDeviceStatus.ACTIVE);
        given(active.getId()).willReturn(31L);
        given(active.getPublicId()).willReturn("device-public");
        given(active.getEventId()).willReturn(7L);
        given(boothDeviceRepository.findByTokenHash(OpaqueTokens.hash("booth-token"))).willReturn(Optional.of(active));
        given(boothDeviceRepository.findByTokenHash(OpaqueTokens.hash("unknown"))).willReturn(Optional.empty());

        Authentication authentication = run(header(request("/api/booth/me"), EventCredentialFilter.BOOTH_HEADER, " booth-token ")).authentication;
        assertThat(authentication.getPrincipal()).isEqualTo(new BoothPrincipal(31L, "device-public", 7L));
        assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_BOOTH");

        assertThat(run(header(request("/api/booth/me"), EventCredentialFilter.BOOTH_HEADER, "unknown")).authentication).isNull();
        for (BoothDeviceStatus status : BoothDeviceStatus.values()) {
            if (status == BoothDeviceStatus.ACTIVE) {
                continue;
            }
            BoothDevice inactive = mock(BoothDevice.class);
            given(inactive.getStatus()).willReturn(status);
            given(boothDeviceRepository.findByTokenHash(OpaqueTokens.hash("inactive"))).willReturn(Optional.of(inactive));
            assertThat(run(header(request("/api/booth/me"), EventCredentialFilter.BOOTH_HEADER, "inactive")).authentication).as(status.name()).isNull();
        }
        then(rateLimiter).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("자격 종류가 없는 경로(공개 행사 조회 등)는 어떤 헤더도 읽지 않고 그대로 넘긴다")
    void pathWithoutCredential() throws Exception {
        MockHttpServletRequest request = request("/api/public/events/some-slug");
        request.addHeader(EventCredentialFilter.PARTICIPANT_HEADER, "session-token");
        request.addHeader(EventCredentialFilter.BOOTH_HEADER, "booth-token");
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer result-token");

        Result result = run(request);

        assertThat(result.authentication).isNull();
        assertThat(result.chained).isTrue();
        then(sessionRepository).shouldHaveNoInteractions();
        then(boothDeviceRepository).shouldHaveNoInteractions();
        then(resultAccessRepository).shouldHaveNoInteractions();
        then(mediaShareRepository).shouldHaveNoInteractions();
        then(rateLimiter).shouldHaveNoInteractions();
    }

    private record Result(Authentication authentication, MockHttpServletRequest request, boolean chained) {
    }

    // 체인의 다음 단계가 보는 인증 — 필터를 지난 시점의 SecurityContext
    private Result run(MockHttpServletRequest request) throws Exception {
        SecurityContextHolder.clearContext();
        AtomicReference<Authentication> seen = new AtomicReference<>();
        boolean[] chained = {false};
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            chained[0] = true;
            seen.set(SecurityContextHolder.getContext().getAuthentication());
        });
        return new Result(seen.get(), request, chained[0]);
    }

    private static MockHttpServletRequest request(String uri) {
        return new MockHttpServletRequest("GET", uri);
    }

    private static MockHttpServletRequest header(MockHttpServletRequest request, String name, String value) {
        request.addHeader(name, value);
        return request;
    }

    private static final class NoopTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @Test
    @DisplayName("Bearer 가 아닌 Authorization 은 토큰으로 읽지 않는다 — 결과·공유 저장소를 조회하지 않고 틀린 시도로만 센다")
    void nonBearerIsNotLookedUp() throws Exception {
        given(clientIpResolver.resolve(any())).willReturn("1.2.3.4");
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);

        assertThat(run(header(request("/api/public/results/me"), HttpHeaders.AUTHORIZATION, "Token result-token")).authentication).isNull();
        assertThat(run(header(request("/api/public/media-shares"), HttpHeaders.AUTHORIZATION, "Token share-token")).authentication).isNull();
        assertThat(run(header(request("/api/public/media-shares"), HttpHeaders.AUTHORIZATION, "bearer share-token")).authentication).isNull();

        then(resultAccessRepository).shouldHaveNoInteractions();
        then(mediaShareRepository).shouldHaveNoInteractions();
        then(rateLimiter).should().tryAcquire("result-token-miss", "1.2.3.4", MISSES_PER_MINUTE, Duration.ofMinutes(1));
        then(rateLimiter).should(org.mockito.Mockito.times(2)).tryAcquire("media-share-miss", "1.2.3.4", MISSES_PER_MINUTE, Duration.ofMinutes(1));
    }
}
