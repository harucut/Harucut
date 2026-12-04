package com.harucut.support.mysql;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * V41(쿠폰 삭제)은 남은 쿠폰 구독 행의 값을 거둔 뒤 enum 을 줄인다. 빈 DB 적용(FlywayMysqlMigrationTest)만으로는
 * GRANTED·COUPON 행이 남았을 때 enum 축소가 잘리지 않는지 보이지 않으므로, V40 까지 올린 DB 에 행을 넣고 V41 을 적용한다.
 */
@Tag("mysql")
@Testcontainers
@DisplayName("V41 쿠폰 삭제 — 실제 MySQL, 기존 데이터")
class CouponDropMigrationMysqlTest {

    @Container
    static MySQLContainer mysql = new MySQLContainer("mysql:8.0")
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci");

    @Test
    @DisplayName("쿠폰 구독은 BASIC·EXPIRED 로 끝나고, 웹 구독은 그대로, 쿠폰 테이블·예약 열은 사라진다")
    void dropsCouponAndEndsGrants() throws SQLException {
        flyway("40").migrate();
        try (Connection c = connection(); Statement st = c.createStatement()) {
            long granted = user(st, "Grant0000001");
            long reserved = user(st, "Reserve00001");
            long web = user(st, "WebPaid00001");
            st.executeUpdate("""
                    INSERT INTO coupon (created_at, updated_at, active, code, grant_tier, name, public_id, redeemed_count)
                    VALUES (NOW(6), NOW(6), b'1', 'FREE-PRO', 'PRO', '무료', 'Coupon000001', 1)""");
            st.executeUpdate("""
                    INSERT INTO user_coupon (created_at, updated_at, public_id, redeemed_at, status, user_id, coupon_id)
                    VALUES (NOW(6), NOW(6), 'UserCoupon01', NOW(6), 'REDEEMED', %d, (SELECT coupon_id FROM coupon))""".formatted(granted));
            subscription(st, granted, "PRO", "GRANTED", "COUPON", "NULL", false);
            subscription(st, reserved, "PLUS", "CANCELED", "WEB", "(SELECT user_coupon_id FROM user_coupon)", false);
            subscription(st, web, "PLUS", "ACTIVE", "WEB", "NULL", true);
        }

        flyway(null).migrate();

        try (Connection c = connection(); Statement st = c.createStatement()) {
            ResultSet rows = st.executeQuery("""
                    SELECT u.public_id, s.plan_tier, s.subscription_status, s.source, s.current_period_end, s.auto_renew
                    FROM user_subscription s JOIN users u ON u.user_id = s.user_id ORDER BY u.public_id""");
            rows.next();   // Grant0000001
            assertThat(rows.getString("plan_tier")).isEqualTo("BASIC");
            assertThat(rows.getString("subscription_status")).isEqualTo("EXPIRED");
            assertThat(rows.getString("source")).isNull();
            assertThat(rows.getObject("current_period_end")).isNull();
            rows.next();   // Reserve00001 — 예약만 사라지고 웹 해지 구독은 그대로
            assertThat(rows.getString("subscription_status")).isEqualTo("CANCELED");
            assertThat(rows.getString("source")).isEqualTo("WEB");
            assertThat(rows.getString("plan_tier")).isEqualTo("PLUS");
            rows.next();   // WebPaid00001
            assertThat(rows.getString("subscription_status")).isEqualTo("ACTIVE");
            assertThat(rows.getBoolean("auto_renew")).isTrue();

            assertThat(st.executeQuery("SHOW TABLES LIKE '%coupon%'").next()).as("쿠폰 테이블이 남아 있다").isFalse();
            assertThat(st.executeQuery("SHOW COLUMNS FROM user_subscription LIKE 'reserved_user_coupon_id'").next())
                    .as("쿠폰 예약 열이 남아 있다").isFalse();
            ResultSet status = st.executeQuery("SHOW COLUMNS FROM user_subscription LIKE 'subscription_status'");
            status.next();
            assertThat(status.getString("Type")).doesNotContain("GRANTED");
            ResultSet source = st.executeQuery("SHOW COLUMNS FROM user_subscription LIKE 'source'");
            source.next();
            assertThat(source.getString("Type")).doesNotContain("COUPON");
        }
    }

    private static long user(Statement st, String publicId) throws SQLException {
        st.executeUpdate("""
                INSERT INTO users (created_at, updated_at, email, profile_image_url, provider, public_id, user_role, user_status, username)
                VALUES (NOW(6), NOW(6), '%s@harucut.com', '', 'HARUCUT', '%s', 'ROLE_USER', 'ACTIVE', '%s')""".formatted(publicId, publicId, publicId));
        ResultSet id = st.executeQuery("SELECT user_id FROM users WHERE public_id = '" + publicId + "'");
        id.next();
        return id.getLong(1);
    }

    private static void subscription(Statement st, long userId, String tier, String status, String source,
                                     String reservedUserCouponId, boolean autoRenew) throws SQLException {
        st.executeUpdate("""
                INSERT INTO user_subscription (created_at, updated_at, auto_renew, current_period_start, current_period_end,
                    plan_tier, reserved_user_coupon_id, subscription_status, user_id, version, source)
                VALUES (NOW(6), NOW(6), %s, NOW(6), DATE_ADD(NOW(6), INTERVAL 20 DAY), '%s', %s, '%s', %d, 0, '%s')"""
                .formatted(autoRenew ? "b'1'" : "b'0'", tier, reservedUserCouponId, status, userId, source));
    }

    private static Flyway flyway(String target) {
        var config = Flyway.configure()
                .dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            config.target(target);
        }
        return config.load();
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }
}
