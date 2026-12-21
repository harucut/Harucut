package com.harucut.support.mysql;

import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 실제 MySQL(Testcontainers) 위에서 Flyway 스키마로 도는 시험. 기본 test 에서는 빠지고 {@code ./gradlew mysqlTest} 로 돈다.
 * 컨테이너는 클래스마다 제 것을 띄운다 — 각 클래스가 {@code @Container @ServiceConnection static MySQLContainer mysql = MysqlContainers.mysql();} 을 선언한다.
 * 속성을 더 주는 시험은 이 애너테이션 대신 원래 네 줄을 쓴다(@SpringBootTest 의 properties 를 덮게 되므로).
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@Tag("mysql")
@Testcontainers
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
})
@ActiveProfiles("test")
@interface MysqlTest {
}
