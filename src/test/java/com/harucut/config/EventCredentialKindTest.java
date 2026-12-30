package com.harucut.config;

import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.media.exception.MediaErrorCode;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.result.exception.ResultErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("EventCredentialKind")
class EventCredentialKindTest {

    @Test
    @DisplayName("경로 접두어로 자격 종류를 가른다")
    void forPath() {
        assertThat(EventCredentialKind.forPath("/api/participant/compose-jobs")).contains(EventCredentialKind.PARTICIPANT);
        assertThat(EventCredentialKind.forPath("/api/public/results")).contains(EventCredentialKind.RESULT);
        assertThat(EventCredentialKind.forPath("/api/public/results/download")).contains(EventCredentialKind.RESULT);
        assertThat(EventCredentialKind.forPath("/api/public/media-shares")).contains(EventCredentialKind.MEDIA_SHARE);
        assertThat(EventCredentialKind.forPath("/api/booth/me")).contains(EventCredentialKind.BOOTH);
    }

    @Test
    @DisplayName("자격이 필요 없는 공개 경로·사용자 경로는 어느 종류도 아니다")
    void noKind() {
        assertThat(EventCredentialKind.forPath("/api/public/events/spring")).isEmpty();
        assertThat(EventCredentialKind.forPath("/api/public/booth-pairings/redeem")).isEmpty();
        assertThat(EventCredentialKind.forPath("/api/auth/workspaces")).isEmpty();
        assertThat(EventCredentialKind.forPath("/api/participant")).isEmpty();
        assertThat(EventCredentialKind.forPath("")).isEmpty();
    }

    @Test
    @DisplayName("자격이 없거나 무효일 때의 코드 — 종류마다 제 도메인 코드, 공유 링크는 닫힌 링크와 같은 코드")
    void invalidCodes() {
        assertThat(EventCredentialKind.PARTICIPANT.invalidCode()).isEqualTo(ParticipantErrorCode.SESSION_INVALID);
        assertThat(EventCredentialKind.RESULT.invalidCode()).isEqualTo(ResultErrorCode.TOKEN_INVALID);
        assertThat(EventCredentialKind.MEDIA_SHARE.invalidCode()).isEqualTo(MediaErrorCode.SHARE_CLOSED);
        assertThat(EventCredentialKind.BOOTH.invalidCode()).isEqualTo(BoothErrorCode.DEVICE_UNAVAILABLE);
    }
}
