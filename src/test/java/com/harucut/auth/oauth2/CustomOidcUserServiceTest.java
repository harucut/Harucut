package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("CustomOidcUserService")
class CustomOidcUserServiceTest {

    private static final String PUBLIC_ID = "abc123456789";
    private static final Map<String, Object> CLAIMS = Map.of(
            IdTokenClaimNames.SUB, "kakao-sub-1",
            "email", "user@kakao.com",
            "nickname", "하루컷");

    @Mock
    private SocialLoginService socialLoginService;

    @Mock
    private OAuth2UserService<OidcUserRequest, OidcUser> delegate;

    @Mock
    private KakaoEmailVerifier kakaoEmailVerifier;

    private CustomOidcUserService service;
    private OidcUserRequest request;

    @BeforeEach
    void setUp() {
        service = new CustomOidcUserService(socialLoginService, kakaoEmailVerifier,
                new MockHttpServletRequest(), JsonMapper.builder().build());
        ReflectionTestUtils.setField(service, "delegate", delegate);
        request = new OidcUserRequest(clientRegistration("kakao"), accessToken(), idToken());
    }

    /*
     * 이 테스트가 없어서 버그가 났었다. resolve() 를 호출만 하고 반환값을 버린 채
     * CustomOidcUser(oidcUser, null) 을 돌려주면, Spring 이 곧바로 getAuthorities() 를 불러
     * NPE 가 난다. 구글·카카오가 OIDC 이므로 소셜 로그인 주 경로가 통째로 500 이 된다.
     *
     * OidcUserService 자리에 꽂히므로 반환 타입이 OidcUser 여야 한다.
     * OAuth2User 만 만족하는 객체를 돌려주면 Spring 이 ClassCastException 을 낸다.
     */
    @Test
    @DisplayName("resolve가 돌려준 우리 사용자를, 위임체의 ID 토큰을 그대로 든 OidcUser principal에 싣는다")
    void attachesResolvedUser() {
        givenDelegateReturnsOidcUser();
        givenResolved();

        OidcUser result = service.loadUser(request);

        assertThat(result).isInstanceOf(CustomOidcUser.class);
        assertThat(result.getName()).isEqualTo(PUBLIC_ID);
        assertThat(result.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly(UserRole.ROLE_USER.name());
        assertThat(result.getIdToken().getTokenValue()).isEqualTo("id-token-value");
    }

    /*
     * 카카오 ID 토큰에는 email_verified 가 없다. 회원 번호가 바뀐 계정을 이을 때만 카카오 사용자 정보 API 로
     * 이 로그인의 액세스 토큰과 이메일을 들고 가 확인한다.
     */
    @Test
    @DisplayName("registrationId와 제공자 속성을 그대로 넘기고, 카카오 이메일 인증 확인은 이 로그인의 액세스 토큰과 이메일로 묻는다")
    void kakaoVerificationUsesAccessToken() {
        givenDelegateReturnsOidcUser();
        givenResolved();
        given(kakaoEmailVerifier.isVerified("access-token", "user@kakao.com")).willReturn(true);

        service.loadUser(request);

        ArgumentCaptor<BooleanSupplier> verified = ArgumentCaptor.forClass(BooleanSupplier.class);
        then(socialLoginService).should().resolve(eq("kakao"), eq(CLAIMS), verified.capture());
        assertThat(verified.getValue().getAsBoolean()).isTrue();

        // 답은 카카오가 정한다 — 확인해 주지 않으면 잇지 않는다
        given(kakaoEmailVerifier.isVerified("access-token", "user@kakao.com")).willReturn(false);
        assertThat(verified.getValue().getAsBoolean()).isFalse();
    }

    @Test
    @DisplayName("카카오가 아닌 제공자(구글)는 이메일로 잇지 않는다 — 인증 확인을 묻지도 않는다")
    void nonKakaoNeverRelinks() {
        OidcUserRequest google = new OidcUserRequest(clientRegistration("google"), accessToken(), idToken());
        given(delegate.loadUser(google)).willReturn(
                new DefaultOidcUser(List.of(new SimpleGrantedAuthority("PROVIDER")), idToken()));
        given(socialLoginService.resolve(eq("google"), eq(CLAIMS), any(BooleanSupplier.class)))
                .willReturn(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE));

        service.loadUser(google);

        ArgumentCaptor<BooleanSupplier> verified = ArgumentCaptor.forClass(BooleanSupplier.class);
        then(socialLoginService).should().resolve(eq("google"), eq(CLAIMS), verified.capture());
        assertThat(verified.getValue().getAsBoolean()).isFalse();
        then(kakaoEmailVerifier).shouldHaveNoInteractions();
    }

    @Nested
    @DisplayName("애플 — 첫 로그인 때만 폼으로 오는 user 값에서 이름을 읽는다")
    class AppleName {

        private static final Map<String, Object> APPLE_CLAIMS = Map.of(
                IdTokenClaimNames.SUB, "apple-sub", "email", "relay@privaterelay.appleid.com");

        private final MockHttpServletRequest callback = new MockHttpServletRequest();

        @Test
        @DisplayName("성 + 이름을 공백을 떼고 붙여 name 속성으로 싣는다 — ID 토큰의 클레임은 그대로 둔다")
        void usesLastNameThenFirstName() {
            callback.setParameter("user", """
                    {"name":{"firstName":" 길동 ","lastName":" 홍 "},"email":"relay@privaterelay.appleid.com"}""");

            Map<String, Object> expected = new HashMap<>(APPLE_CLAIMS);
            expected.put("name", "홍길동");
            assertThat(attributesPassedToResolve()).isEqualTo(expected);
        }

        @Test
        @DisplayName("성이나 이름 한쪽만 있으면 있는 쪽만 쓴다")
        void usesWhicheverPartExists() {
            callback.setParameter("user", """
                    {"name":{"firstName":"Gildong"}}""");

            assertThat(attributesPassedToResolve()).containsEntry("name", "Gildong");
        }

        @ParameterizedTest(name = "user={0}")
        @NullSource
        @ValueSource(strings = {
                "",
                "   ",
                "{\"name\":{\"firstName\":\" \",\"lastName\":\"\"}}",
                "{\"email\":\"relay@privaterelay.appleid.com\"}",
                "{\"name\":{\"firstName\":7}}",
                "not-json{"
        })
        @DisplayName("user 가 없거나 비었거나 이름이 없거나 JSON 이 아니면 제공자 속성을 그대로 넘긴다 — 로그인은 막지 않는다")
        void fallsBackToProviderAttributes(String rawUser) {
            if (rawUser != null) {
                callback.setParameter("user", rawUser);
            }

            assertThat(attributesPassedToResolve()).isEqualTo(APPLE_CLAIMS);
        }

        @Test
        @DisplayName("애플이 아닌 제공자는 user 파라미터가 와도 읽지 않는다")
        void otherProvidersIgnoreUserParameter() {
            callback.setParameter("user", """
                    {"name":{"firstName":"길동","lastName":"홍"}}""");
            CustomOidcUserService kakao = new CustomOidcUserService(socialLoginService, kakaoEmailVerifier,
                    callback, JsonMapper.builder().build());
            ReflectionTestUtils.setField(kakao, "delegate", delegate);
            givenDelegateReturnsOidcUser();
            givenResolved();

            kakao.loadUser(request);

            then(socialLoginService).should().resolve(eq("kakao"), eq(CLAIMS), any(BooleanSupplier.class));
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> attributesPassedToResolve() {
            CustomOidcUserService apple = new CustomOidcUserService(socialLoginService, kakaoEmailVerifier,
                    callback, JsonMapper.builder().build());
            ReflectionTestUtils.setField(apple, "delegate", delegate);
            OidcIdToken idToken = new OidcIdToken("apple-id-token", OAuthFixtures.ISSUED_AT, OAuthFixtures.EXPIRES_AT, APPLE_CLAIMS);
            OidcUserRequest appleRequest = new OidcUserRequest(clientRegistration("apple"), accessToken(), idToken);
            given(delegate.loadUser(appleRequest)).willReturn(
                    new DefaultOidcUser(List.of(new SimpleGrantedAuthority("PROVIDER")), idToken));
            given(socialLoginService.resolve(eq("apple"), any(), any(BooleanSupplier.class)))
                    .willReturn(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE));

            apple.loadUser(appleRequest);

            ArgumentCaptor<Map<String, Object>> attributes = ArgumentCaptor.forClass(Map.class);
            ArgumentCaptor<BooleanSupplier> verified = ArgumentCaptor.forClass(BooleanSupplier.class);
            then(socialLoginService).should().resolve(eq("apple"), attributes.capture(), verified.capture());
            // 애플도 이메일로 잇지 않는다
            assertThat(verified.getValue().getAsBoolean()).isFalse();
            then(kakaoEmailVerifier).shouldHaveNoInteractions();
            return attributes.getValue();
        }
    }

    private void givenDelegateReturnsOidcUser() {
        given(delegate.loadUser(request)).willReturn(
                new DefaultOidcUser(List.of(new SimpleGrantedAuthority("PROVIDER")), idToken()));
    }

    private void givenResolved() {
        given(socialLoginService.resolve(eq("kakao"), eq(CLAIMS), any(BooleanSupplier.class)))
                .willReturn(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE));
    }

    private static OidcIdToken idToken() {
        return new OidcIdToken("id-token-value", OAuthFixtures.ISSUED_AT, OAuthFixtures.EXPIRES_AT, CLAIMS);
    }

    private static OAuth2AccessToken accessToken() {
        return OAuthFixtures.accessToken();
    }

    private static ClientRegistration clientRegistration(String registrationId) {
        return OAuthFixtures.clientRegistration(registrationId, IdTokenClaimNames.SUB);
    }
}
