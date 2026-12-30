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
import static org.mockito.BDDMockito.given;

/*
 * 프로필 이미지의 소유 검사 — 지금 동작을 고정한다(동작을 바꾸지 않는 정리라 운영 코드는 그대로다).
 * UserService.changeProfileImage 는 정규화(S3Keys.normalizeToKey) 뒤 「내 폴더로 시작하는가」만 본다. S3Keys.assertOwnedBy 와 달리
 * .. · // · \\ 를 막지 않는다. S3 는 key 를 불투명 문자열로 다뤄 오늘은 .. 가 해석되지 않는다.
 * 검사를 assertOwnedBy 로 바꾸면 「그대로 저장한다」 시험이 깨진다 — 그때 기대값을 GEN-021 로 고친다.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("UserService.changeProfileImage — 소유 검사의 현재 동작")
class UserProfileImageOwnershipTest {

    @Mock private UserRepository userRepository;
    @Mock private FileStorageService fileStorageService;
    @Mock private UserSubscriptionRepository userSubscriptionRepository;

    private UserService userService;
    private User user;
    private String root;

    @BeforeEach
    void setUp() {
        userService = new UserService(userRepository, fileStorageService, userSubscriptionRepository,
                new PlanPricingProperties(0, 3900, 9900), FixedClockConfig.at(LocalDateTime.of(2026, 12, 1, 12, 0)));
        user = UserFixtures.localUser("user@harucut.com", "encoded");
        given(userRepository.findByPublicId(user.getPublicId())).willReturn(Optional.of(user));
        root = "uploads/users/" + user.getPublicId() + "/";
    }

    @Test
    @DisplayName("[현재 동작] 내 폴더로 시작하면 .. · // · 역슬래시가 든 key 도 받은 그대로 저장한다")
    void traversalLikeKeysUnderOwnPrefixAreStoredAsIs() {
        for (String key : new String[]{root + "../SomeoneElse1/profile/a.png", root + "profile//a.png", root + "profile\\a.png"}) {
            userService.changeProfileImage(user.getPublicId(), key);

            assertThat(user.getProfileImageUrl()).isEqualTo(key);
        }
    }

    @Test
    @DisplayName("[현재 동작] URL 로 감싼 .. 는 정규화(URL path 그대로)된 뒤 같은 검사를 지난다 — 내 폴더로 시작하면 .. 가 든 채 저장된다")
    void urlWrappedTraversalIsStoredAsNormalizedKey() {
        userService.changeProfileImage(user.getPublicId(),
                "https://harucut-test.s3.amazonaws.com/" + root + "../SomeoneElse1/profile/a.png?X-Amz-Signature=abc");

        assertThat(user.getProfileImageUrl()).isEqualTo(root + "../SomeoneElse1/profile/a.png");
    }

    @Test
    @DisplayName("남의 폴더에서 시작해 .. 로 내 폴더를 가리키는 key, 접두사만 같은 폴더, 관리 대상이 아닌 값은 GEN-021 이고 저장하지 않는다")
    void keysNotStartingWithOwnPrefixAreForbidden() {
        String before = user.getProfileImageUrl();
        for (String key : new String[]{"uploads/users/SomeoneElse1/../" + user.getPublicId() + "/profile/a.png",
                "uploads/users/" + user.getPublicId() + "XX/profile/a.png", "static/stickers/heart.png",
                "https://cdn.example.com/heart.png"}) {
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
