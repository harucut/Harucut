package com.harucut.entitlement.controller;

import com.harucut.auth.service.JwtTokenService;
import com.harucut.common.exception.BusinessException;
import com.harucut.entitlement.dto.EntitlementDtos;
import com.harucut.entitlement.enums.ContractStatus;
import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.enums.EntitlementSource;
import com.harucut.entitlement.enums.EntitlementStatus;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.entitlement.enums.Feature;
import com.harucut.entitlement.enums.InquiryStatus;
import com.harucut.entitlement.enums.OrganizerType;
import com.harucut.entitlement.exception.EntitlementErrorCode;
import com.harucut.entitlement.service.ContractService;
import com.harucut.entitlement.service.InquiryService;
import com.harucut.support.AccessCookies;
import com.harucut.support.SecuredWebMvcTest;
import com.harucut.support.SecurityBeansMockSupport;
import com.harucut.user.enums.UserRole;
import com.harucut.user.enums.UserStatus;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

@SecuredWebMvcTest(EntitlementAdminController.class)
@DisplayName("EntitlementAdminController")
class EntitlementAdminControllerTest extends SecurityBeansMockSupport {

    private static final String ADMIN = "AdminUser01";
    private static final OffsetDateTime FROM = OffsetDateTime.parse("2026-07-01T00:00:00+09:00");
    private static final OffsetDateTime TO = OffsetDateTime.parse("2026-08-01T00:00:00+09:00");
    private static final EntitlementDtos.Terms TERMS = new EntitlementDtos.Terms(300, 30, 2, 1, EnumSet.of(Feature.BULK_DOWNLOAD));

    @Autowired
    private MockMvcTester mockMvc;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private InquiryService inquiryService;

    @MockitoBean
    private ContractService contractService;

    @Test
    @DisplayName("문의 목록 — 빈 값(phone·expectedDate·assigneeNote)은 키가 없다(NON_NULL)")
    void inquiries() {
        given(inquiryService.list()).willReturn(List.of(new EntitlementDtos.Inquiry("Inq000000001", "김담당", "c@harucut.com", null,
                OrganizerType.values()[0], "MOBILE", null, 100, "문의합니다", InquiryStatus.NEW, null, FROM)));

        assertThat(mockMvc.get().uri("/api/admin/inquiries").cookie(admin()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].inquiryId", v -> assertThat(v).isEqualTo("Inq000000001"))
                .hasPathSatisfying("$.data[0].contactName", v -> assertThat(v).isEqualTo("김담당"))
                .hasPathSatisfying("$.data[0].channels", v -> assertThat(v).isEqualTo("MOBILE"))
                .hasPathSatisfying("$.data[0].expectedCount", v -> assertThat(v).isEqualTo(100))
                .hasPathSatisfying("$.data[0].status", v -> assertThat(v).isEqualTo("NEW"))
                .doesNotHavePath("$.data[0].phone")
                .doesNotHavePath("$.data[0].expectedDate")
                .doesNotHavePath("$.data[0].assigneeNote");
    }

    @Test
    @DisplayName("문의 수정은 경로의 문의 id 와 상태·메모를 넘긴다 — 메모가 1000자를 넘으면 400 GEN-003")
    void updateInquiry() {
        EntitlementDtos.InquiryUpdateRequest request = new EntitlementDtos.InquiryUpdateRequest(InquiryStatus.values()[1], "연락함");
        given(inquiryService.update("Inq000000001", request)).willReturn(new EntitlementDtos.Inquiry("Inq000000001", "김담당",
                "c@harucut.com", null, OrganizerType.values()[0], "MOBILE", null, null, "문의합니다", request.status(), "연락함", FROM));

        assertThat(json(mockMvc.patch().uri("/api/admin/inquiries/Inq000000001"),
                Map.of("status", request.status().name(), "assigneeNote", "연락함")))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.status", v -> assertThat(v).isEqualTo(request.status().name()))
                .hasPathSatisfying("$.data.assigneeNote", v -> assertThat(v).isEqualTo("연락함"));

        assertThat(json(mockMvc.patch().uri("/api/admin/inquiries/Inq000000001"), Map.of("assigneeNote", "가".repeat(1001))))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));
    }

    @Test
    @DisplayName("계약 생성은 201 이고 관리자 public id 와 본문을 넘긴다 — 응답에 공간 이름·증빙·조건·상태")
    void createContract() {
        given(contractService.create(eq(ADMIN), any())).willReturn(contract(ContractStatus.DRAFT));

        assertThat(json(mockMvc.post().uri("/api/admin/contracts"), Map.of(
                "workspaceId", "Ws1aB2cD3eF4", "contractorName", "웨딩홀", "scope", "WORKSPACE",
                "startsAt", FROM.toString(), "endsAt", TO.toString(),
                "paymentEvidence", Map.of("kind", "PORTONE", "reference", "pay-1"),
                "entitlement", Map.of("composeQuota", 300, "retentionDays", 30, "features", List.of("BULK_DOWNLOAD")))))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.contractId", v -> assertThat(v).isEqualTo("Con000000001"))
                .hasPathSatisfying("$.data.workspaceName", v -> assertThat(v).isEqualTo("웨딩홀"))
                .hasPathSatisfying("$.data.scope", v -> assertThat(v).isEqualTo("WORKSPACE"))
                .hasPathSatisfying("$.data.paymentEvidence.kind", v -> assertThat(v).isEqualTo("PORTONE"))
                .hasPathSatisfying("$.data.paymentEvidence.reference", v -> assertThat(v).isEqualTo("pay-1"))
                .hasPathSatisfying("$.data.entitlement.composeQuota", v -> assertThat(v).isEqualTo(300))
                .hasPathSatisfying("$.data.entitlement.features", v -> assertThat(v).isEqualTo(List.of("BULK_DOWNLOAD")))
                .hasPathSatisfying("$.data.status", v -> assertThat(v).isEqualTo("DRAFT"))
                .doesNotHavePath("$.data.paymentVerifiedAt");

        then(contractService).should().create(ADMIN, new EntitlementDtos.ContractRequest("Ws1aB2cD3eF4", "웨딩홀", EntitlementScope.WORKSPACE,
                null, null, null, FROM, TO, new EntitlementDtos.Evidence(EvidenceKind.PORTONE, "pay-1"),
                new EntitlementDtos.Terms(300, 30, null, null, EnumSet.of(Feature.BULK_DOWNLOAD))));
    }

    @Test
    @DisplayName("계약 생성 검증 — 조건(entitlement)이 없거나 합성 한도가 음수거나 통화가 세 글자가 아니면 400 GEN-003, 서비스를 부르지 않는다")
    void createContractValidation() {
        Map<String, Object> base = Map.of("workspaceId", "Ws1aB2cD3eF4", "contractorName", "웨딩홀", "scope", "WORKSPACE",
                "startsAt", FROM.toString(), "endsAt", TO.toString());

        assertThat(json(mockMvc.post().uri("/api/admin/contracts"), base))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"))
                .hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("entitlement"));
        assertThat(json(mockMvc.post().uri("/api/admin/contracts"), with(base, "entitlement", Map.of("composeQuota", -1))))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("entitlement.composeQuota"));
        assertThat(json(mockMvc.post().uri("/api/admin/contracts"),
                with(with(base, "entitlement", Map.of("composeQuota", 1)), "currency", "WON1")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("currency"));

        then(contractService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("계약 목록과 상태 전이 — 전이는 경로의 계약 id 와 본문의 status 를 넘기고, status 가 없으면 400 GEN-003, 안 되는 전이는 409 ENT-003")
    void contractsAndStatus() {
        given(contractService.list()).willReturn(List.of(contract(ContractStatus.DRAFT)));
        assertThat(mockMvc.get().uri("/api/admin/contracts").cookie(admin()))
                .hasStatusOk()
                .bodyJson().hasPathSatisfying("$.data[0].contractId", v -> assertThat(v).isEqualTo("Con000000001"));

        given(contractService.changeStatus(ADMIN, "Con000000001", ContractStatus.ACTIVE)).willReturn(contract(ContractStatus.ACTIVE));
        assertThat(json(mockMvc.patch().uri("/api/admin/contracts/Con000000001"), Map.of("status", "ACTIVE")))
                .hasStatusOk()
                .bodyJson().hasPathSatisfying("$.data.status", v -> assertThat(v).isEqualTo("ACTIVE"));

        assertThat(json(mockMvc.patch().uri("/api/admin/contracts/Con000000001"), Map.of()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-003"));

        given(contractService.changeStatus(ADMIN, "Con000000001", ContractStatus.DRAFT))
                .willThrow(new BusinessException(EntitlementErrorCode.INVALID_TRANSITION));
        assertThat(json(mockMvc.patch().uri("/api/admin/contracts/Con000000001"), Map.of("status", "DRAFT")))
                .hasStatus(EntitlementErrorCode.INVALID_TRANSITION.getHttpStatus())
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("ENT-003"));
    }

    @Test
    @DisplayName("수동 부여는 201 이고 본문을 넘긴다 — 사유(grantorNote)가 없으면 400 GEN-003")
    void grant() {
        given(contractService.grantManually(eq(ADMIN), any())).willReturn(entitlement("Ent000000001", null, 0));

        Map<String, Object> body = Map.of("workspaceId", "Ws1aB2cD3eF4", "validFrom", FROM.toString(), "validTo", TO.toString(),
                "terms", Map.of("composeQuota", 300), "grantorNote", "체험");
        assertThat(json(mockMvc.post().uri("/api/admin/entitlements"), body))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson()
                .hasPathSatisfying("$.data.entitlementId", v -> assertThat(v).isEqualTo("Ent000000001"))
                .hasPathSatisfying("$.data.source", v -> assertThat(v).isEqualTo("MANUAL"))
                .hasPathSatisfying("$.data.terms.composeQuota", v -> assertThat(v).isEqualTo(300))
                .hasPathSatisfying("$.data.allocatedQuota", v -> assertThat(v).isEqualTo(0))
                .doesNotHavePath("$.data.parentEntitlementId")
                .doesNotHavePath("$.data.eventId");
        then(contractService).should().grantManually(ADMIN, new EntitlementDtos.ManualGrantRequest("Ws1aB2cD3eF4", null, FROM, TO,
                new EntitlementDtos.Terms(300, null, null, null, null), "체험"));

        assertThat(json(mockMvc.post().uri("/api/admin/entitlements"), with(body, "grantorNote", " ")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("grantorNote"));
    }

    @Test
    @DisplayName("이용권 목록·영향 미리보기 — 영향은 운영 중 행사 id 들과 열린 예약 수")
    void entitlementsAndImpact() {
        given(contractService.entitlements()).willReturn(List.of(entitlement("Ent000000002", "Ent000000001", 0), entitlement("Ent000000001", null, 120)));
        assertThat(mockMvc.get().uri("/api/admin/entitlements").cookie(admin()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data[0].parentEntitlementId", v -> assertThat(v).isEqualTo("Ent000000001"))
                .hasPathSatisfying("$.data[1].allocatedQuota", v -> assertThat(v).isEqualTo(120));

        given(contractService.impact("Ent000000001")).willReturn(new EntitlementDtos.Impact(List.of("Ev0000000001"), 3));
        assertThat(mockMvc.get().uri("/api/admin/entitlements/Ent000000001/impact").cookie(admin()))
                .hasStatusOk()
                .bodyJson()
                .hasPathSatisfying("$.data.liveEvents", v -> assertThat(v).isEqualTo(List.of("Ev0000000001")))
                .hasPathSatisfying("$.data.openReservations", v -> assertThat(v).isEqualTo(3));
    }

    @Test
    @DisplayName("회수는 경로의 이용권 id 와 사유를 넘긴다 — 사유가 비었으면 400 GEN-003")
    void revoke() {
        given(contractService.revoke(ADMIN, "Ent000000001", "환불")).willReturn(entitlement("Ent000000001", null, 0));

        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/revoke"), Map.of("reason", "환불")))
                .hasStatusOk()
                .bodyJson().hasPathSatisfying("$.data.entitlementId", v -> assertThat(v).isEqualTo("Ent000000001"));

        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/revoke"), Map.of("reason", "")))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("reason"));
        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/revoke"), Map.of("reason", "가".repeat(501))))
                .hasStatus(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("배분은 201 이고 부모 id 와 본문을 넘긴다 — 한도가 0 이면 400 GEN-003, 부모 합을 넘으면 409 ENT-005 와 data")
    void allocate() {
        EntitlementDtos.AllocationRequest request = new EntitlementDtos.AllocationRequest("Ev0000000001", 100);
        given(contractService.allocate(ADMIN, "Ent000000001", request)).willReturn(entitlement("Ent000000002", "Ent000000001", 0));

        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/allocations"), Map.of("eventId", "Ev0000000001", "composeQuota", 100)))
                .hasStatus(HttpStatus.CREATED)
                .bodyJson().hasPathSatisfying("$.data.parentEntitlementId", v -> assertThat(v).isEqualTo("Ent000000001"));

        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/allocations"), Map.of("eventId", "Ev0000000001", "composeQuota", 0)))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("composeQuota"));

        given(contractService.allocate(ADMIN, "Ent000000001", new EntitlementDtos.AllocationRequest("Ev0000000001", 999)))
                .willThrow(new BusinessException(EntitlementErrorCode.ALLOCATION_EXCEEDS_PARENT, "넘음",
                        Map.of("parentQuota", 300, "allocated", 100, "requested", 999)));
        assertThat(json(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/allocations"), Map.of("eventId", "Ev0000000001", "composeQuota", 999)))
                .hasStatus(HttpStatus.CONFLICT)
                .bodyJson()
                .hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("ENT-005"))
                .hasPathSatisfying("$.data.requested", v -> assertThat(v).isEqualTo(999));
    }

    @Test
    @DisplayName("배분량 바꾸기는 경로의 배분 id 와 새 한도를 넘긴다 — 한도가 없으면 400 GEN-003")
    void resize() {
        given(contractService.resize(ADMIN, "Ent000000002", new EntitlementDtos.AllocationResizeRequest(400)))
                .willReturn(entitlement("Ent000000002", "Ent000000001", 0));

        assertThat(json(mockMvc.patch().uri("/api/admin/entitlements/Ent000000002"), Map.of("composeQuota", 400)))
                .hasStatusOk()
                .bodyJson().hasPathSatisfying("$.data.entitlementId", v -> assertThat(v).isEqualTo("Ent000000002"));

        assertThat(json(mockMvc.patch().uri("/api/admin/entitlements/Ent000000002"), Map.of()))
                .hasStatus(HttpStatus.BAD_REQUEST)
                .bodyJson().hasPathSatisfying("$.data[0].field", v -> assertThat(v).isEqualTo("composeQuota"));
    }

    @Test
    @DisplayName("일반 사용자는 403 GEN-021, 비로그인은 401 — 서비스를 부르지 않는다")
    void adminOnly() {
        Cookie user = AccessCookies.of(jwtTokenService, "User00000001", UserRole.ROLE_USER, UserStatus.ACTIVE);
        assertThat(mockMvc.get().uri("/api/admin/contracts").cookie(user))
                .hasStatus(HttpStatus.FORBIDDEN)
                .bodyJson().hasPathSatisfying("$.code", v -> assertThat(v).isEqualTo("GEN-021"));
        assertThat(mockMvc.get().uri("/api/admin/inquiries").cookie(user)).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mockMvc.post().uri("/api/admin/entitlements/Ent000000001/revoke").contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"환불\"}").cookie(user)).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mockMvc.get().uri("/api/admin/entitlements")).hasStatus(HttpStatus.UNAUTHORIZED);

        then(contractService).shouldHaveNoInteractions();
        then(inquiryService).shouldHaveNoInteractions();
    }

    private MvcTestResult json(MockMvcTester.MockMvcRequestBuilder request, Map<String, Object> body) {
        return request.contentType(MediaType.APPLICATION_JSON)
                .content(new tools.jackson.databind.ObjectMapper().writeValueAsString(body)).cookie(admin()).exchange();
    }

    private static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>(base);
        copy.put(key, value);
        return copy;
    }

    private Cookie admin() {
        return AccessCookies.of(jwtTokenService, ADMIN, UserRole.ROLE_ADMIN, UserStatus.ACTIVE);
    }

    private static EntitlementDtos.Contract contract(ContractStatus status) {
        return new EntitlementDtos.Contract("Con000000001", "Ws1aB2cD3eF4", "웨딩홀", "웨딩홀", EntitlementScope.WORKSPACE, List.of(),
                null, "KRW", FROM, TO, new EntitlementDtos.Evidence(EvidenceKind.PORTONE, "pay-1"), null, TERMS, status, FROM);
    }

    private static EntitlementDtos.Entitlement entitlement(String id, String parentId, int allocated) {
        return new EntitlementDtos.Entitlement(id, parentId == null ? EntitlementScope.WORKSPACE : EntitlementScope.EVENT, "Ws1aB2cD3eF4",
                "웨딩홀", null, EntitlementSource.MANUAL, null, new EntitlementDtos.Terms(300, null, null, null, EnumSet.noneOf(Feature.class)),
                0, 0, FROM, TO, EntitlementStatus.ACTIVE, "체험", null, parentId, allocated);
    }
}
