package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.oidc.IdTokenClaimNames;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 소셜 로그인 시험이 같이 쓰는 재료 — 제공자가 준 속성, 사용자 정보 요청, 로그인이 끝난 principal */
final class OAuthFixtures {

    static final Instant ISSUED_AT = Instant.parse("2026-01-01T00:00:00Z");
    static final Instant EXPIRES_AT = Instant.parse("2026-01-01T01:00:00Z");
    static final String ACCESS_TOKEN_VALUE = "access-token";
    static final String ID_TOKEN_VALUE = "id-token-value";

    /** principal 의 위임체가 들고 있는 제공자 속성 */
    static final Map<String, Object> DELEGATE_ATTRIBUTES = Map.of(IdTokenClaimNames.SUB, "provider-sub-1");
    // 위임체에는 일부러 우리 것이 아닌 권한을 심는다 — 위임체의 권한을 흘려보내면 이 값이 나와 시험이 잡는다
    private static final List<SimpleGrantedAuthority> DELEGATE_AUTHORITIES =
            List.of(new SimpleGrantedAuthority("ROLE_DELEGATE_ONLY"));

    private OAuthFixtures() {
    }

    // 값이 null 인 속성(제공자가 주지 않은 항목)도 만들 수 있게 HashMap 이다
    static Map<String, Object> googleAttributes(String sub, String email, String name) {
        return oidcAttributes(sub, email, "name", name);
    }

    static Map<String, Object> kakaoAttributes(String sub, String email, String nickname) {
        return oidcAttributes(sub, email, "nickname", nickname);
    }

    /** 네이버는 사용자 정보가 response 안에 한 겹 들어 있다 */
    static Map<String, Object> naverAttributes(String id, String email, String nickname) {
        Map<String, Object> response = new HashMap<>();
        response.put("id", id);
        response.put("email", email);
        response.put("nickname", nickname);
        return Map.of("response", response);
    }

    private static Map<String, Object> oidcAttributes(String sub, String email, String nameKey, String name) {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("sub", sub);
        attributes.put("email", email);
        attributes.put(nameKey, name);
        return attributes;
    }

    static OAuth2AccessToken accessToken() {
        return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, ACCESS_TOKEN_VALUE, ISSUED_AT, EXPIRES_AT);
    }

    /** 사용자 정보 서비스의 위임체는 mock 이라 주소는 쓰이지 않는다 — registrationId 와 이름 속성만 뜻이 있다 */
    static ClientRegistration clientRegistration(String registrationId, String userNameAttribute) {
        return ClientRegistration.withRegistrationId(registrationId)
                .clientId("client-id")
                .clientSecret("client-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/" + registrationId)
                .authorizationUri("https://provider.example/oauth2/authorize")
                .tokenUri("https://provider.example/oauth2/token")
                .userInfoUri("https://provider.example/userinfo")
                .userNameAttributeName(userNameAttribute)
                .scope("email")
                .build();
    }

    /** OAuth2(네이버) 로 로그인이 끝난 principal */
    static CustomOAuth2User oAuth2User(AuthenticatedUser user) {
        return new CustomOAuth2User(
                new DefaultOAuth2User(DELEGATE_AUTHORITIES, DELEGATE_ATTRIBUTES, IdTokenClaimNames.SUB), user);
    }

    /** OIDC(구글·카카오·애플) 로 로그인이 끝난 principal */
    static CustomOidcUser oidcUser(AuthenticatedUser user) {
        OidcIdToken idToken = new OidcIdToken(ID_TOKEN_VALUE, ISSUED_AT, EXPIRES_AT, DELEGATE_ATTRIBUTES);
        return new CustomOidcUser(new DefaultOidcUser(DELEGATE_AUTHORITIES, idToken), user);
    }
}
