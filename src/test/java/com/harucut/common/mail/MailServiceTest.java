package com.harucut.common.mail;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;

@DisplayName("MailService")
class MailServiceTest {

    private final JavaMailSender mailSender = mock(JavaMailSender.class);
    private final MailService mailService = new MailService(mailSender, "no-reply@harucut.com");

    @Test
    @DisplayName("설정의 발신 주소로, 받는 사람·제목·HTML 본문(UTF-8)을 채워 한 번 보낸다")
    void sendsHtml() throws Exception {
        given(mailSender.createMimeMessage()).willReturn(new MimeMessage((Session) null));

        mailService.sendHtml("user@harucut.com", "인증 코드", "<b>123456</b>");

        ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
        then(mailSender).should().send(sent.capture());
        MimeMessage message = sent.getValue();
        assertThat(message.getFrom()[0].toString()).isEqualTo("no-reply@harucut.com");
        assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString()).isEqualTo("user@harucut.com");
        assertThat(message.getSubject()).isEqualTo("인증 코드");
        assertThat(message.getContent()).isEqualTo("<b>123456</b>");
        assertThat(message.getDataHandler().getContentType()).startsWith("text/html").containsIgnoringCase("UTF-8");
    }

    @Test
    @DisplayName("평문은 text/plain 으로 나가고 태그를 글자 그대로 둔다")
    void sendsText() throws Exception {
        given(mailSender.createMimeMessage()).willReturn(new MimeMessage((Session) null));

        mailService.sendText("user@harucut.com", "문의", "<img src=x>");

        ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
        then(mailSender).should().send(sent.capture());
        assertThat(sent.getValue().getContent()).isEqualTo("<img src=x>");
        assertThat(sent.getValue().getDataHandler().getContentType()).startsWith("text/plain").containsIgnoringCase("UTF-8");
    }

    @Test
    @DisplayName("주소가 깨져 본문을 구성하지 못하면 MailPreparationException 이고 보내지 않는다")
    void preparationFailure() {
        given(mailSender.createMimeMessage()).willReturn(new MimeMessage((Session) null));

        assertThatThrownBy(() -> mailService.sendHtml("not an address <", "제목", "본문"))
                .isInstanceOf(MailPreparationException.class);

        then(mailSender).should(never()).send(any(MimeMessage.class));
    }
}
