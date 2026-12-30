package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("CustomOAuth2UserService")
class CustomOAuth2UserServiceTest {

    private static final String PUBLIC_ID = "abc123456789";

    /* 네이버는 사용자 정보가 response 안에 한 겹 들어 있다. */
    private static final Map<String, Object> ATTRIBUTES = Map.of(
            "resultcode", "00",
            "response", Map.of(
                    "id", "naver-id-1",
                    "email", "user@naver.com",
                    "nickname", "하루컷"));

    @Mock
    private SocialLoginService socialLoginService;

    @Mock
    private OAuth2UserService<OAuth2UserRequest, OAuth2User> delegate;

    private CustomOAuth2UserService service;
    private OAuth2UserRequest request;

    @BeforeEach
    void setUp() {
        service = new CustomOAuth2UserService(socialLoginService);
        ReflectionTestUtils.setField(service, "delegate", delegate);
        request = new OAuth2UserRequest(OAuthFixtures.clientRegistration("naver", "response"), OAuthFixtures.accessToken());
    }

    /*
     * 권한이 위임체가 아니라 AuthenticatedUser 에서 오는 것 자체는 CustomOAuth2UserTest 가 본다 — 여기는 resolve 결과가 실렸는지.
     * 네이버는 ID 토큰을 주지 않는다. OidcUser 로 보이면 없는 ID 토큰을 꺼내려는 코드가 붙을 수 있다.
     */
    @Test
    @DisplayName("registrationId와 중첩된 제공자 속성을 그대로 넘기고, resolve가 돌려준 우리 사용자를 OidcUser가 아닌 principal에 싣는다")
    void attachesResolvedUser() {
        givenDelegateReturnsUser();
        givenResolved();

        OAuth2User result = service.loadUser(request);

        then(socialLoginService).should().resolve("naver", ATTRIBUTES);
        assertThat(result.getName()).isEqualTo(PUBLIC_ID);
        assertThat(result.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly(UserRole.ROLE_USER.name());
        assertThat(result).isNotInstanceOf(OidcUser.class);
    }

    private void givenDelegateReturnsUser() {
        given(delegate.loadUser(request)).willReturn(new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("PROVIDER")), ATTRIBUTES, "response"));
    }

    private void givenResolved() {
        given(socialLoginService.resolve("naver", ATTRIBUTES))
                .willReturn(new AuthenticatedUser(PUBLIC_ID, UserRole.ROLE_USER, UserStatus.ACTIVE));
    }
}
