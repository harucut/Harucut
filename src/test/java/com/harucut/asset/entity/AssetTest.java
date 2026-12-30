package com.harucut.asset.entity;

import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.enums.AssetStatus;
import com.harucut.asset.exception.AssetErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Asset — 판정은 한 번뿐이다")
class AssetTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 26, 10, 0);

    @Test
    @DisplayName("검증하면 실제 크기·치수·시각이 남고, 그 뒤의 거부·재검증은 받지 않는다")
    void verifiedIsFinal() {
        Asset asset = pending();

        asset.verify(2048L, 64, 32, NOW);

        assertThat(asset.isVerified()).isTrue();
        assertThat(asset.getActualSize()).isEqualTo(2048L);
        assertThat(asset.getWidth()).isEqualTo(64);
        assertThat(asset.getHeight()).isEqualTo(32);
        assertThat(asset.getVerifiedAt()).isEqualTo(NOW);
        assertThatThrownBy(() -> asset.reject("ASSET-003")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> asset.verify(1L, 1, 1, NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(asset.getStatus()).isEqualTo(AssetStatus.VERIFIED);
        assertThat(asset.getRejectReason()).isNull();
    }

    @Test
    @DisplayName("거부하면 사유가 남고, 그 뒤의 검증은 받지 않는다 — 다시 검사하려면 새 자산이다")
    void rejectedIsFinal() {
        Asset asset = pending();

        asset.reject("ASSET-003");

        assertThat(asset.getStatus()).isEqualTo(AssetStatus.REJECTED);
        assertThat(asset.getRejectReason()).isEqualTo("ASSET-003");
        assertThatThrownBy(() -> asset.verify(1L, 1, 1, NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(asset.isVerified()).isFalse();
    }

    @Test
    @DisplayName("저장된 거부 사유(코드)는 오류 코드로 되돌릴 수 있고, 모르는 코드는 조용히 넘기지 않는다")
    void rejectReasonRoundTrips() {
        for (AssetErrorCode code : AssetErrorCode.values()) {
            assertThat(AssetErrorCode.fromCode(code.getCode())).isEqualTo(code);
        }
        assertThatThrownBy(() -> AssetErrorCode.fromCode("ASSET-999")).isInstanceOf(IllegalArgumentException.class);
    }

    private static Asset pending() {
        return Asset.pendingUpload("As8kLm2Pq9Xz", 10L, AssetPurpose.FRAME_ASSET, "uploads/a.png", "image/png", 2048L, 1L);
    }
}
