package com.harucut.common.response;

import com.harucut.common.exception.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

// 컨트롤러에 닿기 전(보안 필터·진입점)에 거절할 때 쓰는 오류 응답. GlobalExceptionHandler 가 내는 것과 같은 봉투다
public final class ErrorResponses {

    private ErrorResponses() {
    }

    public static void write(ObjectMapper objectMapper, HttpServletResponse response, ErrorCode code) throws IOException {
        response.setStatus(code.getHttpStatus().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getOutputStream(), Response.error(code));
    }
}
