package com.harucut.support.mysql;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/** 운영 compose 에 적힌 이미지 그대로 시험한다 — DB·Redis 를 올리는 PR 이 새 버전으로 시험받게 한다 */
final class ProductionImages {

    private ProductionImages() {
    }

    static String of(String repository) {
        String prefix = "image: " + repository + ":";
        try (Stream<String> lines = Files.lines(Path.of("deploy/prod/compose.yml"))) {
            return lines.map(String::strip).filter(line -> line.startsWith(prefix))
                    .findFirst().orElseThrow().substring("image: ".length());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
