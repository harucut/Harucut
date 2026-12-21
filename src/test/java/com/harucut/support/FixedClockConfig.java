package com.harucut.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

@TestConfiguration
public class FixedClockConfig {

    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    public static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 7, 22, 10, 0);

    @Bean
    public Clock clock() {
        return at(FIXED_NOW);
    }

    /** 서울 시간대의 이 시각에 멈춘 시계 — Spring 없이 도는 단위 시험이 직접 만든다 */
    public static Clock at(LocalDateTime now) {
        return Clock.fixed(now.atZone(ZONE).toInstant(), ZONE);
    }
}
