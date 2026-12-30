package com.harucut.user.repository;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.JpaAuditingConfig;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.autoconfigure.json.AutoConfigureJson;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureJson
@Import({JpaAuditingConfig.class, FixedClockConfig.class})
@ActiveProfiles("test")
@DisplayName("UserRepository.getByPublicId — 서비스들이 함께 쓰는 「로그인한 사용자 읽기」")
class UserRepositoryGetByPublicIdTest {

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("있는 public id 면 그 사용자를 돌려준다")
    void found() {
        User saved = userRepository.saveAndFlush(User.localUser("a@harucut.com", "e", "가"));
        userRepository.saveAndFlush(User.localUser("b@harucut.com", "e", "나"));

        User found = userRepository.getByPublicId(saved.getPublicId());

        assertThat(found.getId()).isEqualTo(saved.getId());
        assertThat(found.getEmail()).isEqualTo("a@harucut.com");
    }

    @Test
    @DisplayName("없는 public id 면 404 GEN-031 — null 을 돌려주지 않는다")
    void missing() {
        userRepository.saveAndFlush(User.localUser("a@harucut.com", "e", "가"));

        assertThatThrownBy(() -> userRepository.getByPublicId("no-such-user"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.NOT_FOUND));
    }
}
