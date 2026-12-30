package com.harucut.auth.service;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.jwt.IssuedToken;
import com.harucut.auth.jwt.JwtClaims;
import com.harucut.auth.jwt.JwtProperties;
import com.harucut.auth.jwt.TokenType;
import com.harucut.common.exception.BusinessException;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.function.Function;

@Service
public class JwtTokenService {

    private static final String ISSUER = "Harucut";
    private static final String TYPE_CLAIM = "type";
    private static final String ROLE_CLAIM = "role";
    private static final String STATUS_CLAIM = "status";
    private static final String SESSION_CLAIM = "sid";

    private final JWSAlgorithm algorithm;
    private final MACSigner signer;
    private final MACVerifier verifier;
    private final Duration accessExpiration;
    private final Duration refreshExpiration;
    private final Clock clock;

    public JwtTokenService(JwtProperties properties, Clock clock) {
        byte[] secret = properties.secret().getBytes(StandardCharsets.UTF_8);
        this.algorithm = algorithmFor(secret);
        try {
            this.signer = new MACSigner(secret);
            this.verifier = new MACVerifier(secret);
        } catch (JOSEException e) {
            // 256비트보다 짧은 비밀 — 기동에서 멈춘다
            throw new IllegalStateException("jwt.secret 으로 서명할 수 없다", e);
        }
        this.accessExpiration = properties.accessExpiration();
        this.refreshExpiration = properties.refreshExpiration();
        this.clock = clock;
    }

    public IssuedToken createAccessToken(String publicId, UserRole role, UserStatus status) {
        String value = sign(base(publicId, TokenType.ACCESS, accessExpiration)
                .claim(ROLE_CLAIM, role.name())
                .claim(STATUS_CLAIM, status.name()));

        return new IssuedToken(value, accessExpiration);
    }

    /** 새 기기 세션의 refresh 토큰 — 로그인마다 세션이 하나 생긴다 */
    public IssuedToken createRefreshToken(String publicId) {
        return createRefreshToken(publicId, UUID.randomUUID().toString());
    }

    /** 같은 기기 세션의 다음 토큰(회전) */
    public IssuedToken createRefreshToken(String publicId, String sessionId) {
        String value = sign(base(publicId, TokenType.REFRESH, refreshExpiration)
                .claim(SESSION_CLAIM, sessionId));

        return new IssuedToken(value, refreshExpiration);
    }

    public JwtClaims parse(String token) {
        try {
            JWTClaimsSet payload = verified(token);

            TokenType type = required(payload, TYPE_CLAIM, TokenType::valueOf);
            boolean access = type == TokenType.ACCESS;

            return new JwtClaims(
                    payload.getSubject(),
                    type,
                    access ? required(payload, ROLE_CLAIM, UserRole::valueOf) : null,
                    access ? required(payload, STATUS_CLAIM, UserStatus::valueOf) : null,
                    access ? null : required(payload, SESSION_CLAIM, Function.identity())
            );
        } catch (ParseException | JOSEException | IllegalArgumentException e) {
            throw new BusinessException(AuthErrorCode.INVALID_TOKEN);
        }
    }

    // 서명을 먼저 본다 — 위조한 토큰에 「만료」라고 답하지 않는다. 암호화 토큰(JWE)은 SignedJWT 가 읽지 않고 거절한다
    private JWTClaimsSet verified(String token) throws ParseException, JOSEException {
        if (token == null) {
            throw new IllegalArgumentException("missing token");
        }
        SignedJWT jwt = SignedJWT.parse(token);
        // 우리가 서명하는 알고리즘만 받는다 — 헤더가 고른 알고리즘을 따르지 않는다
        if (!algorithm.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(verifier)) {
            throw new IllegalArgumentException("bad signature");
        }

        JWTClaimsSet payload = jwt.getJWTClaimsSet();
        if (payload.getExpirationTime() == null) {
            throw new IllegalArgumentException("missing claim: exp");
        }
        if (clock.instant().isAfter(payload.getExpirationTime().toInstant())) {
            throw new BusinessException(AuthErrorCode.EXPIRED_TOKEN);
        }
        return payload;
    }

    private <T> T required(JWTClaimsSet payload, String name, Function<String, T> mapper) throws ParseException {
        String raw = payload.getStringClaim(name);
        if (raw == null) {
            throw new IllegalArgumentException("missing claim: " + name);
        }
        return mapper.apply(raw);
    }

    private JWTClaimsSet.Builder base(String publicId, TokenType type, Duration ttl) {
        Instant now = clock.instant();

        return new JWTClaimsSet.Builder()
                .subject(publicId)
                .issuer(ISSUER)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .claim(TYPE_CLAIM, type.name());
    }

    private String sign(JWTClaimsSet.Builder claims) {
        SignedJWT jwt = new SignedJWT(new JWSHeader(algorithm), claims.build());
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("토큰에 서명하지 못했다", e);
        }
        return jwt.serialize();
    }

    // 비밀의 길이가 받쳐 주는 가장 강한 알고리즘. JJWT 가 고르던 규칙과 같다 — 바꾸면 이미 나간 토큰(refresh 14일)이 전부 무효가 된다
    private static JWSAlgorithm algorithmFor(byte[] secret) {
        if (secret.length >= 64) {
            return JWSAlgorithm.HS512;
        }
        return secret.length >= 48 ? JWSAlgorithm.HS384 : JWSAlgorithm.HS256;
    }
}
