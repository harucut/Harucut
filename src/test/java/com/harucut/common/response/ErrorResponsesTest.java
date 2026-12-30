package com.harucut.common.response;

import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.participant.exception.ParticipantErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ErrorResponses")
class ErrorResponsesTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("오류 코드의 HTTP 상태·JSON·UTF-8 로, GlobalExceptionHandler 와 같은 봉투(code·status·message)를 쓴다")
    void writesEnvelope() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        ErrorResponses.write(objectMapper, response, GlobalErrorCode.TOO_MANY_REQUESTS);

        assertThat(response.getStatus()).isEqualTo(429);
        // charset 을 직접 적는다 — Content-Type 헤더에 실려 나가야 한글 문구를 옛 클라이언트도 UTF-8 로 읽는다
        assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
        assertThat(response.getCharacterEncoding()).isEqualTo("UTF-8");
        JsonNode body = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("code").asString()).isEqualTo(GlobalErrorCode.TOO_MANY_REQUESTS.getCode());
        assertThat(body.path("status").asInt()).isEqualTo(429);
        assertThat(body.path("message").asString()).isEqualTo(GlobalErrorCode.TOO_MANY_REQUESTS.getMessage());
    }

    @Test
    @DisplayName("도메인 오류 코드도 그 코드의 상태로 나간다")
    void domainCode() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        ErrorResponses.write(objectMapper, response, ParticipantErrorCode.SESSION_INVALID);

        assertThat(response.getStatus()).isEqualTo(ParticipantErrorCode.SESSION_INVALID.getHttpStatus().value());
        assertThat(objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("code").asString())
                .isEqualTo(ParticipantErrorCode.SESSION_INVALID.getCode());
    }
}
