package com.harucut.auth.oauth2;

import com.harucut.auth.security.AuthenticatedUser;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.event.UserRegisterEvent;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class SocialLoginServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private SocialLoginService service;

    @BeforeEach
    void setUp() {
        service = new SocialLoginService(userRepository, eventPublisher, Clock.systemDefaultZone());
    }

    @Nested
    @DisplayName("이미 가입한 사용자")
    class ExistingUser {

        @Test
        @DisplayName("providerId로 찾은 사용자의 publicId를 돌려준다 — 다시 저장하지 않고 가입 이벤트도 발행하지 않는다")
        void reusesUser() {
            User existing = kakaoUser();
            given(userRepository.findByProviderAndProviderId(Provider.KAKAO, "kakao-sub-1"))
                    .willReturn(Optional.of(existing));

            AuthenticatedUser result = service.resolve("kakao", kakaoAttributes());

            assertThat(result.publicId()).isEqualTo(existing.getPublicId());
            then(userRepository).should(never()).save(any(User.class));
            then(eventPublisher).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("처음 로그인하는 사용자")
    class NewUser {

        /*
         * 가입 이벤트가 BASIC 구독 생성으로 이어진다(SubscriptionProvisioningListener).
         * 발행이 빠지면 소셜 유저만 구독 행이 없는 상태로 돌아간다.
         */
        @Test
        @DisplayName("제공자가 준 값으로 비밀번호 없이 가입시키고 UserRegisterEvent를 발행한다")
        void registersWithProviderValues() {
            givenNoKakaoUser();
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes());

            User saved = savedUser();
            assertThat(saved)
                    .extracting(User::getProvider, User::getProviderId, User::getEmail, User::getUsername)
                    .containsExactly(Provider.KAKAO, "kakao-sub-1", "user@kakao.com", "하루컷");
            assertThat(saved.getPassword()).isNull();
            then(eventPublisher).should().publishEvent(any(UserRegisterEvent.class));
        }

        @Test
        @DisplayName("네이버는 중첩된 response에서 식별자를 꺼내 가입시킨다")
        void naverNestedResponse() {
            given(userRepository.findByProviderAndProviderId(Provider.NAVER, "naver-id-1"))
                    .willReturn(Optional.empty());
            givenSaveReturnsArgument();

            service.resolve("naver", naverAttributes());

            assertThat(savedUser().getProviderId()).isEqualTo("naver-id-1");
        }

    }

    @Nested
    @DisplayName("필수 정보가 없을 때")
    class MissingRequiredInfo {

        @Test
        @DisplayName("providerId가 없으면 OAuth2AuthenticationException을 던지고 DB를 아예 건드리지 않는다")
        void missingProviderId() {
            assertThatThrownBy(() -> service.resolve("kakao", OAuthFixtures.kakaoAttributes(null, "user@kakao.com", "하루컷")))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(e -> ((OAuth2AuthenticationException) e).getError().getErrorCode())
                    .isEqualTo("missing_required_user_info");

            then(userRepository).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("동시 가입")
    class ConcurrentRegistration {

        @Test
        @DisplayName("제약 위반을 OAuth2AuthenticationException으로 바꾸고 가입 이벤트를 발행하지 않는다")
        void translatesConstraintViolation() {
            givenNoKakaoUser();
            given(userRepository.save(any(User.class)))
                    .willThrow(new DataIntegrityViolationException("uk_users_provider_provider_id"));

            assertThatThrownBy(() -> service.resolve("kakao", kakaoAttributes()))
                    .isInstanceOf(OAuth2AuthenticationException.class)
                    .extracting(e -> ((OAuth2AuthenticationException) e).getError().getErrorCode())
                    .isEqualTo("concurrent_registration");

            then(eventPublisher).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("등록되지 않은 제공자")
    class UnknownProvider {

        @Test
        @DisplayName("모르는 registrationId면 예외를 던진다")
        void unknownRegistrationId() {
            assertThatThrownBy(() -> service.resolve("line", kakaoAttributes()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("옛 로그인 앱으로 가입해 회원 번호가 바뀐 사용자")
    class ChangedProviderId {

        /** 옛 로그인 앱 시절(이전 2026-11-22)에 가입한 카카오 계정. */
        private User oldAppUser(String email) {
            User user = User.socialUser(Provider.KAKAO, "old-app-sub", email, "하루컷");
            ReflectionTestUtils.setField(user, "createdAt", SocialLoginService.RELINK_CUTOFF.minusDays(30));
            return user;
        }

        // 2026-11-30 보안 점검 — 새 앱 이후 가입한 계정은 이을 까닭이 없다. 넘겨받은 메일 주소로 남의 계정에 들어가는 길을 막는다.
        @Test
        @DisplayName("새 로그인 앱 이후에 가입한 계정은 이메일이 같아도 잇지 않는다")
        void doesNotRelinkAccountsJoinedAfterCutover() {
            User recent = User.socialUser(Provider.KAKAO, "other-sub", "user@kakao.com", "하루컷");
            ReflectionTestUtils.setField(recent, "createdAt", SocialLoginService.RELINK_CUTOFF.plusDays(1));
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(recent));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(recent.getProviderId()).isEqualTo("other-sub");
        }

        // Codex 리뷰 #78 — 한 번 이은 계정은 다시 잇지 않는다. 나중에 그 이메일을 넘겨받은 사람이 새 카카오 계정으로 들어오는 길
        @Test
        @DisplayName("이미 한 번 이은 옛 앱 계정은 다른 회원 번호로 다시 잇지 않는다")
        void relinksOnlyOnce() {
            User existing = oldAppUser("user@kakao.com");
            existing.relinkProviderId("first-new-sub", SocialLoginService.RELINK_CUTOFF.plusDays(1));
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(existing));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(existing.getProviderId()).isEqualTo("first-new-sub");
        }

        // DB 콜레이션은 악센트를 가리지 않아 모양만 비슷한 주소로도 계정이 찾아진다.
        @Test
        @DisplayName("DB 가 같다고 본 주소라도 글자가 다르면 잇지 않는다")
        void doesNotRelinkLookalikeAddress() {
            User existing = oldAppUser("user@kakào.com");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(existing));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(existing.getProviderId()).isEqualTo("old-app-sub");
        }

        @Test
        @DisplayName("가입 시각을 모르는 계정은 잇지 않는다")
        void doesNotRelinkAccountWithUnknownJoinTime() {
            User existing = User.socialUser(Provider.KAKAO, "old-app-sub", "user@kakao.com", "하루컷");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(existing));
            givenSaveReturnsArgument();
            BooleanSupplier emailVerified = mock(BooleanSupplier.class);

            service.resolve("kakao", kakaoAttributes(), emailVerified);

            assertThat(existing.getProviderId()).isEqualTo("old-app-sub");
            then(emailVerified).shouldHaveNoInteractions();
            then(userRepository).should().save(any(User.class));
        }

        @Test
        @DisplayName("옛 앱 전환 시각 바로 앞에 가입한 계정까지만 잇는다 — 그 시각에 가입한 계정은 잇지 않는다")
        void cutoffIsExclusive() {
            User justBefore = oldAppUser("user@kakao.com");
            ReflectionTestUtils.setField(justBefore, "createdAt", SocialLoginService.RELINK_CUTOFF.minusNanos(1));
            User atCutoff = oldAppUser("user@kakao.com");
            ReflectionTestUtils.setField(atCutoff, "createdAt", SocialLoginService.RELINK_CUTOFF);
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com"))
                    .willReturn(Optional.of(justBefore), Optional.of(atCutoff));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> true);
            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(justBefore.getProviderId()).isEqualTo("kakao-sub-1");
            assertThat(atCutoff.getProviderId()).isEqualTo("old-app-sub");
        }

        @Test
        @DisplayName("찾은 계정에 저장된 주소가 없으면 잇지 않는다")
        void doesNotRelinkAccountWithoutStoredAddress() {
            User existing = oldAppUser(null);
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(existing));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(existing.getProviderId()).isEqualTo("old-app-sub");
        }

        @Test
        @DisplayName("대소문자만 다른 주소는 같은 주소로 보고 잇는다")
        void relinksCaseInsensitively() {
            User existing = oldAppUser("User@Kakao.com");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com")).willReturn(Optional.of(existing));

            service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(existing.getProviderId()).isEqualTo("kakao-sub-1");
        }

        @Test
        @DisplayName("제공자가 이메일을 주지 않으면 이메일로 찾지도 않고 바로 가입시킨다")
        void noEmailSkipsLookup() {
            given(userRepository.findByProviderAndProviderId(Provider.KAKAO, "kakao-sub-1")).willReturn(Optional.empty());
            givenSaveReturnsArgument();
            BooleanSupplier emailVerified = mock(BooleanSupplier.class);

            service.resolve("kakao", OAuthFixtures.kakaoAttributes("kakao-sub-1", null, "하루컷"), emailVerified);

            then(userRepository).should(never()).findByProviderAndEmail(any(), any());
            then(emailVerified).shouldHaveNoInteractions();
            then(userRepository).should().save(any(User.class));
        }

        @Test
        @DisplayName("같은 제공자·이메일 계정에 새 회원 번호를 잇고 그 계정으로 로그인한다")
        void relinksExistingAccount() {
            User existing = oldAppUser("user@kakao.com");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com"))
                    .willReturn(Optional.of(existing));

            AuthenticatedUser result = service.resolve("kakao", kakaoAttributes(), () -> true);

            assertThat(result.publicId()).isEqualTo(existing.getPublicId());
            assertThat(existing.getProviderId()).isEqualTo("kakao-sub-1");
            assertThat(existing.wasProviderRelinked()).isTrue();
        }

        @Test
        @DisplayName("새로 가입시키지 않고 가입 이벤트도 내지 않는다")
        void doesNotRegister() {
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com"))
                    .willReturn(Optional.of(oldAppUser("user@kakao.com")));

            service.resolve("kakao", kakaoAttributes(), () -> true);

            then(userRepository).should(never()).save(any(User.class));
            then(eventPublisher).should(never()).publishEvent(any());
        }

        @Test
        @DisplayName("제공자가 이메일 인증을 확인해 주지 않으면 잇지 않고 옛 계정도 바꾸지 않는다")
        void unverifiedEmailIsNotLinked() {
            User existing = oldAppUser("user@kakao.com");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com"))
                    .willReturn(Optional.of(existing));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> false);

            assertThat(existing.getProviderId()).isEqualTo("old-app-sub");
            then(userRepository).should().save(any(User.class));
        }

        @Test
        @DisplayName("인증 여부를 주지 않는 경로(두 인자 resolve — 네이버)는 잇지 않는다")
        void twoArgResolveDoesNotLink() {
            User existing = oldAppUser("user@kakao.com");
            givenNoKakaoUser();
            given(userRepository.findByProviderAndEmail(Provider.KAKAO, "user@kakao.com"))
                    .willReturn(Optional.of(existing));
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes());

            assertThat(existing.getProviderId()).isEqualTo("old-app-sub");
        }

        @Test
        @DisplayName("같은 이메일 계정이 없으면 인증 여부를 묻지 않는다")
        void doesNotAskVerificationWithoutCandidate() {
            givenNoKakaoUser();
            givenSaveReturnsArgument();

            service.resolve("kakao", kakaoAttributes(), () -> {
                throw new AssertionError("묻지 않아야 한다");
            });

            then(userRepository).should().save(any(User.class));
        }
    }

    private void givenNoKakaoUser() {
        given(userRepository.findByProviderAndProviderId(Provider.KAKAO, "kakao-sub-1"))
                .willReturn(Optional.empty());
    }

    private void givenSaveReturnsArgument() {
        given(userRepository.save(any(User.class))).willAnswer(invocation -> invocation.getArgument(0));
    }

    private User savedUser() {
        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        then(userRepository).should().save(captor.capture());
        return captor.getValue();
    }

    private static User kakaoUser() {
        return User.socialUser(Provider.KAKAO, "kakao-sub-1", "user@kakao.com", "하루컷");
    }

    private static Map<String, Object> kakaoAttributes() {
        return OAuthFixtures.kakaoAttributes("kakao-sub-1", "user@kakao.com", "하루컷");
    }

    private static Map<String, Object> naverAttributes() {
        return OAuthFixtures.naverAttributes("naver-id-1", "user@naver.com", "하루컷");
    }
}
