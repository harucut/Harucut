package com.harucut.media.entity;

import com.harucut.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("UserMedia")
class UserMediaTest {

    @Test
    @DisplayName("소유자·결과 key·썸네일 key·표시 이름을 그대로 든다 — 썸네일은 없을 수 있다(썸네일 도입 전 행)")
    void holdsGivenValues() {
        User user = User.localUser("owner@harucut.com", "encoded", "소유자");

        UserMedia media = UserMedia.of(user, "uploads/r.jpg", null, "이름.jpg");

        assertThat(media.getUser()).isSameAs(user);
        assertThat(media.getS3Key()).isEqualTo("uploads/r.jpg");
        assertThat(media.getThumbnailKey()).isNull();
        assertThat(media.getDisplayName()).isEqualTo("이름.jpg");

        media.changeDisplayName("새 이름.jpg");
        assertThat(media.getDisplayName()).isEqualTo("새 이름.jpg");
    }

    @Test
    @DisplayName("소유자가 없으면 거부한다 — 보관함 행은 반드시 누군가의 것이다")
    void rejectsNullUser() {
        assertThatThrownBy(() -> UserMedia.of(null, "uploads/r.jpg", null, "이름.jpg"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
