package com.harucut.auth.oauth2.app;

import com.harucut.auth.cookie.CookieManager;
import com.harucut.auth.dto.LoginResult;
import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.jwt.IssuedToken;
import com.harucut.auth.service.AuthTokenIssuer;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.auth.service.RefreshTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.utils.OpaqueTokens;
import com.harucut.support.AuthTestObjects;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import static com.harucut.auth.oauth2.app.AppLoginFixtures.CHALLENGE;
import static com.harucut.auth.oauth2.app.AppLoginFixtures.VERIFIER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

@DisplayName("앱 로그인 — 일회용 코드·PKCE 교환")
class AppLoginServiceTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final JwtTokenService jwtTokenService = mock(JwtTokenService.class);
    private final RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);
    private AppLoginService service;
    private User user;

    @BeforeEach
    void setUp() {
        given(redis.opsForValue()).willReturn(values);
        service = new AppLoginService(new AppLoginCodeRepository(redis), userRepository,
                new AuthTokenIssuer(jwtTokenService, refreshTokenService, AuthTestObjects.cookieManager()));
        user = UserFixtures.localUser("app@harucut.com", "e", UserStatus.ACTIVE, UserRole.ROLE_USER);
        given(userRepository.findByPublicId(user.getPublicId())).willReturn(Optional.of(user));
        given(jwtTokenService.createAccessToken(user.getPublicId(), UserRole.ROLE_USER, UserStatus.ACTIVE))
                .willReturn(new IssuedToken("access", Duration.ofMinutes(30)));
        given(jwtTokenService.createRefreshToken(user.getPublicId())).willReturn(new IssuedToken("refresh", Duration.ofDays(14)));
    }

    @Test
    @DisplayName("코드는 해시만 키로 60초 저장한다 — 원문 코드는 Redis 에 없다")
    void issueStoresHashOnly() {
        String code = service.issue(user.getPublicId(), CHALLENGE);

        // 돌려준 코드의 해시가 키다 — 앱이 받은 그 코드로만 꺼낼 수 있다
        assertThat(code).isNotBlank();
        then(values).should().set("oauth2:app:code:" + OpaqueTokens.hash(code), user.getPublicId() + " " + CHALLENGE, Duration.ofSeconds(60));
        then(values).should(never()).set(eq("oauth2:app:code:" + code), anyString(), eq(Duration.ofSeconds(60)));
    }

    @Test
    @DisplayName("코드를 받은 뒤 정지됐어도 교환은 된다 — 상태는 BLOCKED, 지금 값이 토큰에 실린다")
    void exchangeBlocked() {
        given(values.getAndDelete(startsWith("oauth2:app:code:"))).willReturn(user.getPublicId() + " " + CHALLENGE);
        user.block(LocalDateTime.now());
        given(jwtTokenService.createAccessToken(user.getPublicId(), UserRole.ROLE_USER, UserStatus.BLOCKED))
                .willReturn(new IssuedToken("blocked-access", Duration.ofMinutes(30)));

        LoginResult result = service.exchange("code", VERIFIER);

        assertThat(result.userStatus()).isEqualTo(UserStatus.BLOCKED);
        assertThat(result.cookies().accessTokenCookie().getValue()).isEqualTo("blocked-access");
        assertThat(result.cookies().refreshTokenCookie().getValue()).isEqualTo("refresh");
    }

    @Test
    @DisplayName("코드·맞는 verifier 면 이메일 로그인과 같은 두 쿠키와 상태, 리프레시 토큰 저장")
    void exchange() {
        given(values.getAndDelete(startsWith("oauth2:app:code:"))).willReturn(user.getPublicId() + " " + CHALLENGE);

        LoginResult result = service.exchange("code", VERIFIER);

        assertThat(result.cookies().accessTokenCookie().getName()).isEqualTo(CookieManager.ACCESS_TOKEN);
        assertThat(result.cookies().accessTokenCookie().getValue()).isEqualTo("access");
        assertThat(result.cookies().refreshTokenCookie().getValue()).isEqualTo("refresh");
        assertThat(result.userStatus()).isEqualTo(UserStatus.ACTIVE);
        then(refreshTokenService).should().save(eq(user.getPublicId()), any());
    }

    @Test
    @DisplayName("verifier 가 틀리면 AUTH-041 — 코드는 이미 꺼내 지웠다(다시 시도할 수 없다), 토큰을 만들지 않는다")
    void wrongVerifier() {
        given(values.getAndDelete(startsWith("oauth2:app:code:"))).willReturn(user.getPublicId() + " " + CHALLENGE, (String) null);

        assertThatThrownBy(() -> service.exchange("code", VERIFIER.replace('d', 'e')))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(AuthErrorCode.APP_LOGIN_CODE_INVALID);
        assertThatThrownBy(() -> service.exchange("code", VERIFIER))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(AuthErrorCode.APP_LOGIN_CODE_INVALID);
        then(jwtTokenService).should(never()).createRefreshToken(anyString());
    }

    @Test
    @DisplayName("없거나 만료된 코드도 같은 AUTH-041")
    void unknownCode() {
        assertThatThrownBy(() -> service.exchange("nope", VERIFIER))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(AuthErrorCode.APP_LOGIN_CODE_INVALID);
    }

    @Test
    @DisplayName("코드를 받은 뒤 계정이 사라졌으면 같은 AUTH-041 이고 토큰을 만들지 않는다")
    void userGoneAfterIssue() {
        given(values.getAndDelete(startsWith("oauth2:app:code:"))).willReturn("gone-public-id " + CHALLENGE);
        given(userRepository.findByPublicId("gone-public-id")).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.exchange("code", VERIFIER))
                .isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(AuthErrorCode.APP_LOGIN_CODE_INVALID);
        then(jwtTokenService).shouldHaveNoInteractions();
        then(refreshTokenService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("S256 은 RFC 7636 — base64url(SHA-256(verifier)), 패딩 없음")
    void s256() {
        assertThat(AppLoginService.s256(VERIFIER)).isEqualTo(CHALLENGE);
    }
}
