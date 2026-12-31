package com.harucut.participant.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ParticipationProperties — 빈도 상한")
class ParticipationPropertiesTest {

    @EnableConfigurationProperties(ParticipationProperties.class)
    static class Config {
    }

    @Test
    @DisplayName("기본은 세션 발급 1000, 추측 방지 30")
    void defaults() {
        new ApplicationContextRunner().withUserConfiguration(Config.class).run(context -> {
            ParticipationProperties properties = context.getBean(ParticipationProperties.class);
            assertThat(properties.sessionsPerMinute()).isEqualTo(1000);
            assertThat(properties.publicRequestsPerMinute()).isEqualTo(30);
        });
    }

    @Test
    @DisplayName(".env.example 에 적은 이름으로 세션 발급 상한만 바뀐다")
    void environmentVariable() {
        new ApplicationContextRunner().withUserConfiguration(Config.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment",
                                Map.of("EVENT_PARTICIPATION_SESSIONS_PER_MINUTE", "2000"))))
                .run(context -> {
                    ParticipationProperties properties = context.getBean(ParticipationProperties.class);
                    assertThat(properties.sessionsPerMinute()).isEqualTo(2000);
                    assertThat(properties.publicRequestsPerMinute()).isEqualTo(30);
                });
    }
}
