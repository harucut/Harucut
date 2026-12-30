package com.harucut.entitlement.entity;

import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.enums.EntitlementSource;
import com.harucut.entitlement.enums.EntitlementStatus;
import com.harucut.entitlement.enums.Feature;
import com.harucut.entitlement.enums.InquiryStatus;
import com.harucut.entitlement.enums.OrganizerType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("계약·이용권·문의 엔티티 — 단위")
class EntitlementEntitiesTest {

    private static final LocalDateTime FROM = LocalDateTime.of(2026, 7, 1, 0, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 8, 1, 0, 0);

    @Test
    @DisplayName("조건 묶음의 features 는 늘 제 사본이다 — null·빈 집합은 빈 집합, 값이 있으면 복사해 원본이 바뀌어도 그대로")
    void termsOwnsItsFeatures() {
        assertThat(new Contract.Terms(1, null, null, null, null).features()).isEmpty();
        assertThat(new Contract.Terms(1, null, null, null, Set.of()).features()).isEmpty();

        Set<Feature> source = EnumSet.of(Feature.BULK_DOWNLOAD);
        Contract.Terms terms = new Contract.Terms(5, 30, 2, 1, source);
        source.clear();

        assertThat(terms.features()).containsExactly(Feature.BULK_DOWNLOAD);
        assertThat(terms.composeQuota()).isEqualTo(5);
        // 엔티티가 그대로 갖는 집합 — 불변 집합(Set.of)을 받아도 Hibernate 가 다룰 수 있는 EnumSet 이다
        assertThat(new Contract.Terms(1, null, null, null, Set.of(Feature.BULK_DOWNLOAD)).features()).isInstanceOf(EnumSet.class);
        assertThat(new Contract.Terms(1, null, null, null, null).features()).isInstanceOf(EnumSet.class);
    }

    @Test
    @DisplayName("계약의 행사 목록 — 없거나 비면 빈 목록, 있으면 순서대로. 옛 칸(event_ids)에도 함께 쓰고, 거기 안 들어가는 수는 받지 않는다. 새 계약은 DRAFT")
    void contractEventIds() {
        assertThat(contract(null).eventIdList()).isEmpty();
        assertThat(contract(null).getLegacyEventIds()).isNull();
        assertThat(contract(List.of()).getLegacyEventIds()).isNull();
        assertThat(contract(List.of(7L, 3L, 12L)).getLegacyEventIds()).isEqualTo("7,3,12");
        assertThat(contract(List.of(7L, 3L, 12L)).eventIdList()).containsExactly(7L, 3L, 12L);
        // 옛 칸은 500자 — 6자리 id 는 쉼표까지 7자라 71개(496자)까지
        List<Long> many = LongStream.range(100_000, 100_072).boxed().toList();
        assertThat(Contract.fitsLegacyColumn(many.subList(0, 71))).isTrue();
        assertThat(Contract.fitsLegacyColumn(many)).isFalse();
        assertThat(contract(null).getStatus().name()).isEqualTo("DRAFT");
        assertThat(contract(null).terms()).isEqualTo(new Contract.Terms(5, 30, 2, 1, EnumSet.of(Feature.BULK_DOWNLOAD)));
    }

    @Test
    @DisplayName("계약에서 만든 이용권 — 행사 id 가 있으면 행사 범위, 없으면 공간 범위. 기간·조건·만든 사람은 계약을 따른다")
    void entitlementFromContract() {
        Contract contract = contract(List.of(7L));
        ReflectionTestUtils.setField(contract, "id", 40L);

        Entitlement workspace = Entitlement.fromContract(contract, null);
        Entitlement event = Entitlement.fromContract(contract, 7L);

        assertThat(workspace.getScope()).isEqualTo(EntitlementScope.WORKSPACE);
        assertThat(workspace.getEventId()).isNull();
        assertThat(event.getScope()).isEqualTo(EntitlementScope.EVENT);
        assertThat(event.getEventId()).isEqualTo(7L);
        assertThat(event.getSource()).isEqualTo(EntitlementSource.CONTRACT);
        assertThat(event.getContractId()).isEqualTo(40L);
        assertThat(event.getWorkspaceId()).isEqualTo(10L);
        assertThat(event.getValidFrom()).isEqualTo(FROM);
        assertThat(event.getValidTo()).isEqualTo(TO);
        assertThat(event.terms()).isEqualTo(contract.terms());
        assertThat(event.getGrantedByUserId()).isEqualTo(99L);
        assertThat(event.getGrantorNote()).isNull();
        assertThat(event.isAllocation()).isFalse();
    }

    @Test
    @DisplayName("이용권이 지금 유효한가 — ACTIVE 이고 시작 정각부터 끝 직전까지(끝 정각은 아니다)")
    void activeAt() {
        Entitlement entitlement = Entitlement.manual(10L, null, new Contract.Terms(5, null, null, null, null), FROM, TO, 1L, "체험");

        assertThat(entitlement.activeAt(FROM.minusSeconds(1))).isFalse();
        assertThat(entitlement.activeAt(FROM)).isTrue();
        assertThat(entitlement.activeAt(TO.minusSeconds(1))).isTrue();
        assertThat(entitlement.activeAt(TO)).isFalse();

        entitlement.revoke(FROM.plusDays(1), "회수");
        assertThat(entitlement.getStatus()).isEqualTo(EntitlementStatus.REVOKED);
        assertThat(entitlement.activeAt(FROM.plusDays(2))).isFalse();
    }

    @Test
    @DisplayName("남은 한도는 음수가 되지 않는다, 배분은 부모의 기간·조건·출처를 따르고 한도만 다르다")
    void remainingAndAllocation() {
        Entitlement parent = Entitlement.manual(10L, null, new Contract.Terms(5, 30, 2, 1, EnumSet.of(Feature.BULK_DOWNLOAD)), FROM, TO, 1L, "총량");
        ReflectionTestUtils.setField(parent, "id", 70L);
        ReflectionTestUtils.setField(parent, "used", 4);
        ReflectionTestUtils.setField(parent, "reserved", 3);
        assertThat(parent.remaining()).isZero();
        ReflectionTestUtils.setField(parent, "reserved", 0);
        assertThat(parent.remaining()).isEqualTo(1);

        Entitlement child = Entitlement.allocation(parent, 7L, 2, 9L);

        assertThat(child.isAllocation()).isTrue();
        assertThat(child.getParentEntitlementId()).isEqualTo(70L);
        assertThat(child.getScope()).isEqualTo(EntitlementScope.EVENT);
        assertThat(child.getEventId()).isEqualTo(7L);
        assertThat(child.terms()).isEqualTo(new Contract.Terms(2, 30, 2, 1, EnumSet.of(Feature.BULK_DOWNLOAD)));
        assertThat(child.getSource()).isEqualTo(EntitlementSource.MANUAL);
        assertThat(child.getValidFrom()).isEqualTo(FROM);
        assertThat(child.getValidTo()).isEqualTo(TO);
        assertThat(child.getGrantedByUserId()).isEqualTo(9L);
        assertThat(child.getGrantorNote()).isEqualTo("배분");
        assertThat(child.allows(Feature.BULK_DOWNLOAD)).isTrue();
    }

    @Test
    @DisplayName("문의 수정 — 보낸 값만 바꾼다(null 은 그대로 둔다)")
    void inquiryUpdateIsPartial() {
        Inquiry inquiry = new Inquiry("김신부", "bride@example.com", null, OrganizerType.PERSONAL, "BOOTH", null, null, "문의");
        assertThat(inquiry.getStatus()).isEqualTo(InquiryStatus.NEW);

        inquiry.update(InquiryStatus.QUOTED, null);
        assertThat(inquiry.getStatus()).isEqualTo(InquiryStatus.QUOTED);
        assertThat(inquiry.getAssigneeNote()).isNull();

        inquiry.update(null, "견적 발송");
        assertThat(inquiry.getStatus()).isEqualTo(InquiryStatus.QUOTED);
        assertThat(inquiry.getAssigneeNote()).isEqualTo("견적 발송");

        inquiry.update(null, null);
        assertThat(inquiry.getStatus()).isEqualTo(InquiryStatus.QUOTED);
        assertThat(inquiry.getAssigneeNote()).isEqualTo("견적 발송");
    }

    private static Contract contract(List<Long> eventIds) {
        return new Contract(10L, "웨딩홀", eventIds == null || eventIds.isEmpty() ? EntitlementScope.WORKSPACE : EntitlementScope.EVENT, eventIds,
                1000L, "KRW", FROM, TO, null, null, new Contract.Terms(5, 30, 2, 1, EnumSet.of(Feature.BULK_DOWNLOAD)), 99L);
    }
}
