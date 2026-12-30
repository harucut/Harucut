package com.harucut.entitlement.controller;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.ClientIpResolver;
import com.harucut.entitlement.dto.EntitlementDtos;
import com.harucut.entitlement.service.InquiryService;
import com.harucut.participant.enums.ParticipantChannel;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.util.EnumSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(InquiryController.class)
@Import(ClientIpResolver.class)
@DisplayName("InquiryController")
class InquiryControllerTest extends SecurityBeansMockSupport {

    private static final String CHANNEL = ParticipantChannel.values()[0].name();
    private static final String VALID = """
            {"contactName":"김담당","email":"c@harucut.com","organizerType":"%s","channels":["%s"],"expectedCount":100,"message":"문의합니다"}
            """;

    @Autowired
    private MockMvcTester mockMvc;

    @MockitoBean
    private InquiryService inquiryService;

    @Test
    @DisplayName("로그인 없이 접수된다 — 201 과 문의 id, 요청자 주소(remoteAddr)가 빈도 제한 키로 넘어간다")
    void create() {
        given(inquiryService.create(any(), anyString())).willReturn(new EntitlementDtos.InquiryCreated("Inq000000001"));

        assertThat(post(valid()))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.inquiryId", v -> assertThat(v).isEqualTo("Inq000000001"));

        ArgumentCaptor<EntitlementDtos.InquiryRequest> request = ArgumentCaptor.forClass(EntitlementDtos.InquiryRequest.class);
        then(inquiryService).should().create(request.capture(), eq("127.0.0.1"));
        assertThat(request.getValue().contactName()).isEqualTo("김담당");
        assertThat(request.getValue().email()).isEqualTo("c@harucut.com");
        assertThat(request.getValue().channels()).isEqualTo(EnumSet.of(ParticipantChannel.values()[0]));
        assertThat(request.getValue().expectedCount()).isEqualTo(100);
        assertThat(request.getValue().message()).isEqualTo("문의합니다");
    }

    @Test
    @DisplayName("이메일 모양이 아니거나 채널이 비었거나 예상 인원이 음수면 400 GEN-003 — 서비스를 부르지 않는다")
    void validation() {
        assertThat(post(valid().replace("c@harucut.com", "not-an-email")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("email"));
        assertThat(post(valid().replace("[\"" + CHANNEL + "\"]", "[]")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("channels"));
        assertThat(post(valid().replace("100", "-1")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("expectedCount"));

        then(inquiryService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("빈도 초과는 429 GEN-061 로 나간다")
    void rateLimited() {
        given(inquiryService.create(any(), anyString())).willThrow(new BusinessException(GlobalErrorCode.TOO_MANY_REQUESTS));

        assertThat(post(valid()))
                .hasStatus(HttpStatus.TOO_MANY_REQUESTS)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-061"));
    }

    private MvcTestResult post(String body) {
        return mockMvc.post().uri("/api/public/inquiries").contentType(MediaType.APPLICATION_JSON).content(body).exchange();
    }

    private static String valid() {
        return VALID.formatted(com.harucut.entitlement.enums.OrganizerType.values()[0].name(), CHANNEL);
    }
}
