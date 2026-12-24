package com.harucut.auth.email;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@ExtendWith(MockitoExtension.class)
@DisplayName("메일 코드 저장소 — 가입 인증은 email:code, 비밀번호 재설정은 email:reset:code 키")
class EmailCodeRepositoryTest {

    private static final String EMAIL = "user@harucut.com";
    private static final String CODE = "ABC234";
    private static final Duration CODE_TTL = Duration.ofMinutes(5);

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private EmailCodeRepository repository;

    @BeforeEach
    void setUp() {
        repository = new EmailCodeRepository(redisTemplate);
    }

    @ParameterizedTest
    @CsvSource({"SIGNUP, email:code:user@harucut.com", "PASSWORD_RESET, email:reset:code:user@harucut.com"})
    @DisplayName("쓰임새의 키에 5분 TTL로 저장한다")
    void savesWithTtl(EmailCodePurpose purpose, String key) {
        givenValueOperations();

        repository.save(purpose, EMAIL, CODE);

        then(valueOperations).should().set(key, CODE, CODE_TTL);
    }

    @ParameterizedTest
    @CsvSource({"SIGNUP, email:code:user@harucut.com", "PASSWORD_RESET, email:reset:code:user@harucut.com"})
    @DisplayName("대문자 이메일로 들어와도 키는 소문자로 만든다")
    void lowercasesKey(EmailCodePurpose purpose, String key) {
        givenValueOperations();

        repository.save(purpose, "User@Harucut.com", CODE);

        then(valueOperations).should().set(key, CODE, CODE_TTL);
    }

    @ParameterizedTest
    @CsvSource({"SIGNUP, email:code:user@harucut.com", "PASSWORD_RESET, email:reset:code:user@harucut.com"})
    @DisplayName("저장된 코드를 주고, 없으면 빈 Optional을 준다")
    void findsOrEmpty(EmailCodePurpose purpose, String key) {
        givenValueOperations();
        given(valueOperations.get(key)).willReturn(CODE, (String) null);

        assertThat(repository.find(purpose, EMAIL)).contains(CODE);
        assertThat(repository.find(purpose, EMAIL)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"SIGNUP, email:code:user@harucut.com", "PASSWORD_RESET, email:reset:code:user@harucut.com"})
    @DisplayName("쓰임새의 키를 지운다")
    void removes(EmailCodePurpose purpose, String key) {
        repository.remove(purpose, EMAIL);

        then(redisTemplate).should().delete(key);
    }

    private void givenValueOperations() {
        given(redisTemplate.opsForValue()).willReturn(valueOperations);
    }
}
