package com.harucut.auth.password;

import com.harucut.auth.email.EmailRateLimit;
import com.harucut.auth.email.VerificationCodeGenerator;
import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.auth.service.RefreshTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.mail.MailService;
import com.harucut.common.mail.MailTemplate;
import com.harucut.user.entity.User;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.mail.MailException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PasswordResetService {

    private static final String SUBJECT = "[Harucut] 비밀번호 재설정 코드입니다.";
    private static final String TEMPLATE = "templates/mail/password-reset-code.html";

    private final VerificationCodeGenerator generator;
    private final PasswordResetRepository repository;
    private final EmailRateLimit emailRateLimit;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final MailService mailService;

    /*
     * 코드는 **계정에 저장된 주소**로만 보내고, 그 주소를 열쇠로 둔다(2026-11-30 보안 점검).
     *
     * users.email 은 악센트·대소문자를 가리지 않는 utf8mb4_unicode_ci 라 `victim@gmàil.com` 으로 찾아도
     * `victim@gmail.com` 계정이 나온다. 예전에는 찾기만 그 비교로 하고 코드는 **입력한 주소**로 보냈다 — 비슷한 모양의
     * 다른 메일함(공격자가 가진 IDN 도메인 등)이 남의 계정 재설정 코드를 받을 수 있었다. 이제 입력은 계정을 찾는 데만 쓴다.
     */
    public void sendResetCode(String email) {
        if (!emailRateLimit.tryAcquireCooldown(email)) {
            throw new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS);
        }

        User user = userRepository.findByProviderAndEmail(Provider.HARUCUT, email)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.USER_NOT_FOUND));
        String registered = user.getEmail();
        // 쿨다운도 계정 주소로 건다 — 입력 주소로만 걸면 모양만 바꾼 주소로 갈아 가며 같은 사람에게 메일을 퍼붓고
        // 이미 보낸 코드를 덮어쓸 수 있다(Codex 리뷰 #78).
        boolean lookalike = !registered.equalsIgnoreCase(email);
        if (lookalike && !emailRateLimit.tryAcquireCooldown(registered)) {
            emailRateLimit.releaseCooldown(email);
            throw new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS);
        }
        Runnable releaseCooldowns = () -> {
            emailRateLimit.releaseCooldown(email);
            if (lookalike) {
                emailRateLimit.releaseCooldown(registered);
            }
        };

        // 코드를 바꾸기 전에 본다 — 상한에 걸려 메일을 못 보내면서 이미 보낸 유효 코드를 덮어쓰지 않게
        if (emailRateLimit.dailySendLimitExceeded()) {
            releaseCooldowns.run();
            throw new BusinessException(GlobalErrorCode.TOO_MANY_REQUESTS);
        }

        String code = generator.generate();
        repository.saveCode(registered, code);

        String html = MailTemplate.render(TEMPLATE, Map.of("code", code));

        try {
            mailService.sendHtml(registered, SUBJECT, html);
        } catch (MailException e) {
            releaseCooldowns.run();
            throw new BusinessException(AuthErrorCode.EMAIL_SEND_FAILED);
        }
    }

    public String verifyResetCode(String email, String code) {
        // 보낼 때와 같이 계정의 주소를 열쇠로 쓴다. 모양만 비슷한 주소로 물어도 같은 코드 하나를 같은 시도 상한으로 본다.
        User user = userRepository.findByProviderAndEmail(Provider.HARUCUT, email)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE));
        String registered = user.getEmail();
        String stored = repository.findCode(registered)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE));

        if (!stored.equalsIgnoreCase(code)) {
            if (emailRateLimit.codeAttemptsExceeded(registered)) {
                repository.removeCode(registered);
                throw new BusinessException(AuthErrorCode.TOO_MANY_REQUESTS);
            }
            throw new BusinessException(AuthErrorCode.INVALID_VERIFICATION_CODE);
        }

        repository.removeCode(registered);

        // 증표는 주소가 아니라 바뀌지 않는 계정 id 에 묶는다 — 쓸 때 주소 비교를 다시 거치지 않는다.
        String resetToken = UUID.randomUUID().toString();
        repository.saveToken(resetToken, user.getPublicId());

        return resetToken;
    }

    @Transactional
    public void resetPassword(String resetToken, String newPassword) {
        String publicId = repository.consumeToken(resetToken)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.INVALID_TOKEN));

        User user = userRepository.findByPublicId(publicId)
                .filter(found -> found.getProvider() == Provider.HARUCUT)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.USER_NOT_FOUND));

        refreshTokenService.revokeAll(user.getPublicId());
        user.changePassword(passwordEncoder.encode(newPassword));
    }
}
