package com.harucut.support;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.ErrorCode;
import org.assertj.core.api.ThrowableAssert;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 통합 시험이 응답 봉투({code, status, message, data})와 BusinessException 을 확인하는 공통 단언
public final class ApiAssertions {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ApiAssertions() {
    }

    /** 응답 본문 전체 */
    public static JsonNode body(MvcTestResult result) {
        try {
            return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 상태 코드를 확인하고 봉투의 data 를 돌려준다. 실패하면 본문을 메시지에 싣는다 */
    public static JsonNode data(MvcTestResult result, int status) {
        JsonNode body = body(result);
        assertThat(result.getResponse().getStatus()).as(body.toString()).isEqualTo(status);
        return body.path("data");
    }

    /** 상태 코드와 봉투의 오류 코드 */
    public static void assertCode(MvcTestResult result, int status, String code) {
        JsonNode body = body(result);
        assertThat(result.getResponse().getStatus()).as(body.toString()).isEqualTo(status);
        assertThat(body.path("code").asString()).isEqualTo(code);
    }

    /** 서비스 호출이 이 오류 코드의 BusinessException 을 던진다 */
    public static void assertCode(ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(code);
    }
}
