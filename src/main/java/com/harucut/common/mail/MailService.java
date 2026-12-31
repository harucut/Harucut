package com.harucut.common.mail;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;

@Service
public class MailService {

    private final JavaMailSender mailSender;
    private final String from;

    public MailService(JavaMailSender mailSender, @Value("${mail.from}") String from) {
        this.mailSender = mailSender;
        this.from = from;
    }

    public void sendHtml(String to, String subject, String html) {
        send(to, subject, html, true);
    }

    /** 평문 메일. 외부에서 받은 글이 섞이는 본문은 이쪽을 쓴다 — 태그가 태그로 해석되지 않는다 */
    public void sendText(String to, String subject, String text) {
        send(to, subject, text, false);
    }

    private void send(String to, String subject, String body, boolean html) {
        MimeMessage message = mailSender.createMimeMessage();

        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, StandardCharsets.UTF_8.name());
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(body, html);
        } catch (MessagingException e) {
            throw new MailPreparationException("메일 본문 구성 실패", e);
        }

        mailSender.send(message);
    }
}
