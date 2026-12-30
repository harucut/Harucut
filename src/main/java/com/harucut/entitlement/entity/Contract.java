package com.harucut.entitlement.entity;

import com.harucut.common.entity.BaseEntity;
import com.harucut.common.utils.PublicIds;
import com.harucut.entitlement.converter.FeaturesConverter;
import com.harucut.entitlement.enums.ContractStatus;
import com.harucut.entitlement.enums.EntitlementScope;
import com.harucut.entitlement.enums.EvidenceKind;
import com.harucut.entitlement.enums.Feature;
import jakarta.persistence.*;
import org.hibernate.annotations.BatchSize;
import org.hibernate.annotations.DynamicUpdate;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

// 합의한 계약 (ADR-0008 §6-1). ACTIVE 가 되면 이 조건으로 이용권을 만든다. 결제와 분리 — 증빙은 참조만 남긴다
// @DynamicUpdate: 엔티티 저장이 바뀐 열만 쓴다 — 상태는 조건부 UPDATE 로만 바꾼다(ContractRepository.transition)
@DynamicUpdate
@Entity
@Table(name = "contract", indexes = @Index(name = "idx_contract_workspace_id", columnList = "workspace_id"),
        uniqueConstraints = @UniqueConstraint(name = "uk_contract_evidence", columnNames = {"evidence_kind", "evidence_reference"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Contract extends BaseEntity {

    private static final int LEGACY_EVENT_IDS_MAX = 500;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "contract_id")
    private Long id;

    @Column(name = "public_id", nullable = false, unique = true, length = 12)
    private String publicId;

    @Column(name = "workspace_id", nullable = false)
    private Long workspaceId;

    @Column(name = "contractor_name", nullable = false, length = 100)
    private String contractorName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private EntitlementScope scope;

    // EVENT 범위일 때 적용 행사의 내부 id, 계약에 적은 순서. 목록 화면이 계약마다 읽지 않게 한 번에 불러온다
    @ElementCollection
    @CollectionTable(name = "contract_event", joinColumns = @JoinColumn(name = "contract_id"))
    @OrderColumn(name = "sort_order")
    @Column(name = "event_id", nullable = false)
    @BatchSize(size = 200)
    private List<Long> eventIds = new ArrayList<>();

    // V42 이전의 쉼표 목록 — 읽지 않는다. 이전 이미지로 되돌렸을 때 읽을 수 있게 함께 쓸 뿐이고, 다음 마이그레이션에서 지운다
    @Column(name = "event_ids", length = LEGACY_EVENT_IDS_MAX)
    private String legacyEventIds;

    private Long amount;

    @Column(nullable = false, length = 3, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "starts_at", nullable = false)
    private LocalDateTime startsAt;

    @Column(name = "ends_at", nullable = false)
    private LocalDateTime endsAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "evidence_kind")
    private EvidenceKind evidenceKind;

    @Column(name = "evidence_reference", length = 200)
    private String evidenceReference;

    @Column(name = "compose_quota", nullable = false)
    private int composeQuota;

    @Column(name = "retention_days")
    private Integer retentionDays;

    @Column(name = "max_booth_devices")
    private Integer maxBoothDevices;

    @Column(name = "max_live_events")
    private Integer maxLiveEvents;

    @Convert(converter = FeaturesConverter.class)
    @Column(nullable = false, length = 200)
    private Set<Feature> features = EnumSet.noneOf(Feature.class);

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ContractStatus status;

    @Column(name = "created_by_user_id", nullable = false)
    private Long createdByUserId;

    // 결제 증빙(PORTONE)을 제공자 API 로 대조해 확인한 시각
    @Column(name = "payment_verified_at")
    private LocalDateTime paymentVerifiedAt;

    public Contract(Long workspaceId, String contractorName, EntitlementScope scope, List<Long> eventIds, Long amount,
                    String currency, LocalDateTime startsAt, LocalDateTime endsAt, EvidenceKind evidenceKind,
                    String evidenceReference, Terms terms, Long createdByUserId) {
        this.publicId = PublicIds.generate();
        this.workspaceId = workspaceId;
        this.contractorName = contractorName;
        this.scope = scope;
        if (eventIds != null && !eventIds.isEmpty()) {
            this.eventIds.addAll(eventIds);
            this.legacyEventIds = legacy(eventIds);
        }
        this.amount = amount;
        this.currency = currency;
        this.startsAt = startsAt;
        this.endsAt = endsAt;
        this.evidenceKind = evidenceKind;
        this.evidenceReference = evidenceReference;
        this.composeQuota = terms.composeQuota();
        this.retentionDays = terms.retentionDays();
        this.maxBoothDevices = terms.maxBoothDevices();
        this.maxLiveEvents = terms.maxLiveEvents();
        this.features = terms.features();
        this.status = ContractStatus.DRAFT;
        this.createdByUserId = createdByUserId;
    }

    /** 옛 칸에 들어가는 행사 수인가 — 넘치면 받지 않는다. 비워 두면 이전 이미지로 되돌렸을 때 이용권 없는 계약이 켜진다. 옛 칸과 함께 지운다 */
    public static boolean fitsLegacyColumn(List<Long> eventIds) {
        return legacy(eventIds).length() <= LEGACY_EVENT_IDS_MAX;
    }

    private static String legacy(List<Long> eventIds) {
        return eventIds.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    public List<Long> eventIdList() {
        return List.copyOf(eventIds);
    }

    public Terms terms() {
        return new Terms(composeQuota, retentionDays, maxBoothDevices, maxLiveEvents, features);
    }

    /** 이용권 조건 묶음 — 계약과 수동 부여가 같은 모양을 쓴다. features 는 늘 제 사본(없으면 빈 집합)이라 엔티티가 그대로 갖는다 */
    public record Terms(int composeQuota, Integer retentionDays, Integer maxBoothDevices, Integer maxLiveEvents,
                        Set<Feature> features) {

        public Terms {
            features = features == null || features.isEmpty() ? EnumSet.noneOf(Feature.class) : EnumSet.copyOf(features);
        }
    }
}
