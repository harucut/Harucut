package com.harucut.auth.service;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.jwt.IssuedToken;
import com.harucut.auth.jwt.JwtClaims;
import com.harucut.auth.jwt.JwtProperties;
import com.harucut.auth.jwt.TokenType;
import com.harucut.common.exception.BusinessException;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;

class JwtTokenServiceTest {

    private static final ZoneId ZONE = FixedClockConfig.ZONE;
    private static final Instant BASE = FixedClockConfig.FIXED_NOW.atZone(ZONE).toInstant();

    private static final String SECRET =
            "test-secret-key-must-be-at-least-256-bits-for-hs256-algorithm-aa";
    private static final String OTHER_SECRET =
            "another-secret-key-must-be-at-least-256-bits-for-hs256-algo-bbbb";

    private static final Duration ACCESS_EXPIRATION = Duration.ofMinutes(30);
    private static final Duration REFRESH_EXPIRATION = Duration.ofDays(14);
    private static final String PUBLIC_ID = "AbCdEf123456";
    private static final UserRole ROLE = UserRole.ROLE_USER;
    private static final UserStatus STATUS = UserStatus.ACTIVE;

    private JwtTokenService jwtTokenService;

    @BeforeEach
    void setUp() {
        jwtTokenService = serviceAt(BASE);
    }

    @Nested
    @DisplayName("토큰 발급")
    class Create {

        @Test
        @DisplayName("발급한 토큰을 파싱하면 원래 publicId가 나온다")
        void roundTripsPublicId() {
            IssuedToken token = jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS);

            assertThat(jwtTokenService.parse(token.value()).publicId()).isEqualTo(PUBLIC_ID);
        }

        @Test
        @DisplayName("access는 ACCESS, refresh는 REFRESH 타입으로 발급된다")
        void marksTokenType() {
            String access = jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS).value();
            String refresh = jwtTokenService.createRefreshToken(PUBLIC_ID).value();

            assertThat(jwtTokenService.parse(access).type()).isEqualTo(TokenType.ACCESS);
            assertThat(jwtTokenService.parse(refresh).type()).isEqualTo(TokenType.REFRESH);
        }

        @Test
        @DisplayName("발급 결과의 ttl이 설정값과 같다")
        void exposesConfiguredTtl() {
            IssuedToken access = jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS);
            IssuedToken refresh = jwtTokenService.createRefreshToken(PUBLIC_ID);

            assertThat(access.ttl()).isEqualTo(ACCESS_EXPIRATION);
            assertThat(refresh.ttl()).isEqualTo(REFRESH_EXPIRATION);
        }

        @Test
        @DisplayName("클레임에 sub, iss, type, role, status가 담기고 exp - iat가 만료 시간과 같다")
        void writesExpectedClaims() throws Exception {
            JWTClaimsSet claims = rawClaims(jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS).value());

            assertThat(claims.getSubject()).isEqualTo(PUBLIC_ID);
            assertThat(claims.getIssuer()).isEqualTo("Harucut");
            assertThat(claims.getStringClaim("type")).isEqualTo("ACCESS");
            assertThat(claims.getStringClaim("role")).isEqualTo("ROLE_USER");
            assertThat(claims.getStringClaim("status")).isEqualTo("ACTIVE");
            assertThat(claims.getIssueTime()).isEqualTo(Date.from(BASE));
            assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime())
                    .isEqualTo(ACCESS_EXPIRATION.toMillis());
        }

        @Test
        @DisplayName("access 토큰의 role/status는 넣은 그대로 돌아온다")
        void roundTripsAuthorizationClaims() {
            IssuedToken token = jwtTokenService.createAccessToken(
                    PUBLIC_ID, UserRole.ROLE_ADMIN, UserStatus.DELETED_REQUESTED);

            JwtClaims claims = jwtTokenService.parse(token.value());

            assertThat(claims.role()).isEqualTo(UserRole.ROLE_ADMIN);
            assertThat(claims.status()).isEqualTo(UserStatus.DELETED_REQUESTED);
        }

        @Test
        @DisplayName("refresh 토큰에는 인가 정보를 싣지 않는다")
        void refreshCarriesNoAuthorizationClaims() throws Exception {
            String refresh = jwtTokenService.createRefreshToken(PUBLIC_ID).value();

            JWTClaimsSet raw = rawClaims(refresh);
            assertThat(raw.getClaim("role")).isNull();
            assertThat(raw.getClaim("status")).isNull();

            JwtClaims claims = jwtTokenService.parse(refresh);
            assertThat(claims.role()).isNull();
            assertThat(claims.status()).isNull();
        }
    }

    @Nested
    @DisplayName("토큰 파싱")
    class Parse {

        @Test
        @DisplayName("만료 1초 전에는 통과한다")
        void acceptsTokenJustBeforeExpiry() {
            String token = jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS).value();
            JwtTokenService justBefore = serviceAt(BASE.plus(ACCESS_EXPIRATION).minusSeconds(1));

            assertThat(justBefore.parse(token).publicId()).isEqualTo(PUBLIC_ID);
        }

        @Test
        @DisplayName("만료 1초 후에는 AUTH-012다")
        void rejectsExpiredToken() {
            String token = jwtTokenService.createAccessToken(PUBLIC_ID, ROLE, STATUS).value();
            JwtTokenService justAfter = serviceAt(BASE.plus(ACCESS_EXPIRATION).plusSeconds(1));

            assertThatThrownBy(() -> justAfter.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.EXPIRED_TOKEN);
        }

        @Test
        @DisplayName("다른 키로 서명된 토큰은 AUTH-011이다")
        void rejectsTokenSignedWithAnotherKey() {
            String forged = new JwtTokenService(
                    new JwtProperties(OTHER_SECRET, ACCESS_EXPIRATION, REFRESH_EXPIRATION),
                    Clock.fixed(BASE, ZONE)
            ).createAccessToken(PUBLIC_ID, ROLE, STATUS).value();

            assertThatThrownBy(() -> jwtTokenService.parse(forged))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }

        @ParameterizedTest(name = "[{index}] \"{0}\"")
        @NullAndEmptySource
        @ValueSource(strings = {"garbage", "a.b.c", "eyJhbGciOiJIUzI1NiJ9"})
        @DisplayName("JWT가 아닌 문자열은 AUTH-011이다")
        void rejectsMalformedToken(String token) {
            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }

        @Test
        @DisplayName("서명은 맞지만 type 클레임이 없으면 AUTH-011이다")
        void rejectsTokenWithoutTypeClaim() throws Exception {
            String token = signedWithoutType(null);

            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }

        @Test
        @DisplayName("모르는 type 값이면 AUTH-011이다")
        void rejectsUnknownTokenType() throws Exception {
            String token = signedWithoutType("BANANA");

            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }

        /*
         * 인가 정보가 토큰 안으로 들어왔으므로, 클레임이 없거나 모르는 값일 때
         * 기본값으로 떨어지면 클레임 하나 지운 토큰으로 권한을 얻는다. 반드시 거부여야 한다.
         */
        @ParameterizedTest(name = "[{index}] role={0}, status={1}")
        @CsvSource(nullValues = "null", value = {
                "null,         ACTIVE",
                "ROLE_USER,    null",
                "null,         null",
                "ROLE_MASTER,  ACTIVE",
                "ROLE_USER,    ZOMBIE"
        })
        @DisplayName("access 토큰의 role/status가 없거나 모르는 값이면 AUTH-011이다")
        void rejectsAccessTokenWithBadAuthorizationClaims(String role, String status) throws Exception {
            String token = signedAccess("ACCESS", role, status);

            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }

        // role/status 없는 refresh 토큰이 통과하는 것은 refreshCarriesNoAuthorizationClaims 가 본다
        @Test
        @DisplayName("기기 세션(sid)이 없는 refresh 토큰은 AUTH-011이다")
        void rejectsRefreshTokenWithoutSession() throws Exception {
            String token = signedAccess("REFRESH", null, null);

            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }
    }

    /*
     * 2026-12 까지 토큰은 JJWT 0.12.7 이 만들었다. 라이브러리를 바꾼 배포 순간에 이미 로그인한 사람(refresh 14일)이
     * 로그아웃되지 않게, 그 라이브러리가 만든 실제 토큰을 그대로 읽는지 본다. 비밀의 길이마다 알고리즘이 다르다
     */
    @Nested
    @DisplayName("JJWT 가 만든 토큰")
    class IssuedByJjwt {

        @ParameterizedTest(name = "비밀 {0}바이트 → {1}")
        @CsvSource({
                "64, HS512, eyJhbGciOiJIUzUxMiJ9.eyJzdWIiOiJBYkNkRWYxMjM0NTYiLCJpc3MiOiJIYXJ1Y3V0IiwiaWF0IjoxNzg0NjgyMDAwLCJleHAiOjE3ODQ2ODM4MDAsInR5cGUiOiJBQ0NFU1MiLCJyb2xlIjoiUk9MRV9BRE1JTiIsInN0YXR1cyI6IkFDVElWRSJ9.QhKzAIgFfICo4xfQ9pM4ei0FzZkTLK9TzQn2nBHAcIxvF9tc9zY6NY93Xpehi3K32HxzgLY_1rFzGN16UCmp6w",
                "48, HS384, eyJhbGciOiJIUzM4NCJ9.eyJzdWIiOiJBYkNkRWYxMjM0NTYiLCJpc3MiOiJIYXJ1Y3V0IiwiaWF0IjoxNzg0NjgyMDAwLCJleHAiOjE3ODQ2ODM4MDAsInR5cGUiOiJBQ0NFU1MiLCJyb2xlIjoiUk9MRV9BRE1JTiIsInN0YXR1cyI6IkFDVElWRSJ9.K7UMwlTgVBlwKGIQw6NwU5fY-Tdh08eNqbnS9ttp4_m6_86mEkRrW_RuVLUiofVY",
                "32, HS256, eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJBYkNkRWYxMjM0NTYiLCJpc3MiOiJIYXJ1Y3V0IiwiaWF0IjoxNzg0NjgyMDAwLCJleHAiOjE3ODQ2ODM4MDAsInR5cGUiOiJBQ0NFU1MiLCJyb2xlIjoiUk9MRV9BRE1JTiIsInN0YXR1cyI6IkFDVElWRSJ9.PJfW3NFX8xApf6kADS6OD6mLtLzDFT_wRlgBGquojho"
        })
        @DisplayName("access 토큰을 읽고, 새로 만드는 토큰도 같은 알고리즘으로 서명한다")
        void readsAccessToken(int secretLength, String algorithm, String issued) throws Exception {
            JwtTokenService service = serviceWith(SECRET.substring(0, secretLength));

            assertThat(service.parse(issued))
                    .isEqualTo(new JwtClaims(PUBLIC_ID, TokenType.ACCESS, UserRole.ROLE_ADMIN, UserStatus.ACTIVE, null));
            String renewed = service.createAccessToken(PUBLIC_ID, UserRole.ROLE_ADMIN, UserStatus.ACTIVE).value();
            assertThat(SignedJWT.parse(renewed).getHeader().getAlgorithm().getName()).isEqualTo(algorithm);
        }

        @Test
        @DisplayName("refresh 토큰의 기기 세션이 이어진다")
        void readsRefreshToken() {
            String issued = "eyJhbGciOiJIUzUxMiJ9.eyJzdWIiOiJBYkNkRWYxMjM0NTYiLCJpc3MiOiJIYXJ1Y3V0IiwiaWF0IjoxNzg0NjgyMDAwLCJleHAiOjE3ODU4OTE2MDAsInR5cGUiOiJSRUZSRVNIIiwic2lkIjoic2Vzc2lvbi0xIn0.WN_y9EMKbygr6HxGB4J-fKv5a4twCuhFEkgOVj_FfnjkKvo4yTKLewZKoWSmny58V5I_sqz6ZPdL03hVjIDwvw";

            assertThat(jwtTokenService.parse(issued))
                    .isEqualTo(new JwtClaims(PUBLIC_ID, TokenType.REFRESH, null, null, "session-1"));
        }
    }

    @Nested
    @DisplayName("서명 방식")
    class Algorithm {

        @Test
        @DisplayName("서명 없는 토큰(alg=none)은 AUTH-011이다")
        void rejectsUnsignedToken() {
            assertInvalid(new PlainJWT(claims("ACCESS", ROLE.name(), STATUS.name()).build()).serialize());
        }

        @Test
        @DisplayName("비밀이 맞아도 우리가 쓰지 않는 알고리즘이면 AUTH-011이다")
        void rejectsAnotherAlgorithm() throws Exception {
            assertInvalid(sign(JWSAlgorithm.HS256, claims("ACCESS", ROLE.name(), STATUS.name())));
        }

        @Test
        @DisplayName("만료가 없는 토큰은 AUTH-011이다 — 영원히 쓰이는 토큰을 받지 않는다")
        void rejectsTokenWithoutExpiry() throws Exception {
            assertInvalid(sign(JWSAlgorithm.HS512, claims("ACCESS", ROLE.name(), STATUS.name()).expirationTime(null)));
        }

        @Test
        @DisplayName("암호화 토큰(JWE)은 풀어 보지 않고 AUTH-011이다")
        void rejectsEncryptedToken() {
            // {"alg":"dir","enc":"A256GCM","zip":"DEF"}
            assertInvalid("eyJhbGciOiJkaXIiLCJlbmMiOiJBMjU2R0NNIiwiemlwIjoiREVGIn0..AAAAAAAAAAAAAAAA.AAAA.AAAAAAAAAAAAAAAAAAAAAA");
        }

        @Test
        @DisplayName("256비트보다 짧은 비밀로는 기동하지 않는다")
        void rejectsShortSecret() {
            assertThatThrownBy(() -> serviceWith("short-secret")).isInstanceOf(IllegalStateException.class);
        }

        private void assertInvalid(String token) {
            assertThatThrownBy(() -> jwtTokenService.parse(token))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(AuthErrorCode.INVALID_TOKEN);
        }
    }

    private static JwtTokenService serviceWith(String secret) {
        return new JwtTokenService(
                new JwtProperties(secret, ACCESS_EXPIRATION, REFRESH_EXPIRATION),
                Clock.fixed(BASE, ZONE)
        );
    }

    private static JwtTokenService serviceAt(Instant instant) {
        return new JwtTokenService(
                new JwtProperties(SECRET, ACCESS_EXPIRATION, REFRESH_EXPIRATION),
                Clock.fixed(instant, ZONE)
        );
    }

    private static JWTClaimsSet rawClaims(String token) throws Exception {
        return SignedJWT.parse(token).getJWTClaimsSet();
    }

    private static String signedWithoutType(String type) throws Exception {
        return signedAccess(type, ROLE.name(), STATUS.name());
    }

    private static String signedAccess(String type, String role, String status) throws Exception {
        return sign(JWSAlgorithm.HS512, claims(type, role, status));
    }

    // null 인 클레임은 토큰에 실리지 않는다
    private static JWTClaimsSet.Builder claims(String type, String role, String status) {
        return new JWTClaimsSet.Builder()
                .subject(PUBLIC_ID)
                .issuer("Harucut")
                .issueTime(Date.from(BASE))
                .expirationTime(Date.from(BASE.plus(ACCESS_EXPIRATION)))
                .claim("type", type)
                .claim("role", role)
                .claim("status", status);
    }

    private static String sign(JWSAlgorithm algorithm, JWTClaimsSet.Builder claims) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(algorithm), claims.build());
        jwt.sign(new MACSigner(SECRET));
        return jwt.serialize();
    }
}
