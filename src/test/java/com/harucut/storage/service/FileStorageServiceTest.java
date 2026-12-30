package com.harucut.storage.service;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.storage.config.AwsProperties;
import com.harucut.storage.config.StorageProperties;
import com.harucut.storage.dto.PresignedPut;
import com.harucut.storage.dto.PresignedUploadResponse;
import com.harucut.storage.dto.StoredObject;
import com.harucut.storage.enums.ContentType;
import com.harucut.storage.enums.UploadType;
import com.harucut.storage.util.ContentDispositions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

// 서명은 네트워크 호출이 아니라 로컬 계산이다 - 더미 자격증명으로 진짜 Presigner를 돌려
// 실제 URL 구조(서명 헤더, 만료, disposition)를 검증한다. 목으로는 이 검증이 불가능하다
@ExtendWith(MockitoExtension.class)
@DisplayName("FileStorageService")
class FileStorageServiceTest {

    private static final String BUCKET = "harucut-test";
    private static final String PUBLIC_ID = "AbCdEf12Gh";
    private static final String KEY = "uploads/users/" + PUBLIC_ID + "/profile/a1b2c3.png";
    private static final Duration SHORT_TTL = Duration.ofMinutes(3);

    @Mock
    private S3Client s3Client;

    @Mock
    private S3Deleter s3Deleter;

    private S3Presigner s3Presigner;
    private FileStorageService service;

    @BeforeEach
    void setUp() {
        s3Presigner = S3Presigner.builder()
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test-access-key", "test-secret-key")))
                .build();
        service = new FileStorageService(s3Presigner, s3Client, properties(), s3Deleter,
                new StorageProperties(null, new StorageProperties.Download(SHORT_TTL), null));
    }

    @AfterEach
    void tearDown() {
        s3Presigner.close();
    }

    @Nested
    @DisplayName("generatePresignedUploadUrl")
    class GeneratePresignedUploadUrl {

        @Test
        @DisplayName("PROFILE + profile.png + PNG → key가 uploads/users/{publicId}/profile/{uuid}.png다")
        void profileKeyShape() {
            PresignedUploadResponse response = upload(UploadType.PROFILE, "profile.png", ContentType.PNG);

            assertThat(response.key())
                    .matches("uploads/users/" + PUBLIC_ID + "/profile/[0-9a-f\\-]{36}\\.png");
        }

        @Test
        @DisplayName("업로드 타입별 경로 조각이 각각 맞다 — FRAME은 webm이 아니라 frames다")
        void typeSpecificPaths() {
            assertThat(upload(UploadType.FRAME, "preview.png", ContentType.PNG).key())
                    .contains("/frames/")
                    .doesNotContain("webm");
            assertThat(upload(UploadType.FRAME_COMPONENT, "sticker.png", ContentType.PNG).key())
                    .contains("/components/");
            // 종류마다 폴더가 다르다 — 같은 폴더를 쓰면 합성 성공 때 원본을 지우는 정리가 다른 파일까지 지운다
            for (UploadType type : UploadType.values()) {
                assertThat(upload(type, "file.png", ContentType.PNG).key())
                        .startsWith("uploads/users/" + PUBLIC_ID + "/" + type.folder());
            }
        }

        @Test
        @DisplayName("FOURCUT_SOURCE는 결과물과 분리된 fourcuts/sources/ 아래에 생긴다")
        void fourcutSourceKeyShape() {
            PresignedUploadResponse response =
                    upload(UploadType.FOURCUT_SOURCE, "shot1.jpg", ContentType.JPEG);

            assertThat(response.key())
                    .matches("uploads/users/" + PUBLIC_ID + "/fourcuts/sources/[0-9a-f\\-]{36}\\.jpg");
            // 합성에 쓰이지 않으면 24시간 뒤 지워진다 — 합성 접수가 책임을 가져간다
            then(s3Deleter).should().holdForUpload(response.key(), FileStorageService.SOURCE_RETENTION);
        }

        @Test
        @DisplayName("FOURCUT_SOURCE 가 아닌 업로드는 정리 대상으로 잡지 않는다(도메인 등록으로 남는 파일)")
        void otherTypesNotHeld() {
            upload(UploadType.PROFILE, "profile.png", ContentType.PNG);
            upload(UploadType.FRAME, "preview.png", ContentType.PNG);

            then(s3Deleter).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("대문자 확장자(.PNG)는 key에서 소문자로 정규화된다")
        void upperCaseExtensionNormalized() {
            assertThat(upload(UploadType.PROFILE, "photo.PNG", ContentType.PNG).key())
                    .endsWith(".png");
        }

        @Test
        @DisplayName("MIME과 확장자가 어긋나면(PNG + .jpg) GEN-051을 던진다")
        void mimeExtensionMismatch() {
            assertThatThrownBy(() -> upload(UploadType.PROFILE, "photo.jpg", ContentType.PNG))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }

        @Test
        @DisplayName("확장자 없는 파일명은 GEN-051을 던진다")
        void filenameWithoutExtension() {
            assertThatThrownBy(() -> upload(UploadType.PROFILE, "photo", ContentType.PNG))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }

        @Test
        @DisplayName("지원하지 않는 확장자(.exe)는 GEN-051을 던진다")
        void unsupportedExtension() {
            assertThatThrownBy(() -> upload(UploadType.PROFILE, "virus.exe", ContentType.PNG))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.UNSUPPORTED_MEDIA_TYPE);
        }

        @Test
        @DisplayName("업로드 URL의 서명 대상에 content-length가 들어간다 — 크기를 바꿔 올리면 S3가 거부한다")
        void signsContentLength() {
            PresignedUploadResponse response = upload(UploadType.PROFILE, "profile.png", ContentType.PNG);

            assertThat(response.uploadUrl())
                    .contains("X-Amz-SignedHeaders=")
                    .contains("content-length")
                    .contains("X-Amz-Expires=900");
        }

        @Test
        @DisplayName("응답에 실제 MIME과 15분 만료, 버킷·key가 담긴 URL이 들어간다")
        void responseMetadata() {
            PresignedUploadResponse response = upload(UploadType.PROFILE, "profile.png", ContentType.PNG);

            assertThat(response.contentType()).isEqualTo("image/png");
            // 덮어쓰기 창을 줄인다 — 이 주소는 조건부 쓰기가 아니다(2026-11-30 보안 점검)
            assertThat(response.expiresIn()).isEqualTo(Duration.ofMinutes(15));
            assertThat(response.uploadUrl()).contains(BUCKET).contains(response.key());
        }

        @Test
        @DisplayName("업로드 주소는 15분짜리 조건 없는 PUT 이다 — 크기·MIME 이 서명에 들어가고 If-None-Match 는 없다")
        void uploadUrlSignature() {
            String url = URLDecoder.decode(upload(UploadType.PROFILE, "profile.png", ContentType.PNG).uploadUrl(),
                    StandardCharsets.UTF_8);

            assertThat(url).contains("X-Amz-Expires=900").contains("X-Amz-SignedHeaders=content-length;content-type;host");
        }

        // Codex 리뷰 #78 — 업로드 수명을 줄이며 조회 주소까지 15분이 되던 일. 조회는 그대로 24시간이다
        @Test
        @DisplayName("조회 서명 주소는 업로드와 달리 24시간이다")
        void readUrlKeeps24Hours() {
            assertThat(service.generatePresignedGetUrl("uploads/users/u/a.png")).contains("X-Amz-Expires=86400");
        }

        private PresignedUploadResponse upload(UploadType type, String filename, ContentType contentType) {
            return service.generatePresignedUploadUrl(type, filename, contentType, 123456L, PUBLIC_ID);
        }
    }

    @Nested
    @DisplayName("generatePresignedGetUrl")
    class GeneratePresignedGetUrl {

        @Test
        @DisplayName("버킷과 key가 담긴 URL을 만들고 다운로드 disposition은 붙지 않는다")
        void plainGetUrl() {
            String url = service.generatePresignedGetUrl(KEY);

            assertThat(url)
                    .contains(BUCKET)
                    .contains(KEY)
                    .doesNotContain("response-content-disposition");
        }
    }

    @Nested
    @DisplayName("generatePresignedDownloadUrl")
    class GeneratePresignedDownloadUrl {

        @Test
        @DisplayName("한글 파일명이 filename*=UTF-8'' 형태로 disposition에 실린다")
        void koreanFilenameDisposition() {
            String url = service.generatePresignedDownloadUrl(KEY, "한글.png");

            assertThat(url).contains("response-content-type=application%2Foctet-stream");
            assertThat(dispositionOf(url)).isEqualTo(ContentDispositions.attachment("한글.png"));
        }

        @Test
        @DisplayName("파일명이 없으면 key의 마지막 조각을 파일명으로 쓴다")
        void fallsBackToFilenameFromKey() {
            String url = service.generatePresignedDownloadUrl(KEY, null);

            assertThat(dispositionOf(url)).isEqualTo(ContentDispositions.attachment("a1b2c3.png"));
        }

        @Test
        @DisplayName("공백뿐인 파일명도 없는 것으로 본다. key 에 폴더가 없으면 key 전체가, / 로 끝나면 key 전체가 이름이다")
        void filenameFallbackEdges() {
            assertThat(dispositionOf(service.generatePresignedDownloadUrl(KEY, "   ")))
                    .isEqualTo(ContentDispositions.attachment("a1b2c3.png"));
            assertThat(dispositionOf(service.generatePresignedDownloadUrl("plain.png", null)))
                    .isEqualTo(ContentDispositions.attachment("plain.png"));
            assertThat(dispositionOf(service.generatePresignedDownloadUrl("uploads/folder/", null)))
                    .isEqualTo(ContentDispositions.attachment("uploads/folder/"));
            assertThat(dispositionOf(service.generatePresignedDownloadUrl("uploads/x", null)))
                    .isEqualTo(ContentDispositions.attachment("x"));
            assertThat(dispositionOf(service.generatePresignedDownloadUrl("/rooted.png", null)))
                    .isEqualTo(ContentDispositions.attachment("rooted.png"));
        }

        @Test
        @DisplayName("24시간 판은 24시간으로 서명한다")
        void defaultVariantSigns24Hours() {
            assertThat(service.generatePresignedDownloadUrl(KEY, "a.png")).contains(BUCKET).contains(KEY)
                    .contains("X-Amz-Expires=86400");
        }

        // 수명을 받는 판은 24시간 판과 동작이 다르다 — 응답 Content-Type 을 강제하지 않고 이름 폴백도 없다
        @Test
        @DisplayName("수명을 받는 판: 요청한 TTL·attachment 이름으로 서명하고 응답 Content-Type 은 강제하지 않는다")
        void ttlVariantSignsDispositionOnly() {
            String url = service.generatePresignedDownloadUrl(KEY, "한글.png", Duration.ofMinutes(7));

            assertThat(url).contains(BUCKET).contains(KEY).contains("X-Amz-Expires=420")
                    .doesNotContain("response-content-type");
            assertThat(dispositionOf(url)).isEqualTo(ContentDispositions.attachment("한글.png"));
        }
    }

    @Nested
    @DisplayName("짧은 주소 — storage.download.get-ttl")
    class ShortUrls {

        @Test
        @DisplayName("조회·저장 주소 모두 설정한 수명으로 서명하고, 그 수명을 shortTtl 로 내준다")
        void signsWithConfiguredTtl() {
            assertThat(service.shortTtl()).isEqualTo(SHORT_TTL);
            assertThat(service.shortGetUrl(KEY)).contains(KEY).contains("X-Amz-Expires=180")
                    .doesNotContain("response-content-disposition");

            String download = service.shortDownloadUrl(KEY, "한글.png");
            assertThat(download).contains("X-Amz-Expires=180").doesNotContain("response-content-type");
            assertThat(dispositionOf(download)).isEqualTo(ContentDispositions.attachment("한글.png"));
        }
    }

    private static String dispositionOf(String url) {
        String raw = url.split("response-content-disposition=")[1].split("&")[0];
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }

    @Nested
    @DisplayName("delete")
    class Delete {

        @Test
        @DisplayName("버킷과 key로 S3 삭제를 호출한다")
        void deletesByBucketAndKey() {
            service.delete(KEY);

            ArgumentCaptor<DeleteObjectRequest> captor = ArgumentCaptor.captor();
            then(s3Client).should().deleteObject(captor.capture());
            assertThat(captor.getValue().bucket()).isEqualTo(BUCKET);
            assertThat(captor.getValue().key()).isEqualTo(KEY);
        }
    }

    // 서버가 바이트를 직접 읽고 쓰는 길 — 묶음(ZIP) 만들기, 자산 검증, 참가자 문구 PNG. 다른 시험은 FileStorageService 를 목으로 둔다
    @Nested
    @DisplayName("바이트 읽기·쓰기")
    class Bytes {

        @Test
        @DisplayName("openStream·downloadBytes 는 버킷·key 로 GET 한다")
        void reads() throws Exception {
            byte[] body = "jpeg-bytes".getBytes(StandardCharsets.UTF_8);
            given(s3Client.getObject(any(GetObjectRequest.class))).willReturn(new ResponseInputStream<>(
                    GetObjectResponse.builder().build(), new ByteArrayInputStream(body)));
            given(s3Client.getObjectAsBytes(any(GetObjectRequest.class)))
                    .willReturn(ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), body));

            try (InputStream in = service.openStream(KEY)) {
                assertThat(in.readAllBytes()).isEqualTo(body);
            }
            assertThat(service.downloadBytes(KEY)).isEqualTo(body);

            ArgumentCaptor<GetObjectRequest> stream = ArgumentCaptor.captor();
            then(s3Client).should().getObject(stream.capture());
            ArgumentCaptor<GetObjectRequest> bytes = ArgumentCaptor.captor();
            then(s3Client).should().getObjectAsBytes(bytes.capture());
            assertThat(List.of(stream.getValue(), bytes.getValue()))
                    .allSatisfy(request -> {
                        assertThat(request.bucket()).isEqualTo(BUCKET);
                        assertThat(request.key()).isEqualTo(KEY);
                    });
        }

        @Test
        @DisplayName("uploadBytes 는 버킷·key·Content-Type 으로 그 바이트를 PUT 한다")
        void uploads() throws Exception {
            byte[] png = {1, 2, 3, 4};

            service.uploadBytes(KEY, png, "image/png");

            ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.captor();
            ArgumentCaptor<RequestBody> body = ArgumentCaptor.captor();
            then(s3Client).should().putObject(request.capture(), body.capture());
            assertThat(request.getValue().bucket()).isEqualTo(BUCKET);
            assertThat(request.getValue().key()).isEqualTo(KEY);
            assertThat(request.getValue().contentType()).isEqualTo("image/png");
            assertThat(body.getValue().contentStreamProvider().newStream().readAllBytes()).isEqualTo(png);
        }

        @Test
        @DisplayName("openMultipartUpload 는 버킷·key·Content-Type 으로 multipart 업로드를 열고 8MB 파트로 흘려 올린다")
        void opensMultipart() throws Exception {
            given(s3Client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                    .willReturn(CreateMultipartUploadResponse.builder().uploadId("up-1").build());
            given(s3Client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                    .willReturn(UploadPartResponse.builder().eTag("etag").build());

            try (S3MultipartOutputStream out = service.openMultipartUpload("uploads/events/1/exports/a.zip", "application/zip")) {
                out.write(new byte[S3MultipartOutputStream.PART_SIZE + 1]);
            }

            ArgumentCaptor<CreateMultipartUploadRequest> create = ArgumentCaptor.captor();
            then(s3Client).should().createMultipartUpload(create.capture());
            assertThat(create.getValue().bucket()).isEqualTo(BUCKET);
            assertThat(create.getValue().key()).isEqualTo("uploads/events/1/exports/a.zip");
            assertThat(create.getValue().contentType()).isEqualTo("application/zip");
            // 8MB + 1바이트 → 파트 둘
            then(s3Client).should(times(2)).uploadPart(any(UploadPartRequest.class), any(RequestBody.class));
            assertThat(S3MultipartOutputStream.PART_SIZE).isEqualTo(8 * 1024 * 1024);
        }
    }

    private AwsProperties properties() {
        return new AwsProperties("ap-northeast-2", new AwsProperties.S3(BUCKET), null, null);
    }

    /*
     * 새 자산 API 의 조건부 PUT. If-None-Match 가 실제로 서명 대상에 들어가야
     * 브라우저가 빼고 보냈을 때 S3 가 거부한다.
     */
    @Nested
    @DisplayName("presignPut — 새 자산 API")
    class PresignPut {

        private static final String ASSET_KEY = "uploads/users/" + PUBLIC_ID + "/assets/As8kLm2Pq9Xz.png";

        @Test
        @DisplayName("조건부면 If-None-Match 가 서명 헤더와 응답 headers 에 모두 들어간다")
        void conditionalSignsIfNoneMatch() {
            PresignedPut put = service.presignPut(ASSET_KEY, "image/png", 1234L, Duration.ofMinutes(10), true);

            assertThat(signedHeaders(put.url())).contains("if-none-match", "content-type", "content-length");
            assertThat(put.headers()).containsExactlyInAnyOrderEntriesOf(
                    Map.of("Content-Type", "image/png", "If-None-Match", "*"));
        }

        @Test
        @DisplayName("스위치를 끄면 If-None-Match 는 서명에도 headers 에도 없다 — CORS 확인 전 배포용")
        void unconditionalOmitsIfNoneMatch() {
            PresignedPut put = service.presignPut(ASSET_KEY, "image/png", 1234L, Duration.ofMinutes(10), false);

            // 브라우저는 여기 없는 헤더를 보낼 줄 모른다 — SDK 가 체크섬 헤더를 서명에 끼워 넣으면 업로드가 전부 403 이 된다
            assertThat(signedHeaders(put.url())).isEqualTo("content-length;content-type;host");
            assertThat(put.url()).doesNotContainIgnoringCase("checksum");
            assertThat(put.headers()).containsExactly(Map.entry("Content-Type", "image/png"));
        }

        @Test
        @DisplayName("만료는 요청한 TTL 이다 — 기존 24시간 상수를 쓰지 않는다")
        void usesRequestedTtl() {
            PresignedPut put = service.presignPut(ASSET_KEY, "image/png", 1234L, Duration.ofMinutes(10), true);

            assertThat(put.url()).contains("X-Amz-Expires=600");
        }

        @Test
        @DisplayName("GET 도 요청한 TTL 로 서명한다")
        void getUsesRequestedTtl() {
            assertThat(service.generatePresignedGetUrl(ASSET_KEY, Duration.ofMinutes(5)))
                    .contains("X-Amz-Expires=300");
        }

        private String signedHeaders(String url) {
            String query = url.substring(url.indexOf('?') + 1);
            for (String pair : query.split("&")) {
                if (pair.startsWith("X-Amz-SignedHeaders=")) {
                    return URLDecoder.decode(pair.substring("X-Amz-SignedHeaders=".length()),
                            StandardCharsets.UTF_8);
                }
            }
            throw new AssertionError("X-Amz-SignedHeaders 없음: " + url);
        }
    }

    @Nested
    @DisplayName("head")
    class Head {

        @Test
        @DisplayName("없으면 empty 다")
        void missing() {
            given(s3Client.headObject(any(HeadObjectRequest.class)))
                    .willThrow(NoSuchKeyException.builder().statusCode(404).build());

            assertThat(service.head(KEY)).isEmpty();
        }

        @Test
        @DisplayName("본문 없는 404(일반 S3Exception)도 empty 다")
        void bare404() {
            given(s3Client.headObject(any(HeadObjectRequest.class)))
                    .willThrow(S3Exception.builder().statusCode(404).build());

            assertThat(service.head(KEY)).isEmpty();
        }

        @Test
        @DisplayName("권한 오류는 미업로드로 단정하지 않고 그대로 올린다")
        void forbiddenPropagates() {
            given(s3Client.headObject(any(HeadObjectRequest.class)))
                    .willThrow(S3Exception.builder().statusCode(403).build());

            assertThatThrownBy(() -> service.head(KEY)).isInstanceOf(S3Exception.class);
        }

        @Test
        @DisplayName("있으면 크기와 MIME 을 돌려준다")
        void present() {
            given(s3Client.headObject(any(HeadObjectRequest.class)))
                    .willReturn(HeadObjectResponse.builder().contentLength(1234L).contentType("image/png").build());

            assertThat(service.head(KEY)).contains(new StoredObject(1234L, "image/png"));
        }

        @Test
        @DisplayName("sha256Checksum 은 체크섬을 켠 HEAD 로 값을 읽고, 없는 객체면 empty 다")
        void sha256Checksum() {
            given(s3Client.headObject(any(HeadObjectRequest.class)))
                    .willReturn(HeadObjectResponse.builder().checksumSHA256("c2hhMjU2").build())
                    .willThrow(S3Exception.builder().statusCode(404).build());

            assertThat(service.sha256Checksum(KEY)).contains("c2hhMjU2");
            assertThat(service.sha256Checksum(KEY)).isEmpty();

            ArgumentCaptor<HeadObjectRequest> captor = ArgumentCaptor.captor();
            then(s3Client).should(times(2)).headObject(captor.capture());
            assertThat(captor.getValue().checksumMode()).isEqualTo(ChecksumMode.ENABLED);
            assertThat(captor.getValue().key()).isEqualTo(KEY);
        }
    }
}
