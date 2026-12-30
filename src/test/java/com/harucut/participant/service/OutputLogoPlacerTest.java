package com.harucut.participant.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.event.entity.EventExperienceVersion;
import com.harucut.event.repository.EventExperienceVersionRepository;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.support.ComposeFixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
@DisplayName("OutputLogoPlacer — 완성 이미지의 주최자 로고")
class OutputLogoPlacerTest {

    private static final Long VERSION = 7L;
    private static final String LOGO_ON = "{\"theme\":{\"logoAssetId\":\"Logo1\",\"branding\":{\"outputLogo\":\"ORGANIZER_LOGO\"}}}";

    @Mock private EventExperienceVersionRepository experienceVersionRepository;
    @Mock private AssetRepository assetRepository;

    // 2000×6000 캔버스
    private final ComposeSpec spec = ComposeFixtures.spec();

    @Test
    @DisplayName("오른쪽 아래, 여백 = 너비의 3%, 로고 너비 = 너비의 18%, 높이는 원본 비율 — 기존 레이어 맨 위(zIndex 최대 + 1)에 얹는다")
    void placesAtBottomRight() {
        publishedWith(LOGO_ON);
        given(assetRepository.findByPublicId("Logo1")).willReturn(Optional.of(logo(AssetPurpose.PAGE_THEME_ASSET, 400, 200, true)));
        ComposeSpec.Layer existing = new ComposeSpec.Layer("uploads/x.png", 0, 0, 10, 10, 1.0, 0, 5, 1.0);
        ComposeSpec base = ComposeFixtures.spec("#FFF", List.of(existing));

        ComposeSpec placed = placer().apply(VERSION, base);

        assertThat(placed.layers()).hasSize(2).startsWith(existing);
        ComposeSpec.Layer logo = placed.layers().getLast();
        // 너비 2000×0.18 = 360, 높이 360×(200/400) = 180, 여백 2000×0.03 = 60
        assertThat(logo.source()).isEqualTo("uploads/theme/logo.png");
        assertThat(logo.width()).isEqualTo(360);
        assertThat(logo.height()).isEqualTo(180);
        assertThat(logo.x()).isEqualTo(2000 - 60 - 360);
        assertThat(logo.y()).isEqualTo(6000 - 60 - 180);
        assertThat(logo.zIndex()).isEqualTo(6);
        assertThat(placed.canvasWidth()).isEqualTo(2000);
        assertThat(placed.canvasHeight()).isEqualTo(6000);
        assertThat(placed.slots()).isEqualTo(base.slots());
    }

    @Test
    @DisplayName("세로로 긴 로고는 높이를 캔버스 높이의 12% 로 맞추고 너비를 비율로 줄인다 — 딱 12% 인 로고는 줄이지 않는다")
    void tallLogoIsCappedByHeight() {
        // 비율 4:1(세로) → 360×1440 이 되려 하지만 6000×0.12 = 720 을 넘는다 → 높이 720, 너비 180
        ComposeSpec.Layer tall = OutputLogoPlacer.withLogo(spec, logo(AssetPurpose.PAGE_THEME_ASSET, 100, 400, true)).layers().getLast();
        assertThat(tall.width()).isEqualTo(180);
        assertThat(tall.height()).isEqualTo(720);
        assertThat(tall.x()).isEqualTo(2000 - 60 - 180);
        assertThat(tall.y()).isEqualTo(6000 - 60 - 720);

        // 비율 2:1(세로) → 360×720 — 한도와 같으면 그대로
        ComposeSpec.Layer exact = OutputLogoPlacer.withLogo(spec, logo(AssetPurpose.PAGE_THEME_ASSET, 100, 200, true)).layers().getLast();
        assertThat(exact.width()).isEqualTo(360);
        assertThat(exact.height()).isEqualTo(720);
    }

    @Test
    @DisplayName("아주 납작한 로고도 높이는 1px 이상이고, 레이어가 없던 스펙에서는 zIndex 1 이다")
    void flatLogoKeepsOnePixel() {
        ComposeSpec.Layer flat = OutputLogoPlacer.withLogo(spec, logo(AssetPurpose.PAGE_THEME_ASSET, 4000, 1, true)).layers().getLast();
        assertThat(flat.width()).isEqualTo(360);
        assertThat(flat.height()).isEqualTo(1);
        assertThat(flat.zIndex()).isEqualTo(1);
    }

    @Test
    @DisplayName("발행본이 로고를 고르지 않았으면 스펙 그대로 — 테마 없음·branding 없음·NONE·로고 자산 id 없음·없는 발행본 (자산을 찾지도 않는다)")
    void noLogoWhenThemeDoesNotAskForIt() {
        for (String json : List.of("{}", "{\"theme\":{\"logoAssetId\":\"Logo1\"}}",
                "{\"theme\":{\"logoAssetId\":\"Logo1\",\"branding\":{\"outputLogo\":\"NONE\"}}}",
                "{\"theme\":{\"logoAssetId\":\"Logo1\",\"branding\":{\"hideHarucutBranding\":true}}}",
                "{\"theme\":{\"branding\":{\"outputLogo\":\"ORGANIZER_LOGO\"}}}")) {
            publishedWith(json);
            assertThat(placer().apply(VERSION, spec)).as(json).isSameAs(spec);
        }
        given(experienceVersionRepository.findById(VERSION)).willReturn(Optional.empty());
        assertThat(placer().apply(VERSION, spec)).isSameAs(spec);
        then(assetRepository).should(never()).findByPublicId(anyString());
    }

    @Test
    @DisplayName("게시 때 검사한 로고를 지금 쓸 수 없으면 합성을 막지 않고 로고 없이 — 사라짐·미검증·다른 용도·크기 0")
    void unusableLogoIsSkipped() {
        publishedWith(LOGO_ON);
        List<Optional<Asset>> unusable = List.of(
                Optional.empty(),
                Optional.of(logo(AssetPurpose.PAGE_THEME_ASSET, 400, 200, false)),
                Optional.of(logo(AssetPurpose.FRAME_ASSET, 400, 200, true)),
                Optional.of(logo(AssetPurpose.PAGE_THEME_ASSET, 0, 200, true)),
                Optional.of(logo(AssetPurpose.PAGE_THEME_ASSET, 400, 0, true)));
        // 검증됐는데 크기 칸이 빈 행(옛 데이터) — 비율을 낼 수 없으니 로고 없이
        Asset noWidth = logo(AssetPurpose.PAGE_THEME_ASSET, 400, 200, true);
        ReflectionTestUtils.setField(noWidth, "width", null);
        Asset noHeight = logo(AssetPurpose.PAGE_THEME_ASSET, 400, 200, true);
        ReflectionTestUtils.setField(noHeight, "height", null);
        unusable = new java.util.ArrayList<>(unusable);
        unusable.add(Optional.of(noWidth));
        unusable.add(Optional.of(noHeight));
        for (Optional<Asset> asset : unusable) {
            given(assetRepository.findByPublicId("Logo1")).willReturn(asset);
            assertThat(placer().apply(VERSION, spec)).isSameAs(spec);
        }
    }

    private OutputLogoPlacer placer() {
        return new OutputLogoPlacer(experienceVersionRepository, assetRepository, JsonMapper.builder().build());
    }

    private void publishedWith(String settingsJson) {
        given(experienceVersionRepository.findById(VERSION))
                .willReturn(Optional.of(EventExperienceVersion.publish(1L, 1, settingsJson, 1L)));
    }

    private static Asset logo(AssetPurpose purpose, int width, int height, boolean verified) {
        Asset asset = Asset.pendingUpload("Logo1", 1L, purpose, "uploads/theme/logo.png", "image/png", 100, 1L);
        if (verified) {
            asset.verify(100, width, height, LocalDateTime.of(2026, 12, 25, 0, 0));
        }
        return asset;
    }
}
