package com.harucut.support;

import org.springframework.test.context.TestPropertySource;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 시험 트랜잭션 없이 커밋해 행을 남기는 시험. 속성이 달라 컨텍스트(와 H2)를 롤백하는 시험들과 나누지 않는다 —
 * 나누면 표 전체를 세는 시험이 실행 순서에 따라 깨진다. 안 붙이고 행을 남기면 {@link LeftoverRowsListener} 가 그 클래스를 실패시킨다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@TestPropertySource(properties = "harucut.test.commits-rows=true")
public @interface CommitsRows {
}
