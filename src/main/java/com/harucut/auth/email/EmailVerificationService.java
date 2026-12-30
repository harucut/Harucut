package com.harucut.auth.email;

import com.harucut.auth.exception.AuthErrorCode;
import com.harucut.common.exception.BusinessException;
import com.harucut.user.enums.Provider;
import com.harucut.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class EmailVerificationService {

    private final EmailCodeFlow emailCodeFlow;
    private final EmailVerificationRepository repository;
    private final UserRepository userRepository;

    public void sendVerificationCode(String email) {
        emailCodeFlow.acquireCooldown(email);

        if (userRepository.existsByProviderAndEmail(Provider.HARUCUT, email)) {
            throw new BusinessException(AuthErrorCode.EMAIL_ALREADY_IN_USE);
        }

        emailCodeFlow.send(EmailCodePurpose.SIGNUP, email, List.of(email));
    }

    public void verifyCode(String email, String code) {
        emailCodeFlow.verify(EmailCodePurpose.SIGNUP, email, code);
        repository.markVerified(email);
    }

    public void requireVerified(String email) {
        if (!repository.isVerified(email)) {
            throw new BusinessException(AuthErrorCode.EMAIL_NOT_VERIFIED);
        }
    }

    public void clearVerified(String email) {
        repository.removeVerified(email);
    }
}
