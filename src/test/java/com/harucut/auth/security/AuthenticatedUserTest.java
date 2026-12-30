package com.harucut.auth.security;

import com.harucut.auth.jwt.JwtClaims;
import com.harucut.auth.jwt.TokenType;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthenticatedUserTest {

    @Test
    @DisplayName("principal 의 이름은 publicId 다 — 스프링이 인증 이름으로 쓴다")
    void nameIsPublicId() {
        assertThat(new AuthenticatedUser("public-id-1", UserRole.ROLE_USER, UserStatus.ACTIVE).getName()).isEqualTo("public-id-1");
    }

    @Test
    @DisplayName("access 토큰의 클레임을 그대로 옮긴다")
    void fromClaims() {
        JwtClaims claims = new JwtClaims("public-id-1", TokenType.ACCESS, UserRole.ROLE_ADMIN, UserStatus.BLOCKED, null);

        assertThat(AuthenticatedUser.from(claims))
                .isEqualTo(new AuthenticatedUser("public-id-1", UserRole.ROLE_ADMIN, UserStatus.BLOCKED));
    }
}
