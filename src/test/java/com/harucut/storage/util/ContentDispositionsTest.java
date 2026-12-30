package com.harucut.storage.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ContentDispositions")
class ContentDispositionsTest {

    @Test
    @DisplayName("한글 파일명은 filename*에 RFC 5987 UTF-8 인코딩으로 담긴다")
    void encodesKoreanFilename() {
        assertThat(ContentDispositions.attachment("한글사진.png"))
                .isEqualTo("attachment; filename=\"____.png\"; "
                        + "filename*=UTF-8''%ED%95%9C%EA%B8%80%EC%82%AC%EC%A7%84.png");
    }

    @Test
    @DisplayName("ASCII 파일명은 filename과 filename*에 같은 값이 담긴다")
    void asciiFilenameAppearsInBoth() {
        assertThat(ContentDispositions.attachment("photo.png"))
                .isEqualTo("attachment; filename=\"photo.png\"; filename*=UTF-8''photo.png");
    }

    @Test
    @DisplayName("공백은 filename에는 그대로, filename*에는 %20으로 담긴다")
    void encodesSpace() {
        assertThat(ContentDispositions.attachment("my photo.png"))
                .isEqualTo("attachment; filename=\"my photo.png\"; filename*=UTF-8''my%20photo.png");
    }

    @Test
    @DisplayName("따옴표·개행·세미콜론이 헤더 값에 살아남지 않는다 — 헤더 인젝션 차단")
    void removesHeaderInjectionCharacters() {
        String result = ContentDispositions.attachment("a\"b;c\r\nd.png");

        assertThat(result)
                .isEqualTo("attachment; filename=\"ab_cd.png\"; filename*=UTF-8''ab_cd.png")
                .doesNotContain("\r")
                .doesNotContain("\n");
    }

    @Test
    @DisplayName("보이지 않는 제어·서식 문자(글자 방향 바꾸기 등)는 뺀다 — 이모지를 잇는 ZWJ 는 남긴다")
    void removesInvisibleCharacters() {
        assertThat(ContentDispositions.attachment("photo\u202Egpj.exe\u0007\t.png")).startsWith("attachment; filename=\"photogpj.exe.png\";");
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69";
        assertThat(ContentDispositions.visible(family + "\u200B")).isEqualTo(family);
    }

    @Test
    @DisplayName("경로 구분자는 파일명으로 취급되지 않게 치환·제거된다")
    void neutralizesPathSeparators() {
        assertThat(ContentDispositions.attachment("../../etc/passwd"))
                .doesNotContain("../")
                .contains("filename=\"");
    }

    @Test
    @DisplayName("ASCII 대체 이름: 확장자는 영숫자만 남기고, 남는 것이 없으면(.한글) 확장자를 뗀다")
    void asciiFallbackExtension() {
        assertThat(ContentDispositions.attachment("사진.한글")).startsWith("attachment; filename=\"__\";");
        assertThat(ContentDispositions.attachment("사진.p한n-g")).startsWith("attachment; filename=\"__.png\";");
        assertThat(ContentDispositions.attachment("a.b.JPG")).startsWith("attachment; filename=\"a.b.JPG\";");
    }

    @Test
    @DisplayName("ASCII 대체 이름: 맨 앞의 점(.hidden)과 맨 끝의 점(name.)은 확장자로 보지 않는다")
    void asciiFallbackDotAtEdges() {
        assertThat(ContentDispositions.attachment(".hidden")).startsWith("attachment; filename=\".hidden\";");
        assertThat(ContentDispositions.attachment("name.")).startsWith("attachment; filename=\"name.\";");
        assertThat(ContentDispositions.attachment("한글")).startsWith("attachment; filename=\"__\";");
        assertThat(ContentDispositions.attachment(".한")).startsWith("attachment; filename=\"._\";");
    }

    @Test
    @DisplayName("ASCII 대체 이름: 허용 밖 기호는 _ 로, 이어진 공백은 하나로")
    void asciiFallbackBase() {
        assertThat(ContentDispositions.attachment("a*b  c(1)+é.png"))
                .startsWith("attachment; filename=\"a_b c_1___.png\";");
        assertThat(ContentDispositions.attachment("\u00A0.png")).startsWith("attachment; filename=\"_.png\";");
    }

    // RFC 5987 attr-char = ALPHA / DIGIT / "!" / "#" / "$" / "&" / "+" / "-" / "." / "^" / "_" / "`" / "|" / "~"
    @Test
    @DisplayName("filename* 은 RFC 5987 attr-char 만 그대로 두고 나머지 바이트는 전부 대문자 %XX 로 싣는다")
    void rfc5987EncodesEverythingButAttrChars() {
        String kept = "0189AZaz!#$&+-.^_`|~";
        assertThat(ContentDispositions.attachment(kept)).endsWith("filename*=UTF-8''" + kept);

        // 정제에서 지워지거나 바뀌지 않는 나머지 ASCII 인쇄 문자 — 경계 바로 밖(/ : @ [ ` { 주변)이 전부 들어 있다
        String encoded = "a %'()*,<=>?@[]{}";
        assertThat(ContentDispositions.attachment(encoded))
                .endsWith("filename*=UTF-8''a%20%25%27%28%29%2A%2C%3C%3D%3E%3F%40%5B%5D%7B%7D");
        assertThat(ContentDispositions.attachment("é")).endsWith("filename*=UTF-8''%C3%A9");
    }

    @Test
    @DisplayName("빈 이름은 file로 대체된다")
    void blankNameFallsBackToFile() {
        assertThat(ContentDispositions.attachment("  "))
                .isEqualTo("attachment; filename=\"file\"; filename*=UTF-8''file");
    }
}
