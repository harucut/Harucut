package com.harucut.common.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("MailTemplate")
class MailTemplateTest {

    @Test
    @DisplayName("코드 메일 템플릿에 {{code}} 자리가 있고, 그 자리에 코드가 들어간다")
    void rendersCodeIntoTemplate() {
        String html = MailTemplate.render("templates/mail/code.html", Map.of("code", "A7K2M9"));

        assertThat(html).contains("A7K2M9").doesNotContain("{{code}}").doesNotContain("th:text");
    }

    @Test
    @DisplayName("없는 템플릿이면 바로 던진다 — 빈 메일을 보내지 않는다")
    void missingTemplateFails() {
        assertThatThrownBy(() -> MailTemplate.render("templates/mail/nope.html", Map.of()))
                .hasMessageContaining("nope.html");
    }
}
