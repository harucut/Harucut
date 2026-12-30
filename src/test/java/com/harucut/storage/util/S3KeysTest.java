package com.harucut.storage.util;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("S3Keys")
class S3KeysTest {

    private static final String KEY = "uploads/users/AbCdEf12Gh/profile/a1b2c3.png";

    @Nested
    @DisplayName("userRoot")
    class UserRoot {

        @Test
        @DisplayName("uploads/users/{publicId}/ 형태를 만든다")
        void buildsUserRoot() {
            assertThat(S3Keys.userRoot("AbCdEf12Gh")).isEqualTo("uploads/users/AbCdEf12Gh/");
        }
    }

    @Nested
    @DisplayName("확장자")
    class Extensions {

        @Test
        @DisplayName("bareExtension: 마지막 점 뒤를 점 없이 — 점이 없거나 점으로 끝나면 빈 문자열")
        void bareExtension() {
            assertThat(S3Keys.bareExtension("photo.PNG")).isEqualTo("PNG");
            assertThat(S3Keys.bareExtension("a.tar.gz")).isEqualTo("gz");
            assertThat(S3Keys.bareExtension(".hidden")).isEqualTo("hidden");
            assertThat(S3Keys.bareExtension("noext")).isEmpty();
            assertThat(S3Keys.bareExtension("trailing.")).isEmpty();
            assertThat(S3Keys.bareExtension("")).isEmpty();
        }

        @Test
        @DisplayName("extensionOf: 마지막 점부터 점 포함 — 점이 없으면 결과물 기본인 .jpg")
        void extensionOf() {
            assertThat(S3Keys.extensionOf("uploads/users/a/fourcuts/job-1.png")).isEqualTo(".png");
            assertThat(S3Keys.extensionOf("uploads/users/a/fourcuts/job-1")).isEqualTo(".jpg");
            assertThat(S3Keys.extensionOf(".webp")).isEqualTo(".webp");
            assertThat(S3Keys.extensionOf("a.b.JPEG")).isEqualTo(".JPEG");
            assertThat(S3Keys.extensionOf("")).isEqualTo(".jpg");
        }
    }

    @Nested
    @DisplayName("normalizeToKey")
    class NormalizeToKey {

        @Test
        @DisplayName("http:// URL 에서도 key 를 추출하고, 앞뒤 공백은 뗀다")
        void extractsFromHttpAndStrips() {
            assertThat(S3Keys.normalizeToKey("http://harucut-test.s3.amazonaws.com/" + KEY)).isEqualTo(KEY);
            assertThat(S3Keys.normalizeToKey("  " + KEY + "\n")).isEqualTo(KEY);
            assertThat(S3Keys.normalizeToKey(" https://harucut-test.s3.amazonaws.com/" + KEY + " ")).isEqualTo(KEY);
        }

        @Test
        @DisplayName("스킴 없는 값은 URL 로 해석하지 않는다 — 공백·?·# 이 든 key 도 그대로 key 다")
        void plainKeyIsNotParsedAsUrl() {
            assertThat(S3Keys.normalizeToKey("uploads/a b.png")).isEqualTo("uploads/a b.png");
            assertThat(S3Keys.normalizeToKey("uploads/a?b#c.png")).isEqualTo("uploads/a?b#c.png");
            assertThat(S3Keys.normalizeToKey("/uploads/a?b.png")).isEqualTo("uploads/a?b.png");
            assertThat(S3Keys.normalizeToKey("ftp://host/uploads/a.png")).isEqualTo("ftp://host/uploads/a.png");
        }

        @Test
        @DisplayName("URL 의 path 는 디코드해서 key 로 쓴다 — 앞 슬래시는 하나만 뗀다")
        void urlPathIsDecoded() {
            assertThat(S3Keys.normalizeToKey("https://h/uploads/a%20b.png")).isEqualTo("uploads/a b.png");
            assertThat(S3Keys.normalizeToKey("https://h//uploads/a.png")).isEqualTo("/uploads/a.png");
            assertThat(S3Keys.normalizeToKey("s3:///uploads/a.png")).isEqualTo("uploads/a.png");
        }

        @Test
        @DisplayName("null, 호스트뿐인 URL(경로가 비었거나 / 뿐), 깨진 s3·http URL 은 모두 GEN-002 다")
        void unusableInputsAreInvalid() {
            for (String input : new String[]{null, "", "https://harucut-test.s3.amazonaws.com", "http://h/", "s3://bucket",
                    "s3://bucket/", "s3://", "http://", "s3://bad host/x", "http://h/a b"}) {
                assertThatThrownBy(() -> S3Keys.normalizeToKey(input)).as("입력: %s", input)
                        .isInstanceOf(BusinessException.class)
                        .extracting("errorCode")
                        .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
            }
        }

        @Test
        @DisplayName("전체 URL, 쿼리스트링 붙은 URL, 이미 key인 입력 전부 같은 결과가 나온다")
        void allInputFormsYieldSameKey() {
            String fullUrl = "https://harucut-test.s3.ap-northeast-2.amazonaws.com/" + KEY;
            String presignedUrl = fullUrl + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=abc";

            assertThat(S3Keys.normalizeToKey(fullUrl))
                    .isEqualTo(S3Keys.normalizeToKey(presignedUrl))
                    .isEqualTo(S3Keys.normalizeToKey(KEY))
                    .isEqualTo(KEY);
        }

        @Test
        @DisplayName("s3:// 스킴 URL에서도 key를 추출한다")
        void extractsFromS3Scheme() {
            assertThat(S3Keys.normalizeToKey("s3://harucut-test/" + KEY)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("앞에 슬래시가 붙은 key는 떼고 돌려준다")
        void stripsLeadingSlash() {
            assertThat(S3Keys.normalizeToKey("/" + KEY)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("빈 입력은 GEN-002를 던진다")
        void blankInput() {
            assertThatThrownBy(() -> S3Keys.normalizeToKey("  "))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
        }

        @Test
        @DisplayName("경로 없는 URL(호스트뿐)은 GEN-002를 던진다")
        void urlWithoutPath() {
            assertThatThrownBy(() -> S3Keys.normalizeToKey("https://harucut-test.s3.amazonaws.com/"))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
        }

        @Test
        @DisplayName("깨진 URL은 500이 아니라 GEN-002를 던진다")
        void malformedUrl() {
            assertThatThrownBy(() -> S3Keys.normalizeToKey("https://harucut test/브로큰 url"))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
        }
    }

    @Nested
    @DisplayName("normalizeManagedKey — 실패 없는 관대한 정규화")
    class NormalizeManagedKey {

        @Test
        @DisplayName("우리 버킷 URL(쿼리스트링 포함)은 순수 key가 된다")
        void managedUrlBecomesKey() {
            String presignedUrl = "https://harucut-test.s3.ap-northeast-2.amazonaws.com/" + KEY
                    + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=abc";

            assertThat(S3Keys.normalizeManagedKey(presignedUrl)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("외부 URL은 파괴하지 않고 원본 그대로 돌려준다 — normalizeToKey와의 결정적 차이")
        void externalUrlSurvives() {
            String external = "https://cdn.example.com/stickers/heart.png";

            assertThat(S3Keys.normalizeManagedKey(external)).isEqualTo(external);
        }

        @Test
        @DisplayName("s3:// 스킴에서는 key를 추출한다")
        void extractsFromS3Scheme() {
            assertThat(S3Keys.normalizeManagedKey("s3://harucut-test/" + KEY)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("이미 key인 입력은 그대로, 앞 슬래시만 뗀다")
        void keyPassesThrough() {
            assertThat(S3Keys.normalizeManagedKey(KEY)).isEqualTo(KEY);
            assertThat(S3Keys.normalizeManagedKey("/" + KEY)).isEqualTo(KEY);
        }

        @Test
        @DisplayName("null과 빈 값은 예외 없이 그대로 돌려준다")
        void nullAndBlankPassThrough() {
            assertThat(S3Keys.normalizeManagedKey(null)).isNull();
            assertThat(S3Keys.normalizeManagedKey("  ")).isEqualTo("  ");
        }

        @Test
        @DisplayName("깨진 URL도 예외 없이 원본을 돌려준다 — 이 연산에 실패는 없다")
        void malformedUrlSurvives() {
            String broken = "https://harucut test/브로큰 url";

            assertThat(S3Keys.normalizeManagedKey(broken)).isEqualTo(broken);
        }

        @Test
        @DisplayName("http:// 도 같다 — 우리 key 면 key 로, 외부 URL 이면 그대로")
        void httpScheme() {
            assertThat(S3Keys.normalizeManagedKey("http://harucut-test.s3.amazonaws.com/" + KEY)).isEqualTo(KEY);
            assertThat(S3Keys.normalizeManagedKey("http://cdn.example.com/heart.png")).isEqualTo("http://cdn.example.com/heart.png");
        }

        @Test
        @DisplayName("s3:// 는 관리 대상이 아닌 path 도 key 로 꺼낸다(http 와 다르다) — 경로가 없거나 깨졌으면 원본 그대로")
        void s3SchemeEdges() {
            assertThat(S3Keys.normalizeManagedKey("s3://bucket/static/heart.png")).isEqualTo("static/heart.png");
            assertThat(S3Keys.normalizeManagedKey("s3://bucket")).isEqualTo("s3://bucket");
            assertThat(S3Keys.normalizeManagedKey("s3://bucket/")).isEqualTo("s3://bucket/");
            assertThat(S3Keys.normalizeManagedKey("s3://bad host/x")).isEqualTo("s3://bad host/x");
            assertThat(S3Keys.normalizeManagedKey("s3://")).isEqualTo("s3://");
        }

        @Test
        @DisplayName("스킴 없는 값은 URL 로 해석하지 않는다 — 앞뒤 공백과 앞 슬래시 하나만 뗀다")
        void plainValueIsNotParsedAsUrl() {
            assertThat(S3Keys.normalizeManagedKey(" uploads/a b?c.png ")).isEqualTo("uploads/a b?c.png");
            assertThat(S3Keys.normalizeManagedKey("//uploads/a.png")).isEqualTo("/uploads/a.png");
            assertThat(S3Keys.normalizeManagedKey("봄 여행 4컷")).isEqualTo("봄 여행 4컷");
        }

        // null 검사를 걷은 근거 — scheme:// 로 시작하는 URI 는 path 가 null 이 아니고, 비어 있지 않으면 / 로 시작한다.
        // 그 전제가 깨지면 여기서 NPE·IndexOutOfBounds 로 드러난다
        @Test
        @DisplayName("스킴 뒤에 무엇이 오든 두 정규화는 약속한 결과만 낸다 — 관대한 쪽은 예외가 없고, 엄격한 쪽은 key 아니면 GEN-002")
        void arbitraryUrlTailsNeverEscapeTheContract() {
            Random random = new Random(42);
            String alphabet = "abcXYZ019/:?#@%._-~[]&=+ \\\t한é!$'()*,;<>{}|^`\"";
            for (String scheme : new String[]{"s3://", "http://", "https://"}) {
                for (int i = 0; i < 20_000; i++) {
                    StringBuilder tail = new StringBuilder();
                    for (int k = random.nextInt(12); k > 0; k--) {
                        tail.append(alphabet.charAt(random.nextInt(alphabet.length())));
                    }
                    String input = scheme + tail;
                    assertThatCode(() -> S3Keys.normalizeManagedKey(input)).as(input).doesNotThrowAnyException();
                    try {
                        assertThat(S3Keys.normalizeToKey(input)).as(input).isNotNull();
                    } catch (BusinessException e) {
                        assertThat(e.getErrorCode()).as(input).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("isManagedKey")
    class IsManagedKey {

        @Test
        @DisplayName("uploads/ 아래만 관리 대상이다")
        void onlyUploadRootIsManaged() {
            assertThat(S3Keys.isManagedKey(KEY)).isTrue();
            assertThat(S3Keys.isManagedKey("https://cdn.example.com/x.png")).isFalse();
            assertThat(S3Keys.isManagedKey("static/stickers/heart.png")).isFalse();
            assertThat(S3Keys.isManagedKey(null)).isFalse();
        }
    }

    @Nested
    @DisplayName("assertOwnedBy")
    class AssertOwnedBy {

        private static final String OWNER = "AbCdEf12Gh";
        private static final String OTHER = "ZzZzZzZzZz";

        @Test
        @DisplayName("내 폴더의 key는 통과한다")
        void ownKeyPasses() {
            assertThatCode(() -> S3Keys.assertOwnedBy(KEY, OWNER)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("남의 폴더의 key는 403이다")
        void otherUsersKeyIsForbidden() {
            String othersKey = S3Keys.userRoot(OTHER) + "fourcuts/job-1.png";

            assertThatThrownBy(() -> S3Keys.assertOwnedBy(othersKey, OWNER))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", GlobalErrorCode.FORBIDDEN);
        }

        @Test
        @DisplayName("URL로 감싸도 정규화된 key로 검사하므로 우회되지 않는다")
        void urlWrappedOtherKeyIsForbidden() {
            String wrapped = "https://harucut-test.s3.amazonaws.com/"
                    + S3Keys.userRoot(OTHER) + "profile/a.png";

            assertThatThrownBy(() -> S3Keys.assertOwnedBy(wrapped, OWNER))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("경로 조작(.. · // · 역슬래시)은 내 폴더로 시작해도 막는다")
        void traversalIsForbidden() {
            assertThatThrownBy(() -> S3Keys.assertOwnedBy(
                    S3Keys.userRoot(OWNER) + "../" + OTHER + "/profile/a.png", OWNER))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> S3Keys.assertOwnedBy(
                    S3Keys.userRoot(OWNER) + "profile//a.png", OWNER))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> S3Keys.assertOwnedBy(
                    S3Keys.userRoot(OWNER) + "profile\\a.png", OWNER))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("우리 파일이 아닌 값은 소유권을 따지지 않는다 — 정적 경로·외부 URL·텍스트 본문")
        void unmanagedValuesPass() {
            assertThatCode(() -> {
                S3Keys.assertOwnedBy("/static/stickers/heart.png", OWNER);
                S3Keys.assertOwnedBy("https://cdn.example.com/heart.png", OWNER);
                S3Keys.assertOwnedBy("봄 여행 4컷", OWNER);
                S3Keys.assertOwnedBy(null, OWNER);
                S3Keys.assertOwnedBy("  ", OWNER);
            }).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("publicId가 다른 사용자의 접두사여도 폴더 경계에서 갈린다")
        void prefixCollisionIsNotPossible() {
            // userRoot 가 끝에 /를 붙이므로 "Ab"와 "AbCdEf12Gh"가 섞이지 않는다
            assertThatThrownBy(() -> S3Keys.assertOwnedBy(
                    "uploads/users/AbCdEf12GhXX/profile/a.png", OWNER))
                    .isInstanceOf(BusinessException.class);
        }
    }
}
