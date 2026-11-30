package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;

import java.util.function.BooleanSupplier;

@Service
@RequiredArgsConstructor
public class CustomOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {

    private final OAuth2UserService<OidcUserRequest, OidcUser> delegate = new OidcUserService();
    private final SocialLoginService socialLoginService;
    private final KakaoEmailVerifier kakaoEmailVerifier;

    @Override
    public @Nullable OidcUser loadUser(OidcUserRequest userRequest) {
        OidcUser oidcUser = delegate.loadUser(userRequest);

        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        AuthenticatedUser authenticatedUser = socialLoginService.resolve(
                registrationId, oidcUser.getAttributes(), emailVerified(registrationId, userRequest, oidcUser));

        return new CustomOidcUser(oidcUser, authenticatedUser);
    }

    /** 제공자가 이 이메일을 인증했다고 확인해 주는가 — 회원 번호가 바뀐 계정을 이메일로 이을 때만 묻는다. */
    private BooleanSupplier emailVerified(String registrationId, OidcUserRequest userRequest, OidcUser oidcUser) {
        return switch (registrationId) {
            case "google" -> () -> Boolean.TRUE.equals(oidcUser.getAttributes().get("email_verified"));
            case "kakao" -> () -> kakaoEmailVerifier.isVerified(
                    userRequest.getAccessToken().getTokenValue(), oidcUser.getEmail());
            default -> () -> false;
        };
    }
}
