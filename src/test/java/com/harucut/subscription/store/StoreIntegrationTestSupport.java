package com.harucut.subscription.store;

import com.harucut.support.AccessCookies;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.user.entity.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 스토어 구독 통합 시험이 함께 쓰는 목 증빙("mock:" + JSON)과 구매·복원 요청 */
abstract class StoreIntegrationTestSupport {

    protected static final String PLUS = "harucut.plus.monthly";
    protected static final String PRO = "harucut.pro.monthly";

    @Autowired protected MockMvcTester mvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected JwtTokenService jwtTokenService;

    protected String proof(String storeKey, String productId, LocalDateTime expiresAt, Map<String, Object> extra) {
        return "mock:" + objectMapper.writeValueAsString(transaction(storeKey, expiresAt, extra, productId));
    }

    protected static Map<String, Object> transaction(String storeKey, LocalDateTime expiresAt, Map<String, Object> extra, String productId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("storeKey", storeKey);
        body.put("productId", productId);
        body.put("expiresAt", expiresAt.toString());
        body.putAll(extra);
        // 서명 시각 — 만든 순간으로 고정한다(같은 증빙을 다시 내면 같은 시각이다)
        body.putIfAbsent("signedAt", LocalDateTime.now().toString());
        return body;
    }

    protected MvcTestResult purchase(User who, String platform, String productId, String proof) {
        return call(who, "/api/auth/subscriptions/store-purchases",
                objectMapper.writeValueAsString(Map.of("platform", platform, "productId", productId, "proof", proof)));
    }

    protected MvcTestResult restore(User who, String platform, List<Map<String, String>> items) {
        return call(who, "/api/auth/subscriptions/store-purchases/restore",
                objectMapper.writeValueAsString(Map.of("platform", platform, "items", items)));
    }

    protected MvcTestResult call(User who, String uri, String body) {
        return mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(body)
                .header(HttpHeaders.AUTHORIZATION, AccessCookies.bearer(jwtTokenService, who))
                .exchange();
    }
}
