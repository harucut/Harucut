package com.harucut.common.utils;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

// 저장 시각(LocalDateTime, Clock 의 시간대)과 API 시각(OffsetDateTime) 사이의 변환. null 은 null 로 돌려준다
public final class Times {

    private Times() {
    }

    public static OffsetDateTime offset(LocalDateTime value, Clock clock) {
        return value == null ? null : value.atZone(clock.getZone()).toOffsetDateTime();
    }

    public static LocalDateTime local(OffsetDateTime value, Clock clock) {
        return value == null ? null : value.atZoneSameInstant(clock.getZone()).toLocalDateTime();
    }
}
