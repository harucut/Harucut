package com.harucut.config;

import com.harucut.booth.exception.BoothErrorCode;
import com.harucut.common.exception.ErrorCode;
import com.harucut.media.exception.MediaErrorCode;
import com.harucut.participant.exception.ParticipantErrorCode;
import com.harucut.result.exception.ResultErrorCode;

import java.util.Arrays;
import java.util.Optional;

/**
 * 행사 체인이 경로로 가르는 자격의 종류 — 어떤 자격을 읽을지({@link EventCredentialFilter}), 없거나 무효일 때 무슨 코드로 답할지
 * ({@link EventSecurityConfig}), 문서에 무엇을 적을지(ApiErrorDocumentationCustomizer)가 모두 이 구분을 따른다.
 */
public enum EventCredentialKind {
    PARTICIPANT("/api/participant/", ParticipantErrorCode.SESSION_INVALID),
    RESULT("/api/public/results", ResultErrorCode.TOKEN_INVALID),
    // 토큰이 없거나 틀려도 닫힌 링크와 같은 코드다 — 링크가 있었는지 새지 않게
    MEDIA_SHARE("/api/public/media-shares", MediaErrorCode.SHARE_CLOSED),
    BOOTH("/api/booth/", BoothErrorCode.DEVICE_UNAVAILABLE);

    private final String pathPrefix;
    private final ErrorCode invalidCode;

    EventCredentialKind(String pathPrefix, ErrorCode invalidCode) {
        this.pathPrefix = pathPrefix;
        this.invalidCode = invalidCode;
    }

    /** 자격이 없거나 무효일 때의 코드 */
    public ErrorCode invalidCode() {
        return invalidCode;
    }

    public static Optional<EventCredentialKind> forPath(String path) {
        return Arrays.stream(values()).filter(kind -> path.startsWith(kind.pathPrefix)).findFirst();
    }
}
