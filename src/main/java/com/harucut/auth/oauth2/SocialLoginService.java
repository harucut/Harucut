package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.event.UserRegisterEvent;
import com.harucut.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class SocialLoginService {

    private static final String MISSING_USER_INFO = "missing_required_user_info";
    private static final String CONCURRENT_REGISTRATION = "concurrent_registration";

    private final UserRepository userRepository;
    private final ApplicationEventPublisher eventPublisher;

    /** 제공자가 이메일 인증을 확인해 주지 않는 경로(네이버) — 회원 번호가 바뀌어도 이메일로 잇지 않는다. */
    @Transactional
    public AuthenticatedUser resolve(String registrationId, Map<String, Object> attributes) {
        return resolve(registrationId, attributes, () -> false);
    }

    /**
     * @param emailVerified 제공자가 이 이메일을 인증했다고 확인해 주는가. 회원 번호로 계정을 못 찾았을 때만 부른다.
     */
    @Transactional
    public AuthenticatedUser resolve(String registrationId, Map<String, Object> attributes, BooleanSupplier emailVerified) {
        Provider provider = Provider.from(registrationId);
        ProviderUser providerUser = ProviderUser.from(provider, attributes);

        requireIdentity(providerUser);

        User user = userRepository.findByProviderAndProviderId(provider, providerUser.providerId())
                .or(() -> relinkByEmail(providerUser, emailVerified))
                .orElseGet(() -> register(providerUser));

        return new AuthenticatedUser(user.getPublicId(), user.getUserRole(), user.getUserStatus());
    }

    private void requireIdentity(ProviderUser providerUser) {
        if (providerUser.providerId() == null) {
            throw missing(providerUser, "제공자 식별자(providerId)가 없다");
        }
    }

    /**
     * 같은 제공자·같은 이메일로 이미 가입한 사람이 다른 회원 번호로 들어온 경우 — 그 계정에 새 번호를 잇는다.
     *
     * 카카오·네이버의 회원 번호는 개발자 앱마다 다르다. 2026-11-22 로그인 앱을 하루컷 소유로 새로 만들면서
     * 옛 앱으로 가입한 사람이 새 번호로 들어오게 됐고, 새로 가입하려다 uk_users_provider_email 에 걸려 로그인이 막혔다.
     * 제공자가 이메일을 인증했다고 확인해 줄 때만 잇는다 — 인증되지 않은 이메일로는 남의 계정을 가져갈 수 있다.
     */
    private Optional<User> relinkByEmail(ProviderUser providerUser, BooleanSupplier emailVerified) {
        if (providerUser.email() == null) {
            return Optional.empty();
        }
        return userRepository.findByProviderAndEmail(providerUser.provider(), providerUser.email())
                .filter(SocialLoginService::joinedWithOldApp)
                .filter(user -> !user.wasProviderRelinked())
                .filter(user -> sameAddress(user.getEmail(), providerUser.email()))
                .filter(user -> emailVerified.getAsBoolean())
                .map(user -> {
                    log.info("[social-login] 회원 번호가 바뀐 계정을 잇는다. provider={}, userId={}",
                            providerUser.provider(), user.getId());
                    user.relinkProviderId(providerUser.providerId(), LocalDateTime.now());
                    return user;
                });
    }

    /**
     * 옛 로그인 앱 시절에 가입한 계정만 잇는다(2026-11-30 보안 점검).
     *
     * 잇는 까닭은 앱을 새로 만들며 회원 번호가 바뀐 것 하나다. 그 뒤에 가입한 계정은 처음부터 새 번호라 이을 일이 없다 —
     * 그런데도 이메일만 같으면 잇는다면, 쓰던 메일 주소를 넘겨받은 다른 사람(회사 메일·재할당된 주소)이 그 주소로 카카오를
     * 인증해 남의 하루컷 계정에 들어갈 수 있다. 가입 시각을 모르면 잇지 않는다. 이은 계정은 다시 잇지 않는다(V40, Codex 리뷰 #78).
     */
    static final LocalDateTime RELINK_CUTOFF = LocalDateTime.of(2026, 11, 23, 0, 0);

    private static boolean joinedWithOldApp(User user) {
        return user.getCreatedAt() != null && user.getCreatedAt().isBefore(RELINK_CUTOFF);
    }

    /**
     * 같은 주소인가 — DB 비교(utf8mb4_unicode_ci)는 악센트를 가리지 않아 `user@kakào.com` 으로도 `user@kakao.com` 계정이
     * 찾아진다. 잇기 전에 대소문자만 무시하고 글자 그대로 다시 견준다.
     */
    private static boolean sameAddress(String registered, String incoming) {
        return registered != null && registered.equalsIgnoreCase(incoming);
    }

    private User register(ProviderUser providerUser) {
        User user = User.socialUser(providerUser.provider(), providerUser.providerId(), providerUser.email(), providerUser.username());

        try {
            user = userRepository.save(user);
        } catch (DataIntegrityViolationException e) {
            log.warn("[social-login] 가입 중 제약 위반. provider={}, providerId={}",
                    providerUser.provider(), providerUser.providerId(), e);
            throw new OAuth2AuthenticationException(
                    new OAuth2Error(CONCURRENT_REGISTRATION), e.getMessage(), e
            );
        }

        eventPublisher.publishEvent(new UserRegisterEvent(user.getId()));

        return user;
    }

    private OAuth2AuthenticationException missing(ProviderUser providerUser, String reason) {
        log.warn("[social-login] 필수 정보 누락. provider={}, providerId={}, reason={}",
                providerUser.provider(), providerUser.providerId(), reason);
        return new OAuth2AuthenticationException(new OAuth2Error(MISSING_USER_INFO), reason);
    }
}
