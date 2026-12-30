package com.harucut.auth.email;

import java.util.HashMap;
import java.util.Map;

/**
 * 메일로 보내는 6자리 코드의 쓰임새. 쓰임새마다 다른 것은 Redis 키 접두사·메일 제목·본문 문구뿐이고,
 * 발송과 검증의 흐름은 {@link EmailCodeFlow} 하나다.
 */
public enum EmailCodePurpose {

    SIGNUP("email:code:", "[Harucut] 회원가입 이메일 인증 코드입니다.", Map.of(
            "title", "이메일 인증",
            "heading", "이메일 인증 코드",
            "lead1", "오늘의 순간을 안전하게 기록하기 위해",
            "lead2", "먼저 이메일을 인증해 주세요.",
            "greeting", "안녕하세요. Harucut을 이용해 주셔서 감사합니다.",
            "instruction", "아래 인증 코드를 회원가입 화면에 입력하여 인증을 완료해주세요.",
            "label", "Verification Code",
            "codeName", "인증 코드",
            "ifUnrequested", "무시하셔도 됩니다.")),

    PASSWORD_RESET("email:reset:code:", "[Harucut] 비밀번호 재설정 코드입니다.", Map.of(
            "title", "비밀번호 재설정",
            "heading", "비밀번호 재설정 코드",
            "lead1", "비밀번호를 다시 설정하려면",
            "lead2", "아래 코드를 입력해 주세요.",
            "greeting", "안녕하세요. 비밀번호 재설정 요청을 접수했습니다.",
            "instruction", "아래 코드를 비밀번호 재설정 화면에 입력하여 본인 확인을 완료해주세요.",
            "label", "Reset Code",
            "codeName", "재설정 코드",
            "ifUnrequested", "무시해 주세요. <strong>비밀번호는 변경되지 않습니다.</strong>"));

    private final String keyPrefix;
    private final String subject;
    private final Map<String, String> mailTexts;

    EmailCodePurpose(String keyPrefix, String subject, Map<String, String> mailTexts) {
        this.keyPrefix = keyPrefix;
        this.subject = subject;
        this.mailTexts = mailTexts;
    }

    String keyPrefix() {
        return keyPrefix;
    }

    String subject() {
        return subject;
    }

    /** 본문 템플릿(templates/mail/code.html)의 자리에 넣을 값 — 이 쓰임새의 문구와 코드 */
    Map<String, String> mailValues(String code) {
        Map<String, String> values = new HashMap<>(mailTexts);
        values.put("code", code);
        return values;
    }
}
