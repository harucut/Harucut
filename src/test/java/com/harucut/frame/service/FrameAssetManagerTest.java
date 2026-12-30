package com.harucut.frame.service;

import com.harucut.frame.enums.ComponentType;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("FrameAssetManager")
class FrameAssetManagerTest {

    private static final String OWNER = "AbCdEf12Gh";
    private static final String KEY = "uploads/users/" + OWNER + "/components/photo1.png";
    private static final String MANAGED_URL =
            "https://harucut-test.s3.ap-northeast-2.amazonaws.com/" + KEY + "?X-Amz-Signature=abc";
    private static final String EXTERNAL_URL = "https://cdn.example.com/stickers/heart.png";
    private static final String PRESIGNED = "https://harucut-test.s3.amazonaws.com/presigned";

    @Mock
    private FileStorageService fileStorageService;

    @Mock
    private S3Deleter s3Deleter;

    private FrameAssetManager assetManager;

    @BeforeEach
    void setUp() {
        assetManager = new FrameAssetManager(fileStorageService, s3Deleter);
    }

    @Nested
    @DisplayName("normalizeSource — 저장 방향")
    class Normalize {

        @Test
        @DisplayName("PHOTO의 presigned URL은 순수 key로 정규화된다")
        void photoUrlBecomesKey() {
            assertThat(assetManager.normalizeSource(ComponentType.PHOTO, MANAGED_URL, OWNER)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("PHOTO여도 외부 URL은 건드리지 않는다")
        void photoExternalUrlUntouched() {
            assertThat(assetManager.normalizeSource(ComponentType.PHOTO, EXTERNAL_URL, OWNER))
                    .isEqualTo(EXTERNAL_URL);
        }

        @Test
        @DisplayName("STICKER는 정적 자산 경로라 앞 슬래시까지 그대로 보존된다")
        void stickerUntouched() {
            // PHOTO였다면 앞 슬래시가 떼졌을 입력 — 타입 분기가 실제로 보호하는 것을 고정
            assertThat(assetManager.normalizeSource(ComponentType.STICKER, "/static/stickers/heart.png", OWNER))
                    .isEqualTo("/static/stickers/heart.png");
        }

        @Test
        @DisplayName("TEXT의 source는 본문 텍스트라 절대 손대지 않는다")
        void textUntouched() {
            // URI로 파싱하면 죽는 입력 — 파싱 자체를 안 한다는 증명
            assertThat(assetManager.normalizeSource(ComponentType.TEXT, "봄 여행 🌸 4컷", OWNER))
                    .isEqualTo("봄 여행 🌸 4컷");
        }

        @Test
        @DisplayName("배경·프리뷰용 normalizeImageKey도 URL을 key로 만든다")
        void imageKeyNormalized() {
            assertThat(assetManager.normalizeImageKey(MANAGED_URL, OWNER)).isEqualTo(KEY);
        }
    }

    @Nested
    @DisplayName("resolveSource — 응답 방향")
    class Resolve {

        @Test
        @DisplayName("PHOTO의 관리 key는 presigned GET URL로 바뀐다")
        void photoManagedKeyPresigned() {
            given(fileStorageService.generatePresignedGetUrl(KEY)).willReturn(PRESIGNED);

            assertThat(assetManager.resolveSource(ComponentType.PHOTO, KEY)).isEqualTo(PRESIGNED);
        }

        @Test
        @DisplayName("PHOTO여도 외부 URL은 서명 없이 그대로 나간다")
        void photoExternalNotPresigned() {
            assertThat(assetManager.resolveSource(ComponentType.PHOTO, EXTERNAL_URL))
                    .isEqualTo(EXTERNAL_URL);
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("TEXT는 스토리지에 아예 묻지 않는다")
        void textNotPresigned() {
            assertThat(assetManager.resolveSource(ComponentType.TEXT, "봄 여행 🌸"))
                    .isEqualTo("봄 여행 🌸");
            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("URL이 저장된 레거시 행도 재정규화 후 서명된다 — 읽기의 방어선")
        void legacyStoredUrlStillPresigned() {
            given(fileStorageService.generatePresignedGetUrl(KEY)).willReturn(PRESIGNED);

            assertThat(assetManager.resolveImageSource(MANAGED_URL)).isEqualTo(PRESIGNED);
        }
    }

    @Test
    @DisplayName("deleteLater 는 key 마다 2시간 뒤 삭제로 맡긴다 — 끝나지 않은 합성이 읽을 시간")
    void holdsInUseKeysForTwoHours() {
        assetManager.deleteLater(List.of(KEY, "uploads/users/" + OWNER + "/components/photo2.png"));

        then(s3Deleter).should().holdForUpload(KEY, Duration.ofHours(2));
        then(s3Deleter).should().holdForUpload("uploads/users/" + OWNER + "/components/photo2.png", Duration.ofHours(2));
        then(s3Deleter).shouldHaveNoMoreInteractions();
    }

    // 거르기·발행 검증은 S3DeleterTest로 이사했다 — 여기는 위임만 확인한다
    @Test
    @DisplayName("deleteAfterCommit은 storage 공용 부품에 그대로 위임한다")
    void delegatesToS3Deleter() {
        List<String> keys = List.of(KEY, EXTERNAL_URL);

        assetManager.deleteAfterCommit(keys);

        then(s3Deleter).should().deleteAfterCommit(keys);
    }
}
