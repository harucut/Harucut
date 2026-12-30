package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

@Service
@RequiredArgsConstructor
public class CustomOidcUserService implements OAuth2UserService<OidcUserRequest, OidcUser> {

    private final OAuth2UserService<OidcUserRequest, OidcUser> delegate = oidcUserService();
    private final SocialLoginService socialLoginService;
    private final KakaoEmailVerifier kakaoEmailVerifier;
    private final HttpServletRequest request;
    private final ObjectMapper objectMapper;

    private static OidcUserService oidcUserService() {
        OidcUserService service = new OidcUserService();
        service.setOauth2UserService(SocialLoginHttp.userService());
        return service;
    }

    @Override
    public @Nullable OidcUser loadUser(OidcUserRequest userRequest) {
        OidcUser oidcUser = delegate.loadUser(userRequest);

        String registrationId = userRequest.getClientRegistration().getRegistrationId();
        AuthenticatedUser authenticatedUser = socialLoginService.resolve(
                registrationId, profileAttributes(registrationId, oidcUser), emailVerified(registrationId, userRequest, oidcUser));

        return new CustomOidcUser(oidcUser, authenticatedUser);
    }

    /**
     * 제공자가 이 이메일을 인증했다고 확인해 주는가 — 회원 번호가 바뀐 계정을 이메일로 이을 때만 묻는다.
     * <p>
     * 카카오만 잇는다. 카카오 회원 번호는 개발자 앱마다 달라서 앱을 바꾸면 같은 사람이 새 번호로 온다.
     * 구글의 sub 는 프로젝트가 바뀌어도 같아서 이을 일이 없고, 구글은 회사 메일처럼 주인이 바뀐 주소에도
     * email_verified 가 남을 수 있다고 밝힌다 — 그 표시만으로 이으면 남의 계정을 넘겨줄 수 있다.
     */
    private BooleanSupplier emailVerified(String registrationId, OidcUserRequest userRequest, OidcUser oidcUser) {
        if (!"kakao".equals(registrationId)) {
            return () -> false;
        }
        return () -> kakaoEmailVerifier.isVerified(userRequest.getAccessToken().getTokenValue(), oidcUser.getEmail());
    }

    private Map<String, Object> profileAttributes(String registrationId, OidcUser oidcUser) {
        Map<String, Object> attributes = oidcUser.getAttributes();
        if (!"apple".equals(registrationId)) {
            return attributes;
        }

        String rawUser = request.getParameter("user");
        if (rawUser == null || rawUser.isBlank()) {
            return attributes;
        }

        try {
            JsonNode name = objectMapper.readTree(rawUser).path("name");
            String lastName = name.path("lastName").stringValue("").strip();
            String firstName = name.path("firstName").stringValue("").strip();
            String username = lastName + firstName;

            if (username.isEmpty()) {
                return attributes;
            }

            Map<String, Object> profile = new HashMap<>(attributes);
            profile.put("name", username);
            return profile;
        } catch (JacksonException e) {
            return attributes;
        }
    }
}
