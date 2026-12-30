package com.harucut.frame.service;

import com.harucut.asset.entity.Asset;
import com.harucut.asset.enums.AssetPurpose;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.frame.cell.PhotoCell;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.config.FrameLimitsProperties;
import com.harucut.frame.dto.FrameCreateRequest;
import com.harucut.frame.dto.FrameResponse;
import com.harucut.frame.entity.Frame;
import com.harucut.frame.entity.FrameComponent;
import com.harucut.frame.enums.ComponentType;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.exception.FrameErrorCode;
import com.harucut.support.UserFixtures;
import com.harucut.support.ComposeFixtures;
import com.harucut.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
@DisplayName("FrameComponentAssembler")
class FrameComponentAssemblerTest {

    private static final String OWNER = "AbCdEf12Gh";
    private static final String PHOTO_URL =
            "https://harucut-test.s3.amazonaws.com/uploads/users/AbCdEf12Gh/components/photo1.png";
    private static final String PHOTO_KEY = "uploads/users/AbCdEf12Gh/components/photo1.png";
    private static final Long OWNER_ID = 1L;
    private static final String STICKER_KEY = "uploads/users/AbCdEf12Gh/components/sticker1.png";
    private static final String PREVIEW_KEY = "uploads/users/AbCdEf12Gh/webm/preview.png";
    private static final String BG_KEY = "uploads/users/AbCdEf12Gh/components/bg.png";
    private static final String RENDERED_URL =
            "https://harucut-test.s3.amazonaws.com/uploads/users/AbCdEf12Gh/components/text1.png";
    private static final String RENDERED_KEY = "uploads/users/AbCdEf12Gh/components/text1.png";

    @Mock
    private FrameAssetManager frameAssetManager;

    @Mock
    private FrameAssetResolver frameAssetResolver;

    private FrameComponentAssembler assembler;
    private User owner;

    @BeforeEach
    void setUp() {
        assembler = assemblerWith(new FrameLimitsProperties(40, 7000, 200, 150_000_000L));
        owner = UserFixtures.withId(User.localUser("owner@harucut.com", "encoded", "하루컷"), OWNER_ID);
        ReflectionTestUtils.setField(owner, "publicId", OWNER);
    }

    private FrameComponentAssembler assemblerWith(FrameLimitsProperties limits) {
        return new FrameComponentAssembler(frameAssetManager, frameAssetResolver, limits, JsonMapper.builder().build());
    }

    // 운영 입구(assembleOwned)로 조립한다 — 컴포넌트·배경만 보는 시험이 쓴다. 프리뷰 key 는 그대로 통과
    private Frame assembleOwned(BackgroundAttributes background, List<FrameCreateRequest.ComponentRequest> components) {
        lenient().when(frameAssetManager.normalizeImageKey(eq(PREVIEW_KEY), any())).thenReturn(PREVIEW_KEY);
        return assembler.assembleOwned(owner, new FrameCreateRequest("제목", null, PREVIEW_KEY, FrameType.CLASSIC,
                null, null, background, null, components), null);
    }

    private List<FrameComponent> assembleComponents(List<FrameCreateRequest.ComponentRequest> components) {
        return assembleOwned(new BackgroundAttributes.Color("#FFFFFF"), components).getComponents();
    }

    @Nested
    @DisplayName("컴포넌트 조립 — 요청 → 엔티티")
    class CreateComponents {

        @Test
        @DisplayName("컴포넌트 목록이 null이면 빈 리스트다")
        void nullBecomesEmptyList() {
            assertThat(assembleComponents(null)).isEmpty();
            // 프리뷰 key 정규화 말고는 자산 관리자를 건드리지 않는다
            then(frameAssetManager).should(atLeastOnce()).normalizeImageKey(eq(PREVIEW_KEY), any());
            then(frameAssetManager).shouldHaveNoMoreInteractions();
        }

        @Test
        @DisplayName("PHOTO source는 정규화된 key로 저장되고 나머지 필드는 그대로 옮겨진다")
        void mapsFieldsAndNormalizesSource() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq(PHOTO_URL), any())).willReturn(PHOTO_KEY);
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    "comp-1", ComponentType.PHOTO, PHOTO_URL, null,
                    120.5, 220.0, 360.0, 480.0, 1.5, 45.0, 3, Map.of("borderRadius", 8));

            List<FrameComponent> components = assembleComponents(List.of(request));

            FrameComponent component = components.get(0);
            assertThat(component.getSource()).isEqualTo(PHOTO_KEY);
            assertThat(component.getType()).isEqualTo(ComponentType.PHOTO);
            assertThat(component.getX()).isEqualTo(120.5);
            assertThat(component.getY()).isEqualTo(220.0);
            assertThat(component.getWidth()).isEqualTo(360.0);
            assertThat(component.getHeight()).isEqualTo(480.0);
            assertThat(component.getScale()).isEqualTo(1.5);
            assertThat(component.getRotation()).isEqualTo(45.0);
            assertThat(component.getZIndex()).isEqualTo(3);
            assertThat(component.getStyle()).isEqualTo(Map.of("borderRadius", 8));
        }

        @Test
        @DisplayName("styleJson이 null이어도 엔티티의 style은 빈 맵이다")
        void nullStyleBecomesEmptyMap() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), eq("봄 여행"), any())).willReturn("봄 여행");
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    null, ComponentType.TEXT, "봄 여행", null,
                    0.0, 0.0, null, null, null, 0.0, 0, null);

            List<FrameComponent> components = assembleComponents(List.of(request));

            assertThat(components.get(0).getStyle()).isNotNull().isEmpty();
        }

        @Test
        @DisplayName("TEXT의 renderedKey는 URL로 와도 정규화된 key로 저장된다")
        void textRenderedKeyNormalized() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), eq("봄 여행"), any())).willReturn("봄 여행");
            given(frameAssetManager.normalizeImageKey(eq(RENDERED_URL), any())).willReturn(RENDERED_KEY);
            FrameCreateRequest.ComponentRequest request =
                    componentRequest(ComponentType.TEXT, "봄 여행", RENDERED_URL);

            List<FrameComponent> components = assembleComponents(List.of(request));

            assertThat(components.get(0).getRenderedKey()).isEqualTo(RENDERED_KEY);
        }

        @Test
        @DisplayName("PHOTO가 renderedKey를 보내면 버린다 — TEXT 전용 필드다")
        void photoRenderedKeyDiscarded() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq(PHOTO_URL), any())).willReturn(PHOTO_KEY);
            FrameCreateRequest.ComponentRequest request =
                    componentRequest(ComponentType.PHOTO, PHOTO_URL, RENDERED_URL);

            List<FrameComponent> components = assembleComponents(List.of(request));

            assertThat(components.get(0).getRenderedKey()).isNull();
            then(frameAssetManager).should(never()).normalizeImageKey(eq(RENDERED_URL), any());
        }

        @Test
        @DisplayName("TEXT라도 renderedKey가 빈 값이면 null로 저장된다 — 선택 필드")
        void blankRenderedKeyBecomesNull() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), eq("봄 여행"), any())).willReturn("봄 여행");
            FrameCreateRequest.ComponentRequest request =
                    componentRequest(ComponentType.TEXT, "봄 여행", "  ");

            List<FrameComponent> components = assembleComponents(List.of(request));

            assertThat(components.get(0).getRenderedKey()).isNull();
            // 빈 값은 key 로 다루지 않는다 — 정규화도, 자산 조회도 하지 않는다
            then(frameAssetManager).should(never()).normalizeImageKey(eq("  "), any());
            then(frameAssetResolver).should(never()).findByKey(any(), any(), any());
        }

        @Test
        @DisplayName("TEXT 는 assetId 를 보내도 자산으로 묶지 않는다 — source 는 글자 내용이다")
        void textIgnoresAssetId() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), eq("봄"), any())).willReturn("봄");
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    null, ComponentType.TEXT, "봄", null, 0.0, 0.0, 10.0, 10.0, 1.0, 0.0, 1, null, "As7", null, null);

            FrameComponent component = assembleComponents(List.of(request)).get(0);

            assertThat(component.getSource()).isEqualTo("봄");
            assertThat(component.getAssetId()).isNull();
            then(frameAssetResolver).should(never()).require(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("상한의 경계와 상한 검사가 세는 것")
    class Limits {

        @Test
        @DisplayName("레이어는 상한(40)까지 받는다")
        void exactlyMaxLayersPass() {
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), anyString(), any()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            List<FrameCreateRequest.ComponentRequest> max = IntStream.range(0, 40)
                    .mapToObj(i -> new FrameCreateRequest.ComponentRequest(null, ComponentType.TEXT, "t" + i,
                            null, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0, i, null))
                    .toList();

            assertThat(assembleComponents(max)).hasSize(40);
        }

        @Test
        @DisplayName("합성 스펙 글자 수가 상한과 같으면 받고, 한 글자라도 넘으면 FRAME-004")
        void specSizeBoundary() {
            // 단색 배경·레이어 없음이 직렬화되는 길이(키 순서와 무관)
            int chars = JsonMapper.builder().build().writeValueAsString(
                    Map.of("background", new BackgroundAttributes.Color("#FFFFFF"), "layers", List.of())).length();
            lenient().when(frameAssetManager.normalizeImageKey(eq(PREVIEW_KEY), any())).thenReturn(PREVIEW_KEY);
            FrameCreateRequest request = new FrameCreateRequest("제목", null, PREVIEW_KEY, FrameType.CLASSIC,
                    null, null, new BackgroundAttributes.Color("#FFFFFF"), null, List.of());

            assertThat(assemblerWith(new FrameLimitsProperties(40, chars, 200, 150_000_000L))
                    .assembleOwned(owner, request, null).getPreviewKey()).isEqualTo(PREVIEW_KEY);
            assertThatThrownBy(() -> assemblerWith(new FrameLimitsProperties(40, chars - 1, 200, 150_000_000L))
                    .assembleOwned(owner, request, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);
        }

        @Test
        @DisplayName("픽셀 합이 상한과 같으면 받는다")
        void pixelSumAtLimitPasses() {
            given(frameAssetResolver.totalPixels(anyCollection())).willReturn(150_000_000L);

            assertThatCode(() -> assembler.assertComposable(colorFrame())).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("픽셀 합은 PHOTO·STICKER 의 source, TEXT 의 구운 PNG key, 배경 이미지 key 로 묻는다 — 굽지 않은 TEXT 는 빠진다")
        void pixelSumCountsImageKeys() {
            Frame frame = Frame.system("제목", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    ComposeFixtures.imageBackground(BG_KEY, 0.8));
            frame.addComponent(component(ComponentType.PHOTO, PHOTO_KEY));
            frame.addComponent(component(ComponentType.STICKER, STICKER_KEY));
            frame.addComponent(textComponent("봄 여행", RENDERED_KEY));
            frame.addComponent(textComponent("안 구운 텍스트", null));

            assembler.assertComposable(frame);

            then(frameAssetResolver).should().totalPixels(List.of(PHOTO_KEY, STICKER_KEY, RENDERED_KEY, BG_KEY));
        }

        @Test
        @DisplayName("수정도 생성과 같은 상한을 본다 — 스펙이 넘치면 FRAME-004 이고 프레임은 그대로, 아무것도 지우지 않는다")
        void replaceContentChecksLimits() {
            FrameComponentAssembler tight = assemblerWith(new FrameLimitsProperties(40, 300, 200, 150_000_000L));
            given(frameAssetManager.normalizeSource(any(), anyString(), any()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            Frame frame = Frame.owned(owner, "옛 제목", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFE4E1"));
            frame.addComponent(component(ComponentType.PHOTO, "uploads/old1.png"));
            List<FrameCreateRequest.ComponentRequest> layers = IntStream.range(0, 5)
                    .mapToObj(i -> new FrameCreateRequest.ComponentRequest(null, ComponentType.PHOTO,
                            PHOTO_KEY, null, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0, i, null))
                    .toList();
            FrameCreateRequest request = new FrameCreateRequest("새 제목", null, PREVIEW_KEY, FrameType.CLASSIC,
                    null, null, new BackgroundAttributes.Color("#FFFFFF"), null, layers);

            assertThatThrownBy(() -> tight.replaceContent(frame, request, owner))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);

            assertThat(frame.getTitle()).isEqualTo("옛 제목");
            assertThat(frame.getComponents()).extracting(FrameComponent::getSource).containsExactly("uploads/old1.png");
            then(frameAssetManager).should(never()).deleteAfterCommit(any());
        }

        @Test
        @DisplayName("수정도 자유 칸을 검증한다 — 3칸이면 GEN-002 이고 프레임은 그대로다")
        void replaceContentValidatesCells() {
            lenient().when(frameAssetManager.normalizeImageKey(eq(PREVIEW_KEY), any())).thenReturn(PREVIEW_KEY);
            Frame frame = Frame.owned(owner, "옛 제목", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFE4E1"));
            PhotoCell.Shape rect = new PhotoCell.Shape(PhotoCell.ShapeType.RECT, null, null);
            FrameCreateRequest request = new FrameCreateRequest("새 제목", null, PREVIEW_KEY, FrameType.CLASSIC,
                    null, null, new BackgroundAttributes.Color("#FFFFFF"), null, null, null, null,
                    List.of(new PhotoCell(150, 200, 1700, 1200, 0, rect, 0),
                            new PhotoCell(150, 1480, 1700, 1200, 0, rect, 1),
                            new PhotoCell(150, 2760, 1700, 1200, 0, rect, 2)));

            assertThatThrownBy(() -> assembler.replaceContent(frame, request, owner))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);

            assertThat(frame.getTitle()).isEqualTo("옛 제목");
            assertThat(frame.getPhotoCells()).isNull();
        }
    }

    @Nested
    @DisplayName("배경 정규화")
    class Background {

        @Test
        @DisplayName("IMAGE 배경의 key가 정규화되고 url 흔적은 비워진다")
        void normalizesImageKeyAndStripsUrl() {
            given(frameAssetManager.normalizeImageKey(eq(PHOTO_URL), any())).willReturn(BG_KEY);
            BackgroundAttributes.Image withUrl =
                    ComposeFixtures.imageBackground(PHOTO_URL, 0.8).withUrl("https://presigned");

            BackgroundAttributes normalized = assembleOwned(withUrl, null).getBackground();

            assertThat(normalized).isEqualTo(ComposeFixtures.imageBackground(BG_KEY, 0.8));
        }

        @Test
        @DisplayName("COLOR 배경은 손대지 않고 그대로 통과한다")
        void colorPassesThrough() {
            BackgroundAttributes color = new BackgroundAttributes.Color("#FFE4E1");

            assertThat(assembleOwned(color, null).getBackground()).isSameAs(color);
            // 프리뷰 key 정규화 말고는 자산 관리자를 건드리지 않는다
            then(frameAssetManager).should(atLeastOnce()).normalizeImageKey(eq(PREVIEW_KEY), any());
            then(frameAssetManager).shouldHaveNoMoreInteractions();
        }
    }

    /*
     * P1 자산 참조 — assetId·renderedAssetId·배경 assetId 를 실제 key 로 바꾸고, 응답에는 public id 로 돌려준다.
     * 쓸 수 있는지(FRAME-005)는 FrameAssetResolver 가 판정한다(FrameAssetResolverTest).
     */
    @Nested
    @DisplayName("자산 참조·잠금·상한 (P1)")
    class AssetReferences {

        @Test
        @DisplayName("assetId 가 있으면 source 대신 그 자산의 key 를 저장하고 자산 id 를 남긴다")
        void resolvesSourceAsset() {
            Asset asset = verifiedAsset(7L, "As7", STICKER_KEY, AssetPurpose.FRAME_ASSET);
            given(frameAssetResolver.require("As7", AssetPurpose.FRAME_ASSET, OWNER_ID)).willReturn(asset);
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    null, ComponentType.STICKER, "https://ignored.example/x.png", null,
                    0.0, 0.0, 50.0, 50.0, 1.0, 0.0, 1, null, "As7", null, true);

            FrameComponent component = assembleComponents(List.of(request)).get(0);

            assertThat(component.getSource()).isEqualTo(STICKER_KEY);
            assertThat(component.getAssetId()).isEqualTo(7L);
            assertThat(component.isLocked()).isTrue();
            then(frameAssetManager).should(never()).normalizeSource(any(), any(), any());
        }

        @Test
        @DisplayName("TEXT 의 renderedAssetId 는 TEXT_RENDER 자산으로 해결한다")
        void resolvesRenderedAsset() {
            Asset asset = verifiedAsset(8L, "As8", RENDERED_KEY, AssetPurpose.TEXT_RENDER);
            given(frameAssetResolver.require("As8", AssetPurpose.TEXT_RENDER, OWNER_ID)).willReturn(asset);
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), eq("봄"), any())).willReturn("봄");
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    null, ComponentType.TEXT, "봄", null, 0.0, 0.0, 10.0, 10.0, 1.0, 0.0, 1, null,
                    null, "As8", null);

            FrameComponent component = assembleComponents(List.of(request)).get(0);

            assertThat(component.getRenderedKey()).isEqualTo(RENDERED_KEY);
            assertThat(component.getRenderedAssetId()).isEqualTo(8L);
        }

        @Test
        @DisplayName("renderedKey 로 보내도 그 key 가 자산이면 자산으로 묶는다(같은 검사)")
        void renderedKeyMatchingAsset() {
            Asset asset = verifiedAsset(9L, "As9", RENDERED_KEY, AssetPurpose.TEXT_RENDER);
            given(frameAssetManager.normalizeImageKey(eq(RENDERED_KEY), any())).willReturn(RENDERED_KEY);
            given(frameAssetResolver.findByKey(RENDERED_KEY, AssetPurpose.TEXT_RENDER, OWNER_ID))
                    .willReturn(Optional.of(asset));
            FrameCreateRequest.ComponentRequest request = new FrameCreateRequest.ComponentRequest(
                    null, ComponentType.TEXT, "봄", RENDERED_KEY, 0.0, 0.0, 10.0, 10.0, 1.0, 0.0, 1, null);

            FrameComponent component = assembleComponents(List.of(request)).get(0);

            assertThat(component.getRenderedAssetId()).isEqualTo(9L);
        }

        @Test
        @DisplayName("레이어가 상한(40)을 넘으면 400 FRAME-003")
        void tooManyLayers() {
            List<FrameCreateRequest.ComponentRequest> many = IntStream.range(0, 41)
                    .mapToObj(i -> new FrameCreateRequest.ComponentRequest(null, ComponentType.TEXT, "t" + i,
                            null, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0, i, null))
                    .toList();

            assertThatThrownBy(
                            () -> assembleComponents(many))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.TOO_MANY_LAYERS);
        }

        @Test
        @DisplayName("조직 공간 프레임 수가 상한에 닿으면 FRAME-007")
        void workspaceFrameLimit() {
            FrameComponentAssembler capped = assemblerWith(new FrameLimitsProperties(40, 7000, 2, 150_000_000L));

            capped.assertWorkspaceRoom(1);
            assertThatThrownBy(() -> capped.assertWorkspaceRoom(2))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.WORKSPACE_FRAME_LIMIT);
        }

        @Test
        @DisplayName("합성 스펙이 상한을 넘으면 400 FRAME-004 — 합성 때 DB 오류로 죽기 전에")
        void specTooLarge() {
            FrameComponentAssembler tight = assemblerWith(new FrameLimitsProperties(40, 300, 200, 150_000_000L));
            given(frameAssetManager.normalizeSource(any(), anyString(), any()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            List<FrameCreateRequest.ComponentRequest> layers = IntStream.range(0, 5)
                    .mapToObj(i -> new FrameCreateRequest.ComponentRequest(null, ComponentType.PHOTO,
                            PHOTO_KEY, null, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0, i, null))
                    .toList();
            FrameCreateRequest request = new FrameCreateRequest("제목", null, PREVIEW_KEY, FrameType.CLASSIC,
                    null, null, new BackgroundAttributes.Color("#FFFFFF"), null, layers);

            assertThatThrownBy(() -> tight.assembleOwned(owner, request, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);
        }

        @Test
        @DisplayName("배경 assetId 는 그 자산의 key 로 바뀌고 assetId 가 남는다")
        void resolvesBackgroundAsset() {
            Asset asset = verifiedAsset(3L, "As3", BG_KEY, AssetPurpose.FRAME_ASSET);
            given(frameAssetResolver.require("As3", AssetPurpose.FRAME_ASSET, OWNER_ID)).willReturn(asset);
            BackgroundAttributes.Image request = new BackgroundAttributes.Image("https://ignored", 0.8, null,
                    "As3", BackgroundAttributes.Fit.CONTAIN, 0.2, null, null);

            Frame frame = assembleOwned(request, null);
            BackgroundAttributes.Image normalized = (BackgroundAttributes.Image) frame.getBackground();

            assertThat(normalized.key()).isEqualTo(BG_KEY);
            assertThat(normalized.assetId()).isEqualTo("As3");
            assertThat(normalized.fit()).isEqualTo(BackgroundAttributes.Fit.CONTAIN);
            assertThat(normalized.focalX()).isEqualTo(0.2);
            // 자산 배경은 즉시 삭제 대상이 아니다
            assertThat(assembler.collectAllKeys(frame)).containsExactly(null, PREVIEW_KEY);
        }

        @Test
        @DisplayName("응답: 자산 public id·잠금·구운 PNG key·URL·version 이 실린다")
        void responseCarriesNewFields() {
            given(frameAssetManager.resolveImageSource(anyString())).willAnswer(i -> "url:" + i.getArgument(0));
            given(frameAssetManager.resolveSource(any(), anyString())).willAnswer(i -> i.getArgument(1));
            // 컴포넌트가 가진 자산 id(source·구운 PNG 둘 다)를 모아 한 번에 묻는다
            given(frameAssetResolver.publicIds(Set.of(7L, 8L))).willReturn(Map.of(7L, "As7", 8L, "As8"));
            Frame frame = colorFrame();
            frame.addComponent(FrameComponent.builder().source(STICKER_KEY).type(ComponentType.STICKER)
                    .assetId(7L).locked(true).build());
            frame.addComponent(FrameComponent.builder().source("봄").type(ComponentType.TEXT)
                    .renderedKey(RENDERED_KEY).renderedAssetId(8L).zIndex(1).build());

            FrameResponse response = assembler.toFrameResponse(frame);

            FrameResponse.ComponentResponse sticker = response.components().get(0);
            assertThat(sticker.assetId()).isEqualTo("As7");
            assertThat(sticker.locked()).isTrue();
            assertThat(sticker.key()).isEqualTo(STICKER_KEY);
            FrameResponse.ComponentResponse text = response.components().get(1);
            assertThat(text.renderedAssetId()).isEqualTo("As8");
            assertThat(text.renderedKey()).isEqualTo(RENDERED_KEY);
            assertThat(text.renderedUrl()).isEqualTo("url:" + RENDERED_KEY);
        }

        @Test
        @DisplayName("목록 응답: 프레임이 여럿이어도 자산 public id 는 모아서 한 번만 묻는다")
        void listAsksAssetsOnce() {
            given(frameAssetManager.resolveSource(any(), anyString())).willAnswer(i -> i.getArgument(1));
            given(frameAssetResolver.publicIds(Set.of(7L, 8L))).willReturn(Map.of(7L, "As7", 8L, "As8"));
            List<Frame> frames = java.util.stream.LongStream.of(7L, 8L, 7L).mapToObj(assetId -> {
                Frame frame = colorFrame();
                frame.addComponent(FrameComponent.builder().source(STICKER_KEY).type(ComponentType.STICKER).assetId(assetId).build());
                return frame;
            }).toList();

            assertThat(assembler.toFrameResponses(frames)).extracting(response -> response.components().getFirst().assetId())
                    .containsExactly("As7", "As8", "As7");
            then(frameAssetResolver).should().publicIds(any());
        }

        @Test
        @DisplayName("레이어 이미지 픽셀 합이 상한을 넘으면 FRAME-004 — 렌더가 메모리에서 터지기 전에 거부한다(R5 L305, O09)")
        void rejectsTooManyPixels() {
            given(frameAssetResolver.totalPixels(anyCollection())).willReturn(150_000_001L);
            Frame frame = Frame.system("t", "d", "uploads/p.png", FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFFFFF"));

            assertThatThrownBy(() -> assembler.assertComposable(frame))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(FrameErrorCode.SPEC_TOO_LARGE);
        }

        private Asset verifiedAsset(Long id, String publicId, String key, AssetPurpose purpose) {
            Asset asset = Asset.pendingUpload(publicId, 10L, purpose, key, "image/png", 1L, OWNER_ID);
            asset.verify(1L, 10, 10, LocalDateTime.of(2026, 10, 26, 10, 0));
            ReflectionTestUtils.setField(asset, "id", id);
            return asset;
        }
    }

    @Nested
    @DisplayName("scheduleDeletion — 놓아 버린 key 삭제 예약")
    class ScheduleDeletion {

        @Test
        @DisplayName("자산 행이 있는 key 는 건너뛴다 — 발행본·초안이 참조할 수 있어 정리 배치 몫")
        void skipsAssetBackedKeys() {
            given(frameAssetResolver.assetBackedKeys(any())).willReturn(Set.of(STICKER_KEY));

            assembler.scheduleDeletion(Arrays.asList(PHOTO_KEY, STICKER_KEY, null, PHOTO_KEY));

            ArgumentCaptor<Collection<String>> captor = ArgumentCaptor.captor();
            then(frameAssetManager).should().deleteAfterCommit(captor.capture());
            assertThat(captor.getValue()).containsExactly(PHOTO_KEY);
        }

        @Test
        @DisplayName("진행 중인 합성이 가리키는 key 는 지금 지우지 않고 나중으로 미룬다(R5 L307, O17) — 나머지는 바로 지운다")
        void keepsKeysUsedByPendingJobs() {
            given(frameAssetResolver.assetBackedKeys(anyCollection())).willReturn(Set.of());
            given(frameAssetResolver.keysUsedByPendingJobs(anyCollection())).willReturn(Set.of("uploads/in-use.png"));

            assembler.scheduleDeletion(List.of("uploads/in-use.png", "uploads/free.png"));

            then(frameAssetManager).should().deleteAfterCommit(List.of("uploads/free.png"));
            then(frameAssetManager).should().deleteLater(Set.of("uploads/in-use.png"));
        }
    }

    @Nested
    @DisplayName("toFrameResponse — 엔티티 → 응답")
    class ToFrameResponse {

        @Test
        @DisplayName("컴포넌트가 zIndex 오름차순으로 나오고 동률은 추가 순서를 지킨다")
        void sortsByZIndexStably() {
            given(frameAssetManager.resolveImageSource(PREVIEW_KEY)).willReturn("https://preview");
            given(frameAssetManager.resolveSource(any(), anyString()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            Frame frame = colorFrame();
            frame.addComponent(componentWithZIndex("셋", 3));
            frame.addComponent(componentWithZIndex("일-먼저", 1));
            frame.addComponent(componentWithZIndex("일-나중", 1));
            frame.addComponent(componentWithZIndex("둘", 2));

            FrameResponse response = assembler.toFrameResponse(frame);

            assertThat(response.components())
                    .extracting(FrameResponse.ComponentResponse::source)
                    .containsExactly("일-먼저", "일-나중", "둘", "셋");
        }

        @Test
        @DisplayName("width/height null은 0.0으로, scale null은 1.0으로 보정된다")
        void nullDimensionDefaults() {
            given(frameAssetManager.resolveImageSource(PREVIEW_KEY)).willReturn("https://preview");
            given(frameAssetManager.resolveSource(any(), anyString()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            Frame frame = colorFrame();
            frame.addComponent(FrameComponent.builder()
                    .source("봄 여행").type(ComponentType.TEXT).build());

            FrameResponse.ComponentResponse component =
                    assembler.toFrameResponse(frame).components().get(0);

            assertThat(component.width()).isZero();
            assertThat(component.height()).isZero();
            assertThat(component.scale()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("캔버스 크기는 frameType 파생 고정값이고 key·source가 분리돼 나간다")
        void canvasDerivedAndSourceResolved() {
            given(frameAssetManager.resolveImageSource(PREVIEW_KEY)).willReturn("https://preview");
            given(frameAssetManager.resolveSource(ComponentType.PHOTO, PHOTO_KEY))
                    .willReturn("https://photo-presigned");
            Frame frame = colorFrame();
            frame.addComponent(component(ComponentType.PHOTO, PHOTO_KEY));

            FrameResponse response = assembler.toFrameResponse(frame);

            assertThat(response.canvasWidth()).isEqualTo(2000);
            assertThat(response.canvasHeight()).isEqualTo(6000);
            assertThat(response.source()).isEqualTo("https://preview");
            assertThat(response.isSystem()).isTrue();
            FrameResponse.ComponentResponse component = response.components().get(0);
            assertThat(component.source()).isEqualTo("https://photo-presigned");
            assertThat(component.key()).isEqualTo(PHOTO_KEY);
        }

        @Test
        @DisplayName("셀 누끼 토글이 응답에 그대로 실린다 — 편집기 재오픈 시 복원용")
        void cellCutoutsIncluded() {
            given(frameAssetManager.resolveImageSource(PREVIEW_KEY)).willReturn("https://preview");
            Frame frame = Frame.system("기본", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFE4E1"),
                    List.of(true, false, false, false));

            FrameResponse response = assembler.toFrameResponse(frame);

            assertThat(response.cellCutouts()).containsExactly(true, false, false, false);
        }

        @Test
        @DisplayName("IMAGE 배경에는 presigned url이 주입돼 나간다")
        void imageBackgroundGetsUrl() {
            given(frameAssetManager.resolveImageSource(PREVIEW_KEY)).willReturn("https://preview");
            given(frameAssetManager.resolveImageSource(BG_KEY)).willReturn("https://bg-presigned");
            Frame frame = Frame.system("기본", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    ComposeFixtures.imageBackground(BG_KEY, 0.8));

            FrameResponse response = assembler.toFrameResponse(frame);

            assertThat(response.background())
                    .isEqualTo(ComposeFixtures.imageBackground(BG_KEY, 0.8).withUrl("https://bg-presigned"));
        }
    }

    @Nested
    @DisplayName("assembleOwned / assembleSystem — 생성 조립")
    class Assemble {

        @Test
        @DisplayName("소유 프레임은 소유자를 갖고 프리뷰·배경이 정규화되어 조립된다")
        void assemblesOwnedFrame() {
            User user = User.localUser("user@harucut.com", "encoded", "하루컷");
            given(frameAssetManager.normalizeImageKey(eq("preview-url"), any())).willReturn(PREVIEW_KEY);
            FrameCreateRequest request = new FrameCreateRequest("제목", null, "preview-url",
                    FrameType.CLASSIC, null, null, new BackgroundAttributes.Color("#FFF"),
                    List.of(true, false, false, true), null);

            Frame frame = assembler.assembleOwned(user, request, null);

            assertThat(frame.getUser()).isSameAs(user);
            assertThat(frame.isSystem()).isFalse();
            assertThat(frame.getPreviewKey()).isEqualTo(PREVIEW_KEY);
            assertThat(frame.getDescription()).isEmpty();
            assertThat(frame.getBackground()).isEqualTo(new BackgroundAttributes.Color("#FFF"));
            assertThat(frame.getCellCutouts()).containsExactly(true, false, false, true);
        }

        @Test
        @DisplayName("시스템 프레임은 소유자 없이 조립되고 컴포넌트 source도 정규화된다")
        void assemblesSystemFrame() {
            given(frameAssetManager.normalizeImageKey(eq("preview-url"), any())).willReturn(PREVIEW_KEY);
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq(PHOTO_URL), any())).willReturn(PHOTO_KEY);
            FrameCreateRequest request = new FrameCreateRequest("기본", "설명", "preview-url",
                    FrameType.CLASSIC, null, null, new BackgroundAttributes.Color("#FFF"), null,
                    List.of(componentRequest(ComponentType.PHOTO, PHOTO_URL)));

            Frame frame = assembler.assembleSystem(request);

            assertThat(frame.getUser()).isNull();
            assertThat(frame.isSystem()).isTrue();
            assertThat(frame.getComponents()).extracting(FrameComponent::getSource)
                    .containsExactly(PHOTO_KEY);
        }
    }

    @Nested
    @DisplayName("replaceContent — 전체 교체와 잃은 참조 수집")
    class ReplaceContent {

        @Test
        @DisplayName("교체된 배경·프리뷰·빠진 사진만 삭제 예약된다 — kept는 절대 지우지 않는다")
        void collectsOnlyOrphanedKeys() {
            Frame frame = Frame.owned(owner, "옛 제목", "설명", "uploads/old-preview.png", FrameType.CLASSIC,
                    ComposeFixtures.imageBackground("uploads/old-bg.png", 0.8));
            frame.addComponent(component(ComponentType.PHOTO, "uploads/old1.png"));
            frame.addComponent(component(ComponentType.PHOTO, "uploads/kept.png"));
            FrameCreateRequest request = new FrameCreateRequest("새 제목", null, "new-preview-url",
                    FrameType.CLASSIC, null, null,
                    ComposeFixtures.imageBackground("new-bg-url", 0.5), null,
                    List.of(componentRequest(ComponentType.PHOTO, "uploads/kept.png"),
                            componentRequest(ComponentType.PHOTO, "uploads/new1.png")));
            given(frameAssetManager.normalizeImageKey(eq("new-bg-url"), any())).willReturn("uploads/new-bg.png");
            given(frameAssetManager.normalizeImageKey(eq("new-preview-url"), any())).willReturn("uploads/new-preview.png");
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq("uploads/kept.png"), any()))
                    .willReturn("uploads/kept.png");
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq("uploads/new1.png"), any()))
                    .willReturn("uploads/new1.png");

            assembler.replaceContent(frame, request, owner);

            ArgumentCaptor<Collection<String>> captor = ArgumentCaptor.captor();
            then(frameAssetManager).should().deleteAfterCommit(captor.capture());
            assertThat(captor.getValue()).containsExactly(
                    "uploads/old-bg.png", "uploads/old-preview.png", "uploads/old1.png");
            assertThat(frame.getTitle()).isEqualTo("새 제목");
            assertThat(frame.getPreviewKey()).isEqualTo("uploads/new-preview.png");
            assertThat(frame.getBackground())
                    .isEqualTo(ComposeFixtures.imageBackground("uploads/new-bg.png", 0.5));
            assertThat(frame.getComponents()).extracting(FrameComponent::getSource)
                    .containsExactly("uploads/kept.png", "uploads/new1.png");
        }

        @Test
        @DisplayName("교체된 구운 텍스트 key는 삭제 예약되고 유지된 key는 남는다")
        void collectsOrphanedRenderedKeys() {
            Frame frame = Frame.owned(owner, "기본", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFE4E1"));
            frame.addComponent(textComponent("봄", "uploads/text-old.png"));
            frame.addComponent(textComponent("여름", "uploads/text-kept.png"));
            FrameCreateRequest request = new FrameCreateRequest("제목", null, PREVIEW_KEY,
                    FrameType.CLASSIC, null, null, new BackgroundAttributes.Color("#FFE4E1"), null,
                    List.of(componentRequest(ComponentType.TEXT, "봄", "uploads/text-new.png"),
                            componentRequest(ComponentType.TEXT, "여름", "uploads/text-kept.png")));
            given(frameAssetManager.normalizeImageKey(eq(PREVIEW_KEY), any())).willReturn(PREVIEW_KEY);
            given(frameAssetManager.normalizeSource(eq(ComponentType.TEXT), anyString(), any()))
                    .willAnswer(invocation -> invocation.getArgument(1));
            given(frameAssetManager.normalizeImageKey(eq("uploads/text-new.png"), any()))
                    .willReturn("uploads/text-new.png");
            given(frameAssetManager.normalizeImageKey(eq("uploads/text-kept.png"), any()))
                    .willReturn("uploads/text-kept.png");

            assembler.replaceContent(frame, request, owner);

            ArgumentCaptor<Collection<String>> captor = ArgumentCaptor.captor();
            then(frameAssetManager).should().deleteAfterCommit(captor.capture());
            assertThat(captor.getValue()).containsExactly("uploads/text-old.png");
        }

        @Test
        @DisplayName("배경·프리뷰·사진이 전부 그대로면 아무것도 삭제 예약되지 않는다")
        void keepsReusedKeys() {
            Frame frame = Frame.owned(owner, "제목", "설명", "uploads/preview.png", FrameType.CLASSIC,
                    ComposeFixtures.imageBackground("uploads/bg.png", 0.8));
            frame.addComponent(component(ComponentType.PHOTO, "uploads/kept.png"));
            FrameCreateRequest request = new FrameCreateRequest("제목", null, "uploads/preview.png",
                    FrameType.CLASSIC, null, null,
                    ComposeFixtures.imageBackground("uploads/bg.png", 0.8), null,
                    List.of(componentRequest(ComponentType.PHOTO, "uploads/kept.png")));
            given(frameAssetManager.normalizeImageKey(eq("uploads/bg.png"), any())).willReturn("uploads/bg.png");
            given(frameAssetManager.normalizeImageKey(eq("uploads/preview.png"), any())).willReturn("uploads/preview.png");
            given(frameAssetManager.normalizeSource(eq(ComponentType.PHOTO), eq("uploads/kept.png"), any()))
                    .willReturn("uploads/kept.png");

            assembler.replaceContent(frame, request, owner);

            then(frameAssetManager).should(never()).deleteAfterCommit(any());
        }

        @Test
        @DisplayName("전체 교체는 셀 누끼 토글도 갱신한다")
        void replacesCellCutouts() {
            Frame frame = Frame.owned(owner, "제목", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    new BackgroundAttributes.Color("#FFE4E1"),
                    List.of(true, true, true, true));
            FrameCreateRequest request = new FrameCreateRequest("제목", null, PREVIEW_KEY,
                    FrameType.CLASSIC, null, null, new BackgroundAttributes.Color("#FFE4E1"),
                    List.of(false, true, true, false), null);
            given(frameAssetManager.normalizeImageKey(eq(PREVIEW_KEY), any())).willReturn(PREVIEW_KEY);

            assembler.replaceContent(frame, request, owner);

            assertThat(frame.getCellCutouts()).containsExactly(false, true, true, false);
        }
    }

    @Nested
    @DisplayName("collectAllKeys — 삭제용 key 수집")
    class CollectAllKeys {

        @Test
        @DisplayName("사진·구운 텍스트·배경·프리뷰 순으로 전부 수집한다")
        void collectsPhotosBackgroundPreview() {
            Frame frame = Frame.system("제목", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                    ComposeFixtures.imageBackground(BG_KEY, 0.8));
            frame.addComponent(component(ComponentType.PHOTO, PHOTO_KEY));
            frame.addComponent(textComponent("봄 여행", RENDERED_KEY));

            assertThat(assembler.collectAllKeys(frame))
                    .containsExactly(PHOTO_KEY, RENDERED_KEY, BG_KEY, PREVIEW_KEY);
        }

        @Test
        @DisplayName("PHOTO·STICKER 의 source 와 TEXT 의 renderedKey 를 모은다 — TEXT 본문은 빠진다")
        void collectsImageSourcesAndRenderedKeys() {
            Frame frame = colorFrame();
            frame.addComponent(component(ComponentType.PHOTO, PHOTO_KEY));
            frame.addComponent(component(ComponentType.STICKER, STICKER_KEY));
            frame.addComponent(component(ComponentType.STICKER, "/static/stickers/heart.png"));
            frame.addComponent(textComponent("봄 여행", RENDERED_KEY));
            frame.addComponent(textComponent("안 구운 텍스트", null));

            // 정적 스티커 경로도 후보에 들지만 S3Deleter 가 관리 대상(uploads/)만 지운다
            assertThat(assembler.collectAllKeys(frame))
                    .containsExactly(PHOTO_KEY, STICKER_KEY, "/static/stickers/heart.png", RENDERED_KEY, null, PREVIEW_KEY);
        }

        @Test
        @DisplayName("자산(assetId)으로 들어온 이미지는 즉시 지우지 않는다 — 초안·발행본도 참조할 수 있어 정리 배치 몫")
        void skipsAssetBackedKeys() {
            Frame frame = colorFrame();
            frame.addComponent(FrameComponent.builder()
                    .source(STICKER_KEY).type(ComponentType.STICKER).assetId(7L).build());
            frame.addComponent(FrameComponent.builder()
                    .source("봄").type(ComponentType.TEXT).renderedKey(RENDERED_KEY).renderedAssetId(8L).build());

            assertThat(assembler.collectAllKeys(frame)).containsExactly(null, PREVIEW_KEY);
        }

        @Test
        @DisplayName("COLOR 배경은 null로 실려 간다 — deleteAfterCommit 필터가 거른다는 계약")
        void colorBackgroundYieldsNull() {
            Frame frame = colorFrame();
            frame.addComponent(component(ComponentType.PHOTO, PHOTO_KEY));

            assertThat(assembler.collectAllKeys(frame))
                    .containsExactly(PHOTO_KEY, null, PREVIEW_KEY);
        }
    }

    private static FrameCreateRequest.ComponentRequest componentRequest(ComponentType type, String source) {
        return componentRequest(type, source, null);
    }

    private static FrameCreateRequest.ComponentRequest componentRequest(
            ComponentType type, String source, String renderedKey) {
        return new FrameCreateRequest.ComponentRequest(
                null, type, source, renderedKey, null, null, null, null, null, null, null, null);
    }

    private static Frame colorFrame() {
        return Frame.system("기본", "설명", PREVIEW_KEY, FrameType.CLASSIC,
                new BackgroundAttributes.Color("#FFE4E1"));
    }

    private static FrameComponent component(ComponentType type, String source) {
        return FrameComponent.builder().source(source).type(type).build();
    }

    private static FrameComponent textComponent(String source, String renderedKey) {
        return FrameComponent.builder()
                .source(source).type(ComponentType.TEXT).renderedKey(renderedKey).build();
    }

    private static FrameComponent componentWithZIndex(String source, int zIndex) {
        return FrameComponent.builder()
                .source(source).type(ComponentType.TEXT).zIndex(zIndex).build();
    }
}
