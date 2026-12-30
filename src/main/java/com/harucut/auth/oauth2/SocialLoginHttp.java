package com.harucut.auth.oauth2;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * 소셜 로그인이 제공자를 부르는 두 호출(토큰 교환·사용자 정보)에 제한 시간을 둔다.
 * Spring Security 가 스스로 만드는 클라이언트에는 제한이 없어, 제공자가 멈추면 요청 스레드가 끝없이 묶인다.
 * 제한 말고는 Spring Security 의 기본 구성(변환기·오류 처리)과 같다.
 */
public final class SocialLoginHttp {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private SocialLoginHttp() {
    }

    /** 인가 코드 → 토큰 */
    @SuppressWarnings("removal")   // ResponseErrorHandler — Spring Security 7.2 의 기본 클라이언트도 이것을 쓴다. 그쪽이 바꾸면 따라간다
    public static RestClientAuthorizationCodeTokenResponseClient tokenClient() {
        RestClientAuthorizationCodeTokenResponseClient client = new RestClientAuthorizationCodeTokenResponseClient();
        client.setRestClient(RestClient.builder()
                .requestFactory(requestFactory())
                .configureMessageConverters(converters -> converters
                        .addCustomConverter(new FormHttpMessageConverter())
                        .addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build());
        return client;
    }

    /** 사용자 정보 조회 */
    @SuppressWarnings("removal")   // RestTemplate — DefaultOAuth2UserService 가 받는 것이 RestOperations 뿐이다(Spring Security 7.2)
    static DefaultOAuth2UserService userService() {
        RestTemplate restTemplate = new RestTemplate(requestFactory());
        restTemplate.setErrorHandler(new OAuth2ErrorResponseErrorHandler());
        DefaultOAuth2UserService service = new DefaultOAuth2UserService();
        service.setRestOperations(restTemplate);
        return service;
    }

    private static ClientHttpRequestFactory requestFactory() {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }
}
