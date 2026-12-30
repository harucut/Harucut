package com.harucut.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * V42~V46 을 적용하기 전에 막는 행(중복·고아)을 찾아, 있으면 어떤 행인지 적고 멈춘다. MySQL 은 DDL 을 되돌리지 못해 도중에 실패하면
 * 스키마가 반만 바뀌고 실패 이력이 남는다(flyway repair 필요) — 먼저 멈추면 V41 그대로라 V41 이미지로 바로 되돌릴 수 있다.
 * 확인 SQL 은 배포 전에 사람이 돌리는 파일과 같은 것이다.
 */
@Component
public class MigrationPrecheck implements FlywayMigrationStrategy {

    private static final String CHECKS = "db/precheck/v42-v46.sql";
    // 확인 SQL 은 V41 의 표를 읽고, 막힐 수 있는 것은 V44 까지다
    private static final MigrationVersion FROM = MigrationVersion.fromVersion("41");
    private static final MigrationVersion DONE = MigrationVersion.fromVersion("44");

    @Override
    public void migrate(Flyway flyway) {
        MigrationInfo current = flyway.info().current();
        if (current != null && !current.getVersion().isAtLeast(DONE.getVersion())) {
            if (!current.getVersion().isAtLeast(FROM.getVersion())) {
                // 더 옛 DB 는 V41 까지만 먼저 올린다 — 확인 없이 V42 로 이어지면 도중에 멈춘다
                Flyway.configure().configuration(flyway.getConfiguration()).target(FROM).load().migrate();
            }
            List<String> blocking = blockingRows(new JdbcTemplate(flyway.getConfiguration().getDataSource()));
            if (!blocking.isEmpty()) {
                throw new IllegalStateException("V42~V46 을 막는 행이 있어 V41 에서 멈춘다. " + CHECKS + " 로 확인하고 고친 뒤 다시 띄운다:\n"
                        + String.join("\n", blocking));
            }
        }
        flyway.migrate();
    }

    private static List<String> blockingRows(JdbcTemplate jdbc) {
        List<String> rows = new ArrayList<>();
        for (String statement : script().replaceAll("(?m)^--.*$", "").split(";")) {
            if (!statement.isBlank()) {
                rows.addAll(jdbc.query(statement, (row, index) ->
                        "- " + row.getString("problem") + ": id " + row.getLong("row_id") + " (" + row.getString("detail") + ")"));
            }
        }
        return rows;
    }

    private static String script() {
        try {
            return new ClassPathResource(CHECKS).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
