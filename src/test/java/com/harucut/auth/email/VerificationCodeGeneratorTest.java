package com.harucut.auth.email;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class VerificationCodeGeneratorTest {

    private final VerificationCodeGenerator generator = new VerificationCodeGenerator();

    // 헷갈리는 글자(0·O, 1·I)를 뺀 32자 — 메일의 코드를 손으로 옮겨 적는다
    @Test
    @DisplayName("코드는 6자이고 헷갈리는 글자(0·O·1·I)를 뺀 대문자·숫자만 쓴다")
    void sixCharactersFromUnambiguousAlphabet() {
        for (int i = 0; i < 500; i++) {
            assertThat(generator.generate()).matches("[ABCDEFGHJKLMNPQRSTUVWXYZ23456789]{6}");
        }
    }

    @Test
    @DisplayName("부를 때마다 새로 뽑는다 — 고정값이 아니고 자리마다 글자가 고르게 나온다")
    void drawsFreshCodes() {
        Set<String> codes = new HashSet<>();
        Set<Character> firstCharacters = new HashSet<>();
        Set<Character> lastCharacters = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String code = generator.generate();
            codes.add(code);
            firstCharacters.add(code.charAt(0));
            lastCharacters.add(code.charAt(5));
        }

        // 32^6 가지에서 2000개 — 겹칠 확률은 0.2% 쯤이다. 한두 개 겹침은 봐준다
        assertThat(codes).hasSizeGreaterThan(1990);
        assertThat(firstCharacters).hasSize(32);
        assertThat(lastCharacters).hasSize(32);
    }
}
