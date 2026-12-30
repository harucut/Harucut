package com.harucut.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;

@Configuration
public class TimeConfig {

    // DB 의 datetime(6) 과 같은 마이크로초까지만 센다. 리눅스의 now() 는 나노초라, 그대로 두면 저장 직후 돌려준 시각과
    // 다시 읽은 시각이 다르다 — 맥은 원래 마이크로초라 로컬 시험은 통과하고 CI·운영에서만 어긋났다
    @Bean
    public Clock clock() {
        return Clock.tick(Clock.system(ZoneId.of("Asia/Seoul")), Duration.ofNanos(1_000));
    }
}
