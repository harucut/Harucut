package com.harucut.config;

import com.harucut.booth.enums.BoothDeviceStatus;
import com.harucut.booth.repository.BoothDeviceRepository;
import com.harucut.booth.security.BoothPrincipal;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.media.repository.MediaShareRepository;
import com.harucut.media.service.MediaSharePrincipal;
import com.harucut.participant.entity.Participant;
import com.harucut.participant.entity.ParticipantSession;
import com.harucut.participant.repository.ParticipantRepository;
import com.harucut.participant.repository.ParticipantSessionRepository;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.result.entity.ResultAccess;
import com.harucut.result.repository.ResultAccessRepository;
import com.harucut.result.service.ResultPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 행사 체인의 자격 확인 — 경로마다 정해진 헤더 하나만 본다 (ADR-0007 §1·§2).
 * <ul>
 *   <li>/api/participant/** : X-Participant-Token → ROLE_PARTICIPANT</li>
 *   <li>/api/public/results/** : Authorization: Bearer → ROLE_RESULT_ACCESS</li>
 *   <li>/api/public/media-shares/** : Authorization: Bearer → ROLE_MEDIA_SHARE (개인 사진 공유 링크 — 행사가 아니지만 같은 방식이다)</li>
 * </ul>
 * 쿠키는 보지 않는다 — 회원 쿠키가 같이 와도 무시하고, 회원 JWT 를 결과·공유 토큰으로 착각하지도 않는다.
 * 헤더가 없거나 무효면 인증하지 않은 채 넘기고, 인가가 막으면 진입점이 경로에 맞는 코드(PART-001·RESULT-001·MEDIA-002)를 쓴다.
 *
 * <p>체인 안에서 직접 생성한다(빈이 아니다) — 서블릿 필터로 자동 등록돼 회원 경로까지 도는 일이 없다.
 */
public class EventCredentialFilter extends OncePerRequestFilter {

    public static final String PARTICIPANT_HEADER = "X-Participant-Token";
    public static final String BOOTH_HEADER = "X-Booth-Token";
    /** 틀린 결과·공유 토큰이 같은 IP 에서 너무 잦을 때 표시 — 진입점이 401·404 대신 429 를 쓴다 */
    static final String RATE_LIMITED = EventCredentialFilter.class.getName() + ".RATE_LIMITED";
    // 공유 IP 가 많아 IP 별 상한만으로는 분산 대입을 못 막는다(R5 O42) — 서비스 전체 상한을 함께 쓴다
    private static final int GLOBAL_LIMIT_FACTOR = 10;
    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private static final String BEARER = "Bearer ";

    private final ParticipantSessionRepository sessionRepository;
    private final ParticipantRepository participantRepository;
    private final ResultAccessRepository resultAccessRepository;
    private final BoothDeviceRepository boothDeviceRepository;
    private final MediaShareRepository mediaShareRepository;
    private final RateLimiter rateLimiter;
    private final ClientIpResolver clientIpResolver;
    private final int missesPerMinute;
    private final TransactionTemplate readOnly;
    private final Clock clock;

    public EventCredentialFilter(ParticipantSessionRepository sessionRepository,
                                 ParticipantRepository participantRepository,
                                 ResultAccessRepository resultAccessRepository,
                                 BoothDeviceRepository boothDeviceRepository,
                                 MediaShareRepository mediaShareRepository,
                                 RateLimiter rateLimiter, ClientIpResolver clientIpResolver, int missesPerMinute,
                                 TransactionTemplate readOnly, Clock clock) {
        this.sessionRepository = sessionRepository;
        this.participantRepository = participantRepository;
        this.resultAccessRepository = resultAccessRepository;
        this.boothDeviceRepository = boothDeviceRepository;
        this.mediaShareRepository = mediaShareRepository;
        this.rateLimiter = rateLimiter;
        this.clientIpResolver = clientIpResolver;
        this.missesPerMinute = missesPerMinute;
        this.readOnly = readOnly;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        Optional<AbstractAuthenticationToken> authentication = EventCredentialKind.forPath(path)
                .flatMap(kind -> switch (kind) {
                    case PARTICIPANT -> participant(request.getHeader(PARTICIPANT_HEADER));
                    // 토큰을 냈는데 틀렸다 — 같은 IP 의 틀린 시도를 센다(ADR-0007 §10). 토큰이 없는 요청은 세지 않는다
                    case RESULT -> bearer(request, this::resultAccess, "result-token-miss");
                    // 결과 토큰과 같은 규칙, 따로 센다. 맞는 토큰은 세지 않는다 — 널리 퍼진 링크를 막지 않으려고
                    case MEDIA_SHARE -> bearer(request, this::mediaShare, "media-share-miss");
                    case BOOTH -> booth(request.getHeader(BOOTH_HEADER));
                });
        authentication.ifPresent(token -> {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(token);
            SecurityContextHolder.setContext(context);
        });
        chain.doFilter(request, response);
    }

    // Authorization 헤더로 찾고, 헤더가 있는데 못 찾았으면 틀린 시도로 센다
    private Optional<AbstractAuthenticationToken> bearer(HttpServletRequest request,
                                                         Function<String, Optional<AbstractAuthenticationToken>> lookup,
                                                         String missBucket) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        Optional<AbstractAuthenticationToken> authentication = lookup.apply(header);
        if (authentication.isEmpty() && header != null && tooManyMisses(missBucket, request)) {
            request.setAttribute(RATE_LIMITED, Boolean.TRUE);
        }
        return authentication;
    }

    private Optional<AbstractAuthenticationToken> participant(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        return readOnly.execute(status -> sessionRepository.findByTokenHash(OpaqueTokens.hash(token.strip()))
                .filter(session -> session.usable(now))
                .flatMap(session -> participantRepository.findById(session.getParticipantId())
                        .map(participant -> authenticated(principal(session, participant), "ROLE_PARTICIPANT"))));
    }

    private Optional<AbstractAuthenticationToken> resultAccess(String header) {
        if (header == null || !header.startsWith(BEARER)) {
            return Optional.empty();
        }
        // 만료는 여기서 막지 않는다 — 결과 API 가 EXPIRED 상태·410 으로 구분해 알려 준다. 회수만 막는다
        return readOnly.execute(status -> resultAccessRepository.findByTokenHash(OpaqueTokens.hash(header.substring(BEARER.length()).strip()))
                .filter(access -> !access.revoked())
                .map(access -> authenticated(new ResultPrincipal(access.getId(), access.getComposeJobId()),
                        "ROLE_RESULT_ACCESS")));
    }

    // 같은 IP 와 서비스 전체 두 상한 중 하나라도 넘었는가
    private boolean tooManyMisses(String bucket, HttpServletRequest request) {
        return !rateLimiter.tryAcquire(bucket, clientIpResolver.resolve(request), missesPerMinute, RATE_WINDOW)
                || !rateLimiter.tryAcquire(bucket + "-all", "all", missesPerMinute * GLOBAL_LIMIT_FACTOR, RATE_WINDOW);
    }

    // 링크가 닫혔는지(사진 삭제·보관 기간·주인 상태)는 여기서 보지 않는다 — 공유 API 가 같은 MEDIA-002 로 답한다.
    // 공유 토큰은 원문 저장이라 해시하지 않고 찾는다(MediaShare)
    private Optional<AbstractAuthenticationToken> mediaShare(String header) {
        if (header == null || !header.startsWith(BEARER)) {
            return Optional.empty();
        }
        return readOnly.execute(status -> mediaShareRepository.findByToken(header.substring(BEARER.length()).strip())
                .map(share -> authenticated(new MediaSharePrincipal(share.getId()), "ROLE_MEDIA_SHARE")));
    }

    // 회수된 기기는 토큰 해시를 지우므로 여기서 걸리지 않지만, 상태도 한 번 더 본다
    private Optional<AbstractAuthenticationToken> booth(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return readOnly.execute(status -> boothDeviceRepository.findByTokenHash(OpaqueTokens.hash(token.strip()))
                .filter(device -> device.getStatus() == BoothDeviceStatus.ACTIVE)
                .map(device -> authenticated(new BoothPrincipal(device.getId(), device.getPublicId(), device.getEventId()),
                        "ROLE_BOOTH")));
    }

    private static ParticipantPrincipal principal(ParticipantSession session, Participant participant) {
        return new ParticipantPrincipal(session.getId(), participant.getId(), participant.getPublicId(),
                participant.getEventId(), participant.getChannel(), participant.getBoothDeviceId());
    }

    private static AbstractAuthenticationToken authenticated(Object principal, String role) {
        AbstractAuthenticationToken token = new AbstractAuthenticationToken(List.of(new SimpleGrantedAuthority(role))) {
            @Override
            public Object getCredentials() {
                return null;
            }

            @Override
            public Object getPrincipal() {
                return principal;
            }
        };
        token.setAuthenticated(true);
        return token;
    }
}
