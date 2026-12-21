package com.harucut.isolation;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*
 * 격리 검수가 대상을 계약(openapi.generated.json)에서 읽는 자리 — 손으로 고르지 않아 새 엔드포인트도 저절로 검사에 들어온다.
 */
final class ApiContract {

    private static final Path SPEC = Path.of("docs/api/openapi.generated.json");
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{(\\w+)}");
    private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete");

    private ApiContract() {
    }

    record Endpoint(String method, String template, boolean hasBody, List<String> requiredQuery) {
        String key() {
            return method.toUpperCase() + " " + template;
        }
    }

    // 계약에 적힌 순서대로, 경로가 조건에 맞는 것만
    static List<Endpoint> endpoints(ObjectMapper objectMapper, Predicate<String> path) throws IOException {
        JsonNode paths = objectMapper.readTree(Files.readString(SPEC)).path("paths");
        List<Endpoint> endpoints = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : paths.properties()) {
            if (!path.test(entry.getKey())) {
                continue;
            }
            for (Map.Entry<String, JsonNode> operation : entry.getValue().properties()) {
                if (METHODS.contains(operation.getKey())) {
                    endpoints.add(new Endpoint(operation.getKey(), entry.getKey(), operation.getValue().has("requestBody"),
                            requiredQuery(operation.getValue())));
                }
            }
        }
        return endpoints;
    }

    // 경로 변수와 필수 쿼리 변수에 값을 넣는다. 처음 보는 변수면 실패 — 그 테스트에 그 자원의 id 를 더해야 한다
    static String resolve(Endpoint endpoint, UnaryOperator<String> pathValue, UnaryOperator<String> queryValue) {
        String template = endpoint.template();
        Matcher matcher = PATH_VARIABLE.matcher(template);
        StringBuilder uri = new StringBuilder();
        while (matcher.find()) {
            String value = pathValue.apply(matcher.group(1));
            if (value == null) {
                throw new AssertionError(template + " — 처음 보는 경로 변수 {" + matcher.group(1) + "}: B 쪽 id 를 ids 에 더할 것");
            }
            matcher.appendReplacement(uri, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(uri);
        for (String name : endpoint.requiredQuery()) {
            String value = queryValue.apply(name);
            if (value == null) {
                throw new AssertionError(template + " — 처음 보는 필수 쿼리 변수 " + name + ": B 쪽 값을 ids 에 더할 것");
            }
            uri.append(uri.indexOf("?") < 0 ? '?' : '&').append(name).append('=').append(value);
        }
        return uri.toString();
    }

    private static List<String> requiredQuery(JsonNode operation) {
        List<String> names = new ArrayList<>();
        for (JsonNode parameter : operation.path("parameters")) {
            if ("query".equals(parameter.path("in").asString()) && parameter.path("required").asBoolean()) {
                names.add(parameter.path("name").asString());
            }
        }
        return names;
    }
}
