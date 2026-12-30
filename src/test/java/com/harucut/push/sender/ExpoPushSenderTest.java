package com.harucut.push.sender;

import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import com.harucut.push.service.PushMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@DisplayName("Expo 푸시 발송기")
class ExpoPushSenderTest {

    private static final String URL = "https://exp.host/--/api/v2/push/send";

    @Test
    @DisplayName("DeviceNotRegistered 인 토큰만 지울 대상으로 돌려준다 — 다른 오류는 남긴다")
    void returnsUnregistered() {
        RestClient.Builder builder = RestClient.builder().baseUrl(URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(HttpMethod.POST))
                .andExpect(jsonPath("$[0].to").value("ExpoPushToken[a]"))
                .andExpect(jsonPath("$[0].title").value("사진이 완성됐어요"))
                .andExpect(jsonPath("$[0].data.type").value("COMPOSE_DONE"))
                .andExpect(jsonPath("$[0].data.jobId").value("7"))
                .andRespond(withSuccess("""
                        {"data":[
                          {"status":"ok","id":"t-1"},
                          {"status":"error","message":"gone","details":{"error":"DeviceNotRegistered"}},
                          {"status":"error","message":"rate","details":{"error":"MessageRateExceeded"}}
                        ]}""", MediaType.APPLICATION_JSON));

        ExpoPushSender sender = new ExpoPushSender(builder.build());

        assertThat(sender.send(List.of("ExpoPushToken[a]", "ExpoPushToken[b]", "ExpoPushToken[c]"),
                PushMessage.composeDone(7L))).containsExactly("ExpoPushToken[b]");
        server.verify();
    }

    @Test
    @DisplayName("100건씩 나눠 보내고, 한 묶음이 실패해도 나머지는 보낸다(예외를 내지 않는다)")
    void batchesAndSwallowsFailure() {
        RestClient.Builder builder = RestClient.builder().baseUrl(URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(HttpMethod.POST)).andRespond(withServerError());
        server.expect(method(HttpMethod.POST)).andExpect(jsonPath("$.length()").value(5))
                .andRespond(withSuccess("{\"data\":[{\"status\":\"error\",\"details\":{\"error\":\"DeviceNotRegistered\"}}]}",
                        MediaType.APPLICATION_JSON));

        List<String> tokens = IntStream.range(0, ExpoPushSender.BATCH + 5).mapToObj(i -> "ExpoPushToken[" + i + "]").toList();

        assertThat(new ExpoPushSender(builder.build()).send(tokens, PushMessage.composeFailed(1L, "UNKNOWN")))
                .containsExactly("ExpoPushToken[100]");
        server.verify();
    }

    @Test
    @DisplayName("응답에 data 배열이 없거나 본문이 비면 지울 기기 없음으로 본다 — 실패로 치지 않는다")
    void noTicketArray() {
        for (String body : List.of("{}", "{\"data\":{\"status\":\"ok\"}}", "null")) {
            RestClient.Builder builder = RestClient.builder().baseUrl(URL);
            MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
            server.expect(method(HttpMethod.POST)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

            assertThat(new ExpoPushSender(builder.build()).send(List.of("ExpoPushToken[a]"), PushMessage.composeDone(7L)))
                    .as(body).isEmpty();
            server.verify();
        }
    }

    @Test
    @DisplayName("티켓이 보낸 토큰보다 많이 와도 보낸 만큼만 본다, status 가 error 가 아니면 details 가 있어도 지우지 않는다")
    void extraTicketsAndNonErrorStatus() {
        RestClient.Builder builder = RestClient.builder().baseUrl(URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(HttpMethod.POST)).andRespond(withSuccess("""
                {"data":[
                  {"status":"ok","details":{"error":"DeviceNotRegistered"}},
                  {"status":"error","details":{"error":"DeviceNotRegistered"}},
                  {"status":"error","details":{"error":"DeviceNotRegistered"}}
                ]}""", MediaType.APPLICATION_JSON));

        assertThat(new ExpoPushSender(builder.build()).send(List.of("ExpoPushToken[a]", "ExpoPushToken[b]"), PushMessage.composeDone(7L)))
                .containsExactly("ExpoPushToken[b]");
        server.verify();
    }

    @Test
    @DisplayName("운영 생성자 — Expo 고정 주소로 보내고, 액세스 토큰이 있으면 Bearer 로 싣고 없으면 Authorization 헤더가 없다")
    void productionConstructor() {
        List<URI> uris = new ArrayList<>();
        List<HttpHeaders> headers = new ArrayList<>();
        // 생성자가 요청 팩토리를 제 것으로 바꾸므로 MockRestServiceServer 는 못 쓴다 — 인터셉터가 나가기 전에 가로챈다
        RestClient.Builder builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            uris.add(request.getURI());
            headers.add(request.getHeaders());
            MockClientHttpResponse response = new MockClientHttpResponse("{\"data\":[]}".getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response;
        });

        new ExpoPushSender(builder, "expo-access").send(List.of("ExpoPushToken[a]"), PushMessage.composeDone(7L));
        new ExpoPushSender(builder, " ").send(List.of("ExpoPushToken[a]"), PushMessage.composeDone(7L));

        assertThat(uris).containsExactly(URI.create(URL), URI.create(URL));
        assertThat(headers.get(0).getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer expo-access");
        assertThat(headers.get(1).containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
    }

    @Test
    @DisplayName("보낼 기기가 없으면 Expo 를 부르지 않는다")
    void noTokens() {
        RestClient.Builder builder = RestClient.builder().baseUrl(URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        assertThat(new ExpoPushSender(builder.build()).send(List.of(), PushMessage.composeDone(7L))).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("응답 본문이 아예 없어도(빈 200) 지울 기기 없음으로 본다")
    void emptyResponseBody() {
        RestClient.Builder builder = RestClient.builder().baseUrl(URL);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(method(HttpMethod.POST)).andRespond(withSuccess());

        assertThat(new ExpoPushSender(builder.build()).send(List.of("ExpoPushToken[a]"), PushMessage.composeDone(7L))).isEmpty();
        server.verify();
    }
}
