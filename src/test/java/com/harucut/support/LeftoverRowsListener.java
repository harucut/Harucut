package com.harucut.support;

import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListener;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

/**
 * 컨텍스트를 나눠 쓰는 시험이 행을 남기면 뒤의 엉뚱한 시험이 깨진다(2026-12-30 부스 시험). 남긴 클래스를 바로 실패시킨다.
 * META-INF/spring.factories 로 모든 시험에 걸린다. 따로 쓰는 DB(@CommitsRows)와 MySQL 시험은 보지 않는다.
 */
public class LeftoverRowsListener implements TestExecutionListener, Ordered {

    private static final Map<ApplicationContext, Map<String, Long>> BASELINES = Collections.synchronizedMap(new WeakHashMap<>());

    // 시험 트랜잭션보다 바깥 — 시작 전에 세고, 롤백이 끝난 뒤에 견준다
    @Override
    public int getOrder() {
        return 3_000;
    }

    @Override
    public void beforeTestMethod(TestContext testContext) throws SQLException {
        ApplicationContext context = testContext.getApplicationContext();
        if (!BASELINES.containsKey(context)) {
            BASELINES.put(context, rowCounts(context));
        }
    }

    @Override
    public void afterTestClass(TestContext testContext) throws SQLException {
        if (!testContext.hasApplicationContext()) {
            return;
        }
        ApplicationContext context = testContext.getApplicationContext();
        Map<String, Long> before = BASELINES.get(context);
        if (before == null || context.getEnvironment().getProperty("harucut.test.commits-rows", Boolean.class, false)) {
            return;
        }
        deleteOrphanedPersonalWorkspaces(context);
        Map<String, Long> after = rowCounts(context);
        if (!after.equals(before)) {
            BASELINES.put(context, after);   // 뒤 클래스까지 함께 실패시키지 않는다
            Map<String, Long> changed = new TreeMap<>(after);
            changed.entrySet().removeAll(before.entrySet());
            throw new AssertionError(testContext.getTestClass().getSimpleName()
                    + " 이 행을 남겼습니다(표=지금 행 수) " + changed + " — @Transactional 로 롤백하거나 @CommitsRows 를 붙이세요");
        }
    }

    // 개인 공간은 새 트랜잭션에서 만들어(PersonalWorkspaceCreator) 롤백되지 않는다. 주인 회원은 롤백됐으므로 주인 없는 것만 치운다
    private static void deleteOrphanedPersonalWorkspaces(ApplicationContext context) {
        DataSource dataSource = context.getBeanProvider(DataSource.class).getIfAvailable();
        if (dataSource == null || BASELINES.get(context).isEmpty()) {
            return;
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String orphaned = "personal_owner_user_id not in (select user_id from users)";
        jdbc.update("delete from workspace_membership where workspace_id in (select workspace_id from workspace where " + orphaned + ")");
        jdbc.update("delete from workspace where " + orphaned);
    }

    private static Map<String, Long> rowCounts(ApplicationContext context) throws SQLException {
        DataSource dataSource = context.getBeanProvider(DataSource.class).getIfAvailable();
        Map<String, Long> counts = new TreeMap<>();
        if (dataSource == null) {
            return counts;
        }
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.getMetaData().getURL().startsWith("jdbc:h2:")) {
                return counts;
            }
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.queryForList("select table_name from information_schema.tables where table_schema = 'PUBLIC'", String.class)
                .forEach(table -> counts.put(table, jdbc.queryForObject("select count(*) from \"" + table + "\"", Long.class)));
        return counts;
    }
}
