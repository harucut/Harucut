package com.harucut.event.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.asset.repository.AssetRepository;
import com.harucut.event.dto.PageTheme;
import com.harucut.event.dto.ResolvedPageTheme;
import com.harucut.storage.service.FileStorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@DisplayName("ThemeResolver — 기본값 채우기·이용권 판정·게시 검사")
class ThemeResolverTest {

    private static final Long WORKSPACE = 10L;

    @Mock private AssetRepository assetRepository;
    @Mock private FileStorageService fileStorageService;
    @InjectMocks private ThemeResolver resolver;

    // ── resolve ──────────────────────

    @Test
    @DisplayName("resolve: 테마가 없으면 기본 색·SYSTEM 글꼴·이미지 없음·브랜드 표시(숨기지 않음, 출력 로고 NONE)")
    void resolveNullTheme() {
        ResolvedPageTheme resolved = resolver.resolve(null);

        assertThat(resolved.schemaVersion()).isEqualTo(1);
        assertThat(resolved.colors()).isEqualTo(ThemeResolver.DEFAULT_COLORS);
        assertThat(resolved.font()).isEqualTo("SYSTEM");
        assertThat(resolved.logoUrl()).isNull();
        assertThat(resolved.backgroundUrl()).isNull();
        assertThat(resolved.copy()).isNull();
        assertThat(resolved.branding()).isEqualTo(new ResolvedPageTheme.Branding(false, "NONE"));
        then(assetRepository).should(never()).findByPublicId(anyString());
    }

    @Test
    @DisplayName("resolve: 준 색만 쓰고 빠졌거나 빈 색은 기본값, 글꼴·출력 로고도 빈 값이면 기본값, 문구는 그대로")
    void resolveFillsMissingColors() {
        PageTheme.Copy copy = new PageTheme.Copy("환영", null, null, null, null, null, null, null, "문의");
        PageTheme theme = new PageTheme(1, new PageTheme.Colors("#101010", " ", null, "#404040", null, "#606060", ""),
                "", null, null, copy, new PageTheme.Branding(null, " "));

        ResolvedPageTheme resolved = resolver.resolve(theme);

        PageTheme.Colors defaults = ThemeResolver.DEFAULT_COLORS;
        assertThat(resolved.colors()).isEqualTo(new PageTheme.Colors("#101010", defaults.card(), defaults.text(), "#404040",
                defaults.border(), "#606060", defaults.accentContrast()));
        assertThat(resolved.font()).isEqualTo("SYSTEM");
        assertThat(resolved.copy()).isEqualTo(copy);
        assertThat(resolved.branding()).isEqualTo(new ResolvedPageTheme.Branding(false, "NONE"));
    }

    @Test
    @DisplayName("resolve: 고른 글꼴·브랜드 설정은 그대로, hideHarucutBranding 은 true 일 때만 true(false·없음은 false)")
    void resolveKeepsChosenValues() {
        assertThat(resolver.resolve(theme("PRETENDARD", new PageTheme.Branding(true, "ORGANIZER_LOGO")))).satisfies(resolved -> {
            assertThat(resolved.font()).isEqualTo("PRETENDARD");
            assertThat(resolved.branding()).isEqualTo(new ResolvedPageTheme.Branding(true, "ORGANIZER_LOGO"));
        });
        assertThat(resolver.resolve(theme(null, new PageTheme.Branding(false, null))).branding())
                .isEqualTo(new ResolvedPageTheme.Branding(false, "NONE"));
    }

    @Test
    @DisplayName("resolve: 로고·배경은 검증된 자산일 때만 URL — 미검증·사라진 자산은 이미지 없음")
    void resolveAssetUrls() {
        given(assetRepository.findByPublicId("Logo")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, WORKSPACE, true, "k/logo.png")));
        given(assetRepository.findByPublicId("Pending")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, WORKSPACE, false, "k/p.png")));
        given(assetRepository.findByPublicId("Gone")).willReturn(Optional.empty());
        given(fileStorageService.generatePresignedGetUrl("k/logo.png")).willReturn("https://s3/logo");

        assertThat(resolver.resolve(new PageTheme(1, null, null, "Logo", "Pending", null, null))).satisfies(resolved -> {
            assertThat(resolved.logoUrl()).isEqualTo("https://s3/logo");
            assertThat(resolved.backgroundUrl()).isNull();
        });
        assertThat(resolver.resolve(new PageTheme(1, null, null, "Gone", "Logo", null, null))).satisfies(resolved -> {
            assertThat(resolved.logoUrl()).isNull();
            assertThat(resolved.backgroundUrl()).isEqualTo("https://s3/logo");
        });
    }

    // ── 이용권 판정 ──────────────────────

    @Test
    @DisplayName("usesCustomDesign: 색 하나·SYSTEM 이 아닌 글꼴·로고·배경 중 하나라도 바꿨으면 true")
    void usesCustomDesignWhenAnythingChanged() {
        assertThat(resolver.usesCustomDesign(new PageTheme(1, new PageTheme.Colors(null, null, null, null, null, null, "#FFFFFF"),
                null, null, null, null, null))).isTrue();
        assertThat(resolver.usesCustomDesign(new PageTheme(1, new PageTheme.Colors("#000000", null, null, null, null, null, null),
                null, null, null, null, null))).isTrue();
        assertThat(resolver.usesCustomDesign(theme("PRETENDARD", null))).isTrue();
        assertThat(resolver.usesCustomDesign(new PageTheme(1, null, null, "Logo", null, null, null))).isTrue();
        assertThat(resolver.usesCustomDesign(new PageTheme(1, null, null, null, "Bg", null, null))).isTrue();
    }

    @Test
    @DisplayName("usesCustomDesign: 테마 없음·빈 colors·SYSTEM 글꼴·문구·브랜드 설정만으로는 false(기능 없이 쓸 수 있다)")
    void usesCustomDesignFalseForDefaults() {
        assertThat(resolver.usesCustomDesign(null)).isFalse();
        assertThat(resolver.usesCustomDesign(new PageTheme(1, null, null, null, null, null, null))).isFalse();
        assertThat(resolver.usesCustomDesign(new PageTheme(1, new PageTheme.Colors(null, null, null, null, null, null, null),
                "SYSTEM", null, null, new PageTheme.Copy("환영", null, null, null, null, null, null, null, null),
                new PageTheme.Branding(true, "NONE")))).isFalse();
    }

    @Test
    @DisplayName("hidesHarucutBranding: branding.hideHarucutBranding 이 true 일 때만")
    void hidesHarucutBranding() {
        assertThat(resolver.hidesHarucutBranding(null)).isFalse();
        assertThat(resolver.hidesHarucutBranding(theme(null, null))).isFalse();
        assertThat(resolver.hidesHarucutBranding(theme(null, new PageTheme.Branding(null, "NONE")))).isFalse();
        assertThat(resolver.hidesHarucutBranding(theme(null, new PageTheme.Branding(false, null)))).isFalse();
        assertThat(resolver.hidesHarucutBranding(theme(null, new PageTheme.Branding(true, null)))).isTrue();
    }

    // ── 게시 검사 ──────────────────────

    @Test
    @DisplayName("violations: 테마가 없거나 기본값뿐이면 위반 없음(schemaVersion 은 없거나 1)")
    void noViolations() {
        assertThat(resolver.violations(null, WORKSPACE, false, false)).isEmpty();
        assertThat(resolver.violations(new PageTheme(null, null, null, null, null, null, null), WORKSPACE, false, false)).isEmpty();
        assertThat(resolver.violations(new PageTheme(1, new PageTheme.Colors(null, null, null, null, null, null, null), "SYSTEM",
                null, null, new PageTheme.Copy("가".repeat(ThemeResolver.COPY_MAX), null, null, null, null, null, null, null, null),
                new PageTheme.Branding(false, "NONE")), WORKSPACE, false, false)).isEmpty();
    }

    @Test
    @DisplayName("violations: 디자인을 바꿨는데 CUSTOM_THEME 이 없으면 theme, 있으면 없음. 숨김인데 WHITE_LABEL 이 없으면 그 경로, 있으면 없음")
    void entitlementViolations() {
        PageTheme designed = theme("PRETENDARD", new PageTheme.Branding(true, null));

        assertThat(fields(resolver.violations(designed, WORKSPACE, false, false)))
                .containsExactly("theme", "theme.branding.hideHarucutBranding");
        assertThat(fields(resolver.violations(designed, WORKSPACE, true, false))).containsExactly("theme.branding.hideHarucutBranding");
        assertThat(fields(resolver.violations(designed, WORKSPACE, false, true))).containsExactly("theme");
        assertThat(resolver.violations(designed, WORKSPACE, true, true)).isEmpty();
    }

    @Test
    @DisplayName("violations: 형식 — schemaVersion 은 1 만, 색은 #RRGGBB, 글꼴은 허용 목록, 문구는 200자 이내, outputLogo 는 NONE·ORGANIZER_LOGO")
    void formatViolations() {
        PageTheme theme = new PageTheme(2,
                new PageTheme.Colors("#12345", "#GGGGGG", "red", "#abcdef", "#ABCDEF", "#1234567", null),
                "COMIC_SANS", null, null,
                new PageTheme.Copy("가".repeat(201), "나".repeat(200), null, null, null, null, null, null, "다".repeat(201)),
                new PageTheme.Branding(null, "BIG_LOGO"));

        assertThat(fields(resolver.violations(theme, WORKSPACE, true, true))).containsExactly(
                "theme.schemaVersion", "theme.colors.bg", "theme.colors.card", "theme.colors.text", "theme.colors.accent",
                "theme.font", "theme.copy.welcome", "theme.copy.contact", "theme.branding.outputLogo");
    }

    @Test
    @DisplayName("violations: 로고·배경은 이 공간의 검증된 PAGE_THEME_ASSET 만 — 없는 자산·미검증·다른 용도·다른 공간은 위반")
    void assetViolations() {
        given(assetRepository.findByPublicId("Ok")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, WORKSPACE, true, "k")));
        given(assetRepository.findByPublicId("Gone")).willReturn(Optional.empty());
        given(assetRepository.findByPublicId("Pending")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, WORKSPACE, false, "k")));
        given(assetRepository.findByPublicId("Frame")).willReturn(Optional.of(asset(AssetPurpose.FRAME_ASSET, WORKSPACE, true, "k")));
        given(assetRepository.findByPublicId("Other")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, 99L, true, "k")));

        assertThat(resolver.violations(new PageTheme(1, null, null, "Ok", "Ok", null, null), WORKSPACE, true, true)).isEmpty();
        assertThat(fields(resolver.violations(new PageTheme(1, null, null, "Gone", "Pending", null, null), WORKSPACE, true, true)))
                .containsExactly("theme.logoAssetId", "theme.backgroundAssetId");
        assertThat(fields(resolver.violations(new PageTheme(1, null, null, "Frame", "Other", null, null), WORKSPACE, true, true)))
                .containsExactly("theme.logoAssetId", "theme.backgroundAssetId");
    }

    @Test
    @DisplayName("violations: ORGANIZER_LOGO 는 로고 자산이 있어야 한다 — 있으면 통과")
    void organizerLogoNeedsLogoAsset() {
        given(assetRepository.findByPublicId("Ok")).willReturn(Optional.of(asset(AssetPurpose.PAGE_THEME_ASSET, WORKSPACE, true, "k")));
        PageTheme.Branding organizer = new PageTheme.Branding(null, "ORGANIZER_LOGO");

        assertThat(fields(resolver.violations(new PageTheme(1, null, null, null, null, null, organizer), WORKSPACE, true, true)))
                .containsExactly("theme.branding.outputLogo");
        assertThat(resolver.violations(new PageTheme(1, null, null, "Ok", null, null, organizer), WORKSPACE, true, true)).isEmpty();
    }

    private static PageTheme theme(String font, PageTheme.Branding branding) {
        return new PageTheme(1, null, font, null, null, null, branding);
    }

    private static List<String> fields(List<Map<String, String>> violations) {
        return violations.stream().map(violation -> violation.get("field")).toList();
    }

    private static Asset asset(AssetPurpose purpose, Long workspaceId, boolean verified, String key) {
        Asset asset = Asset.pendingUpload("A", workspaceId, purpose, key, "image/png", 100, 1L);
        if (verified) {
            asset.verify(100, 10, 10, LocalDateTime.of(2026, 12, 25, 0, 0));
        }
        return asset;
    }
}
