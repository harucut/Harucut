package com.harucut.user.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.storage.service.FileStorageService;
import com.harucut.subscription.config.PlanPricingProperties;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.support.FixedClockConfig;
import com.harucut.support.UserFixtures;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.ArgumentMatchers.any;

/*
 * 프로필 이미지의 소유 검사.
 * UserService.changeProfileImage 는 정규화(S3Keys.normalizeToKey)한 key 를 S3Keys.requireOwnKey 로 본다 — 내 폴더 아래이고 .. · // · \ 가 없어야 한다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("UserService.changeProfileImage — 소유 검사")
class UserProfileImageOwnershipTest {

    @Mock private UserRepository userRepository;
    @Mock private FileStorageService fileStorageService;
    @Mock private UserSubscriptionRepository userSubscriptionRepository;

    private UserService userService;
    private User user;
    private String root;

    @BeforeEach
    void setUp() {
        // getByPublicId 는 findByPublicId 위의 기본 메서드다 — 목이 null 을 돌려주지 않게 실제 구현을 쓴다
        lenient().when(userRepository.getByPublicId(any())).thenCallRealMethod();
        userService = new UserService(userRepository, fileStorageService, userSubscriptionRepository,
                new PlanPricingProperties(0, 3900, 9900), FixedClockConfig.at(LocalDateTime.of(2026, 12, 1, 12, 0)));
        user = UserFixtures.localUser("user@harucut.com", "encoded");
        lenient().when(userRepository.findByPublicId(user.getPublicId())).thenReturn(Optional.of(user));
        root = "uploads/users/" + user.getPublicId() + "/";
    }

    @Test
    @DisplayName("남의 폴더에서 시작해 .. 로 내 폴더를 가리키는 key, 접두사만 같은 폴더, 관리 대상이 아닌 값, 내 폴더로 시작해도 .. · // · 역슬래시가 든 key(URL 로 감싼 것 포함)는 GEN-021 이고 저장하지 않는다")
    void keysNotStartingWithOwnPrefixAreForbidden() {
        String before = user.getProfileImageUrl();
        for (String key : new String[]{"uploads/users/SomeoneElse1/../" + user.getPublicId() + "/profile/a.png",
                "uploads/users/" + user.getPublicId() + "XX/profile/a.png", "static/stickers/heart.png",
                "https://cdn.example.com/heart.png",
                root + "../SomeoneElse1/profile/a.png", root + "profile//a.png", root + "profile\\a.png",
                "https://harucut-test.s3.amazonaws.com/" + root + "../SomeoneElse1/profile/a.png?X-Amz-Signature=abc"}) {
            assertThatThrownBy(() -> userService.changeProfileImage(user.getPublicId(), key)).as(key)
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.FORBIDDEN);
        }
        assertThat(user.getProfileImageUrl()).isEqualTo(before);
    }

    @Test
    @DisplayName("빈 값·경로 없는 URL 은 소유 검사 전에 GEN-002 다")
    void unusableInputIsInvalid() {
        for (String key : new String[]{"  ", "https://harucut-test.s3.amazonaws.com/"}) {
            assertThatThrownBy(() -> userService.changeProfileImage(user.getPublicId(), key)).as(key)
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
        }
    }
}
