package com.harucut.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * 앱의 시각은 모두 Clock 빈에서 나오고 DB(datetime(6))와 같은 마이크로초까지만 센다.
 * 리눅스의 now() 는 나노초라, 어기면 저장 직후의 값과 다시 읽은 값이 달라져 CI 에서만 시험이 깨진다(2026-11-02 두 번, 12-30 한 번).
 */
@DisplayName("시각은 Clock 빈으로, 마이크로초까지")
class ClockConventionTest {

    private static final Pattern CLOCKLESS = Pattern.compile(
            "\\b(LocalDateTime|LocalDate|LocalTime|OffsetDateTime|ZonedDateTime|Instant)\\.now\\(\\s*\\)");

    @Test
    @DisplayName("Clock 빈은 마이크로초보다 잘게 세지 않는다")
    void ticksInMicros() {
        var clock = new TimeConfig().clock();
        assertThat(IntStream.range(0, 1_000).map(i -> clock.instant().getNano() % 1_000).distinct().toArray()).containsExactly(0);
    }

    @Test
    @DisplayName("운영 코드는 시계 없는 now() 를 부르지 않는다")
    void noClocklessNow() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            List<Path> sources = files.filter(path -> path.toString().endsWith(".java")).toList();
            assertThat(sources).hasSizeGreaterThan(300);
            assertThat(sources).filteredOn(path -> CLOCKLESS.matcher(read(path)).find()).isEmpty();
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
