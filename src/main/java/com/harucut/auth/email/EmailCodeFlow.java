package com.harucut.auth.email;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.mail.MailService;
import com.harucut.common.mail.MailTemplate;
import lombok.RequiredArgsConstructor;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 메일 코드의 발송과 검증 — 가입 인증과 비밀번호 재설정이 같이 쓴다.
 * 부르는 쪽에는 사전 조건(가입 여부)과 검증 뒤 할 일만 남는다.
 */
@Component
@RequiredArgsConstructor
public class EmailCodeFlow {

    private static final String TEMPLATE = "templates/mail/code.html";

    private final VerificationCodeGenerator generator;
    private final EmailCodeRepository repository;
    private final EmailRateLimit emailRateLimit;
    private final MailService mailService;

    /**
     * 이 주소의 발송 쿨다운(60초)을 잡는다. 못 잡으면 AUTH-040.
     *
     * @param heldOnFailure 못 잡았을 때 풀어 줄, 앞서 잡아 둔 쿨다운의 주소
     */
    public void acquireCooldown(String email, String... heldOnFailure) {
        if (!emailRateLimit.tryAcquireCooldown(email)) {
            release(List.of(heldOnFailure));
            throw new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS);
        }
    }

    /**
     * 새 코드를 만들어 저장하고 메일로 보낸다. 일일 상한(GEN-061)이나 발송 실패(AUTH-090)로 못 보내면 쿨다운을 풀어 바로 다시 요청할 수 있게 한다.
     *
     * @param to        받는 주소이자 코드의 열쇠
     * @param cooldowns 이 요청이 잡아 둔 쿨다운의 주소들
     */
    public void send(EmailCodePurpose purpose, String to, List<String> cooldowns) {
        // 코드를 바꾸기 전에 본다 — 상한에 걸려 메일을 못 보내면서 이미 보낸 유효 코드를 덮어쓰지 않게
        if (emailRateLimit.dailySendLimitExceeded()) {
            release(cooldowns);
            throw new BusinessException(GlobalErrorCode.TOO_MANY_REQUESTS);
        }

        String code = generator.generate();
        repository.save(purpose, to, code);

        String html = MailTemplate.render(TEMPLATE, purpose.mailValues(code));

        try {
            mailService.sendHtml(to, purpose.subject(), html);
        } catch (MailException e) {
            release(cooldowns);
            throw new BusinessException(AuthErrorCode.EMAIL_SEND_FAILED);
        }
    }

    /**
     * 코드가 맞으면 지운다(한 번만 쓴다). 없거나 틀리면 AUTH-003 — 틀린 코드는 다시 시도할 수 있게 남기되,
     * 틀린 횟수가 상한을 넘으면 지우고 AUTH-040.
     */
    public void verify(EmailCodePurpose purpose, String email, String code) {
        String stored = repository.find(purpose, email)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE));

        if (!stored.equalsIgnoreCase(code)) {
            if (emailRateLimit.codeAttemptsExceeded(email)) {
                repository.remove(purpose, email);
                throw new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS);
            }
            throw new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE);
        }

        repository.remove(purpose, email);
    }

    private void release(List<String> cooldowns) {
        cooldowns.forEach(emailRateLimit::releaseCooldown);
    }
}
