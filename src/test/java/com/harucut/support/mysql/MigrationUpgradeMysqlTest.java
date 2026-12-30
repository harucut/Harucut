package com.harucut.support.mysql;

import com.harucut.config.MigrationPrecheck;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/*
 * V41 까지 적용되고 데이터가 든 DB 를 V42~ 로 올린다. 빈 DB 에 처음부터 올리는 것은 FlywayMysqlMigrationTest 가 본다.
 * 스프링 없이 Flyway 만 돌린다 — 앱이 기동할 때 쓰는 MigrationPrecheck 로 올린다.
 */
@Tag("mysql")
@Testcontainers
@DisplayName("V41 → 최신 — 데이터가 있는 실제 MySQL")
class MigrationUpgradeMysqlTest {

    @Container
    static MySQLContainer mysql = MysqlContainers.mysql();

    private JdbcTemplate jdbc;
    private Flyway flyway;

    @BeforeEach
    void legacyDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        flyway = Flyway.configure().dataSource(dataSource).cleanDisabled(false).load();
        flyway.clean();
        Flyway.configure().dataSource(dataSource).target("41").load().migrate();

        user(1, "ACTIVE");
        user(2, "DELETED_REQUESTED");
        user(3, "DELETED");
        insert("workspace", Map.of("workspace_id", 1, "public_id", "ws1", "type", "ORGANIZATION", "name", "웨딩홀"));
        for (int id : new int[]{3, 7, 12}) {
            insert("event", Map.ofEntries(Map.entry("event_id", id), Map.entry("public_id", "ev" + id), Map.entry("workspace_id", 1),
                    Map.entry("slug", "ev" + id), Map.entry("name", "행사" + id), Map.entry("status", "ARCHIVED"), Map.entry("paused", false),
                    Map.entry("timezone", "Asia/Seoul"), Map.entry("byod_enabled", true), Map.entry("booth_enabled", true),
                    Map.entry("result_retention_days", 30), Map.entry("settings_draft", "{}"), Map.entry("settings_version", 1),
                    Map.entry("created_by_user_id", 1)));
        }
        contract(1, "EVENT", "7,3,12");
        contract(2, "WORKSPACE", null);
        contract(3, "EVENT", "7");
        insert("booth_device", Map.of("booth_device_id", 1, "public_id", "bd1", "workspace_id", 1, "event_id", 7, "name", "입구",
                "status", "PENDING_PAIRING", "credential_version", 0));
        pairing(1, "AAAA", "CLOSED");
        pairing(2, "AAAA", "CLOSED");
        pairing(3, "AAAA", "OPEN");
        pairing(4, "BBBB", "OPEN");
        insert("project", Map.of("project_id", 1, "public_id", "pj1", "workspace_id", 1, "name", "시즌"));
        for (int userId = 1; userId <= 3; userId++) {
            insert("project_membership", Map.of("project_id", 1, "user_id", userId, "operations", "", "permissions", ""));
        }
        billingKey(1, 1);
        order(1, 3);   // 탈퇴(익명화)한 회원의 결제 기록은 남아 있다
        subscription(1, 1);
    }

    @Test
    @DisplayName("행사 목록은 순서 그대로 옮기고, 익명화한 회원의 프로젝트 권한만 지우고, 새 제약이 걸린다 — 옛 칸은 남는다")
    void upgradesWithData() {
        new MigrationPrecheck().migrate(flyway);

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(jdbc.queryForList("SELECT CONCAT(contract_id, ':', event_id) FROM contract_event ORDER BY contract_id, sort_order", String.class))
                .containsExactly("1:7", "1:3", "1:12", "3:7");
        assertThat(jdbc.queryForList("SELECT DISTINCT sort_order FROM contract_event WHERE contract_id = 1 ORDER BY sort_order", Integer.class))
                .containsExactly(0, 1, 2);
        assertThat(jdbc.queryForObject("SELECT event_ids FROM contract WHERE contract_id = 1", String.class)).isEqualTo("7,3,12");
        assertThat(jdbc.queryForList("SELECT user_id FROM project_membership ORDER BY user_id", Long.class)).containsExactly(1L, 2L);
        assertThat(count("payment_order")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event WHERE cleaned_at IS NULL", Integer.class)).isEqualTo(3);

        assertThatThrownBy(() -> pairing(5, "BBBB", "OPEN")).isInstanceOf(DuplicateKeyException.class);
        pairing(6, "BBBB", "CLOSED");
        jdbc.update("UPDATE booth_pairing SET status = 'CLOSED' WHERE booth_pairing_id = 4");
        pairing(7, "BBBB", "OPEN");   // 닫히면 같은 앞자리를 다시 쓸 수 있다
        assertThatThrownBy(() -> billingKey(9, 999)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> order(9, 999)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> subscription(9, 999)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO contract_event VALUES (1, 7, 3)")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    @DisplayName("막는 행이 있으면 스키마를 건드리지 않고 어떤 행인지 적어 멈춘다 — 고치면 그대로 올라간다")
    void stopsBeforeTouchingSchema() {
        contract(4, "EVENT", "7,x");
        contract(5, "EVENT", "7,99");
        contract(6, "EVENT", "3,3");
        pairing(8, "BBBB", "OPEN");
        billingKey(21, 901);
        order(22, 902);
        subscription(23, 903);
        withoutForeignKeys("INSERT INTO export_job_item (export_job_item_id, export_job_id, compose_job_id, sort_order) VALUES (31, 5, 6, 0), (32, 5, 6, 1)");

        assertThatThrownBy(() -> new MigrationPrecheck().migrate(flyway)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("읽을 수 없다: id 4 (7,x)")
                .hasMessageContaining("없는 행사가 있다: id 5 (event_id=99)")
                .hasMessageContaining("같은 행사가 두 번 있다: id 6 (event_id=3)")
                .hasMessageContaining("lookup=BBBB booth_pairing_id=4,8")
                .hasMessageContaining("export_job_item_id=31,32")
                .hasMessageContaining("billing_key 의 회원이 없다: id 21 (user_id=901)")
                .hasMessageContaining("payment_order 의 회원이 없다: id 22 (user_id=902)")
                .hasMessageContaining("user_subscription 의 회원이 없다: id 23 (user_id=903)");

        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("41");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'contract_event'",
                Integer.class)).isZero();
        assertThat(count("project_membership")).isEqualTo(3);
        assertThat(count("billing_key")).isEqualTo(2);

        jdbc.update("DELETE FROM contract WHERE contract_id IN (4, 5, 6)");
        jdbc.update("UPDATE booth_pairing SET status = 'CLOSED' WHERE booth_pairing_id = 4");
        jdbc.update("DELETE FROM billing_key WHERE billing_key_id = 21");
        jdbc.update("DELETE FROM payment_order WHERE payment_order_id = 22");
        jdbc.update("DELETE FROM user_subscription WHERE user_subscription_id = 23");
        withoutForeignKeys("DELETE FROM export_job_item WHERE export_job_id = 5");
        new MigrationPrecheck().migrate(flyway);

        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    @DisplayName("V40 이하의 DB 도 V41 까지 올린 뒤 확인한다 — 막는 행이 있으면 V41 에서 멈추고, 고치면 끝까지 올라간다")
    void olderDatabaseIsCheckedToo() {
        flyway.clean();
        Flyway.configure().configuration(flyway.getConfiguration()).target("40").load().migrate();
        user(1, "ACTIVE");
        billingKey(1, 1);
        billingKey(21, 901);

        assertThatThrownBy(() -> new MigrationPrecheck().migrate(flyway)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("billing_key 의 회원이 없다: id 21 (user_id=901)");
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("41");

        jdbc.update("DELETE FROM billing_key WHERE billing_key_id = 21");
        new MigrationPrecheck().migrate(flyway);

        assertThat(flyway.info().pending()).isEmpty();
        assertThat(count("billing_key")).isEqualTo(1);
    }

    // ── helpers ──────────────────────────────

    private void user(int id, String status) {
        insert("users", Map.of("user_id", id, "email", "u" + id + "@example.com", "profile_image_url", "", "provider", "KAKAO",
                "provider_id", "p" + id, "public_id", "us" + id, "user_role", "ROLE_USER", "user_status", status, "username", "u" + id));
    }

    private void contract(int id, String scope, String eventIds) {
        insert("contract", Map.ofEntries(Map.entry("contract_id", id), Map.entry("public_id", "ct" + id), Map.entry("workspace_id", 1),
                Map.entry("contractor_name", "웨딩홀"), Map.entry("scope", scope), Map.entry("currency", "KRW"),
                Map.entry("starts_at", "2026-12-01 00:00:00"), Map.entry("ends_at", "2027-12-01 00:00:00"), Map.entry("compose_quota", 10),
                Map.entry("features", ""), Map.entry("status", "DRAFT"), Map.entry("created_by_user_id", 1)));
        jdbc.update("UPDATE contract SET event_ids = ? WHERE contract_id = ?", eventIds, id);
    }

    private void pairing(int id, String lookup, String status) {
        insert("booth_pairing", Map.of("booth_pairing_id", id, "booth_device_id", 1, "lookup", lookup, "secret_hash", "h",
                "expires_at", "2026-12-01 00:00:00", "failed_attempts", 0, "status", status));
    }

    private void billingKey(int id, int userId) {
        insert("billing_key", Map.of("billing_key_id", id, "billing_key_value", "bk" + id, "pg_provider", "MOCK", "status", "ACTIVE", "user_id", userId));
    }

    private void order(int id, int userId) {
        insert("payment_order", Map.of("payment_order_id", id, "amount", 100, "idempotency_key", "k" + id, "order_type", "INITIAL",
                "public_id", "po" + id, "status", "PAID", "target_tier", "PRO", "user_id", userId));
    }

    private void subscription(int id, int userId) {
        insert("user_subscription", Map.of("user_subscription_id", id, "auto_renew", true, "plan_tier", "PRO",
                "subscription_status", "ACTIVE", "user_id", userId, "version", 0));
    }

    private void insert(String table, Map<String, Object> values) {
        Map<String, Object> row = new LinkedHashMap<>(values);
        row.put("created_at", "2026-12-01 00:00:00");
        row.put("updated_at", "2026-12-01 00:00:00");
        jdbc.update("INSERT INTO `" + table + "` (`" + String.join("`, `", row.keySet()) + "`) VALUES ("
                + String.join(", ", row.keySet().stream().map(key -> "?").toList()) + ")", row.values().toArray());
    }

    // 세션 변수라 한 연결에서 끝낸다 — 묶음·합성 작업까지 만들지 않고 겹친 항목만 넣는다
    private void withoutForeignKeys(String sql) {
        jdbc.execute((Connection connection) -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET FOREIGN_KEY_CHECKS = 0");
                return statement.executeUpdate(sql);
            }
        });
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
