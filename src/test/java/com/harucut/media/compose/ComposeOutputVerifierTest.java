package com.harucut.media.compose;

import com.harucut.storage.service.FileStorageService;
import com.harucut.support.ComposeFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

// 출력 계약 2 의 마지막 관문 — 소비자 시험은 이 클래스를 목으로 두므로, 실제 대조 규칙은 여기서만 고정된다
@ExtendWith(MockitoExtension.class)
@DisplayName("ComposeOutputVerifier")
class ComposeOutputVerifierTest {

    private static final String RESULT_KEY = "uploads/users/abc/fourcuts/job-5.jpg";
    private static final String THUMB_KEY = "uploads/users/abc/fourcuts/job-5-thumb.jpg";
    private static final String RESULT_SHA = "UkVT";
    private static final String THUMB_SHA = "VEhVTUI=";

    @Mock
    private FileStorageService fileStorageService;

    @Test
    @DisplayName("통지한 두 체크섬이 저장된 두 체크섬과 모두 같으면 통과한다")
    void bothMatch() {
        given(fileStorageService.sha256Checksum(RESULT_KEY)).willReturn(Optional.of(RESULT_SHA));
        given(fileStorageService.sha256Checksum(THUMB_KEY)).willReturn(Optional.of(THUMB_SHA));

        assertThat(verifier().verified(payload(), result(RESULT_SHA, THUMB_SHA))).isTrue();
    }

    @Test
    @DisplayName("결과의 저장된 체크섬이 다르면 거절한다 — 썸네일은 읽지도 않는다")
    void resultDiffers() {
        given(fileStorageService.sha256Checksum(RESULT_KEY)).willReturn(Optional.of("b3RoZXI="));

        assertThat(verifier().verified(payload(), result(RESULT_SHA, THUMB_SHA))).isFalse();
        then(fileStorageService).should(never()).sha256Checksum(THUMB_KEY);
    }

    @Test
    @DisplayName("결과는 같고 썸네일만 다르면 거절한다 — 서로 다른 실행의 바이트가 섞인 쌍")
    void thumbnailDiffers() {
        given(fileStorageService.sha256Checksum(RESULT_KEY)).willReturn(Optional.of(RESULT_SHA));
        given(fileStorageService.sha256Checksum(THUMB_KEY)).willReturn(Optional.of("b3RoZXI="));

        assertThat(verifier().verified(payload(), result(RESULT_SHA, THUMB_SHA))).isFalse();
    }

    @Test
    @DisplayName("저장된 객체가 없으면(체크섬을 읽을 수 없으면) 거절한다 — 결과만 있거나 둘 다 없거나")
    void missingObject() {
        given(fileStorageService.sha256Checksum(RESULT_KEY)).willReturn(Optional.of(RESULT_SHA), Optional.empty());
        given(fileStorageService.sha256Checksum(THUMB_KEY)).willReturn(Optional.empty());

        assertThat(verifier().verified(payload(), result(RESULT_SHA, THUMB_SHA))).as("결과만 있다").isFalse();
        assertThat(verifier().verified(payload(), result(RESULT_SHA, THUMB_SHA))).as("결과도 없다").isFalse();
    }

    @Test
    @DisplayName("통지에 체크섬이 하나라도 없으면 S3 를 읽지 않고 거절한다 — 응답이 없거나({\"ok\":true} 뿐인 예전 실행), 결과만·썸네일만")
    void notificationWithoutChecksums() {
        assertThat(verifier().verified(payload(), null)).isFalse();
        assertThat(verifier().verified(payload(), result(null, THUMB_SHA))).isFalse();
        assertThat(verifier().verified(payload(), result(RESULT_SHA, null))).isFalse();

        then(fileStorageService).shouldHaveNoInteractions();
    }

    private ComposeOutputVerifier verifier() {
        return new ComposeOutputVerifier(fileStorageService);
    }

    private static ComposeLambdaPayload payload() {
        return new ComposeLambdaPayload("harucut-test", 5L, ComposeFixtures.spec(), ComposeFixtures.SOURCE_KEYS,
                RESULT_KEY, THUMB_KEY, ImageFormat.JPEG, 1, ComposeOutputContract.VERIFIED_PAIR, "fp");
    }

    private static ComposeLambdaResult result(String resultSha256, String thumbnailSha256) {
        return new ComposeLambdaResult(true, resultSha256, thumbnailSha256, 1, ComposeOutputContract.VERIFIED_PAIR, "fp");
    }
}
