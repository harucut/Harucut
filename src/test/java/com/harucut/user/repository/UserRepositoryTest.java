package com.harucut.user.repository;

import com.harucut.config.JpaAuditingConfig;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.entity.User;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.user.enums.Provider;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.autoconfigure.json.AutoConfigureJson;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// @AutoConfigureJson: frame 엔티티의 AttributeConverter가 앱 ObjectMapper를 주입받는데,
// Hibernate는 어떤 엔티티를 쓰든 메타모델 전체를 만들므로 모든 @DataJpaTest에 Jackson이 필요하다
@DataJpaTest
@AutoConfigureJson
@Import({JpaAuditingConfig.class, FixedClockConfig.class})
@ActiveProfiles("test")
class UserRepositoryTest {

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("같은 provider와 email로 두 번 저장하면 DB 제약에 걸린다")
    void rejectsDuplicateProviderAndEmail() {
        userRepository.save(User.localUser("user@harucut.com", "encoded", "하루컷"));
        userRepository.flush();

        User duplicate = User.localUser("user@harucut.com", "encoded2", "다른사람");

        assertThatThrownBy(() -> {
            userRepository.save(duplicate);
            userRepository.flush();
        }).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("getByPublicId 는 그 사용자를 주고, 없으면 404 GEN-031 이다")
    void getByPublicId() {
        User saved = userRepository.saveAndFlush(User.localUser("user@harucut.com", "encoded", "하루컷"));

        assertThat(userRepository.getByPublicId(saved.getPublicId()).getId()).isEqualTo(saved.getId());
        assertCode(() -> userRepository.getByPublicId("no-such-id"), GlobalErrorCode.NOT_FOUND);
    }

    @Test
    @DisplayName("findStateByPublicId 는 엔티티 없이 지금 역할·상태만 준다")
    void findStateByPublicId() {
        User saved = userRepository.saveAndFlush(User.localUser("user@harucut.com", "encoded", "하루컷"));

        UserRepository.AccountState state = userRepository.findStateByPublicId(saved.getPublicId()).orElseThrow();

        assertThat(state.getRole()).isEqualTo(UserRole.ROLE_USER);
        assertThat(state.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(userRepository.findStateByPublicId("no-such-id")).isEmpty();
    }

    @Test
    @DisplayName("existsByProviderAndEmail은 provider가 다르면 false다")
    void existsIsScopedToProvider() {
        userRepository.save(User.localUser("user@harucut.com", "encoded", "하루컷"));
        userRepository.flush();

        assertThat(userRepository.existsByProviderAndEmail(Provider.HARUCUT, "user@harucut.com")).isTrue();
        assertThat(userRepository.existsByProviderAndEmail(Provider.KAKAO, "user@harucut.com")).isFalse();
    }
}