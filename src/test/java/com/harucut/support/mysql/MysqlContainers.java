package com.harucut.support.mysql;

import org.testcontainers.mysql.MySQLContainer;

// 운영과 같은 버전·문자 집합·정렬의 MySQL. 호출할 때마다 새 컨테이너다 — 클래스끼리 공유하지 않는다
final class MysqlContainers {

    private MysqlContainers() {
    }

    static MySQLContainer mysql() {
        return new MySQLContainer(ProductionImages.of("mysql"))
                .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci");
    }
}
