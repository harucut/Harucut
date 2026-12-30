package com.harucut.frame.converter;

import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.cell.PhotoCell;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 컬럼 ↔ 값 변환의 가장자리(빈 컬럼·없는 값·깨진 JSON) — DB 없이 컨버터만 본다
@DisplayName("프레임 JSON 컬럼 컨버터")
class FrameConvertersTest {

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    @Nested
    @DisplayName("배경")
    class Background {

        private final BackgroundConverter converter = new BackgroundConverter(objectMapper);

        @Test
        @DisplayName("값이 없으면 컬럼도 null, 컬럼이 null·공백이면 값도 null")
        void nullBothWays() {
            assertThat(converter.convertToDatabaseColumn(null)).isNull();
            assertThat(converter.convertToEntityAttribute(null)).isNull();
            assertThat(converter.convertToEntityAttribute("  ")).isNull();
        }

        @Test
        @DisplayName("type 으로 종류를 가려 왕복한다")
        void roundTrip() {
            BackgroundAttributes color = new BackgroundAttributes.Color("#FFE4E1");

            String json = converter.convertToDatabaseColumn(color);

            assertThat(json).contains("\"type\":\"COLOR\"");
            assertThat(converter.convertToEntityAttribute(json)).isEqualTo(color);
        }

        @Test
        @DisplayName("깨진 JSON 은 길어도(200자 넘게) 같은 오류로 크게 실패한다")
        void corruptFailsLoud() {
            assertThatThrownBy(() -> converter.convertToEntityAttribute("{broken"))
                    .isInstanceOf(IllegalStateException.class).hasMessage("저장된 배경 JSON이 깨져 있다");
            assertThatThrownBy(() -> converter.convertToEntityAttribute("{" + "x".repeat(300)))
                    .isInstanceOf(IllegalStateException.class).hasMessage("저장된 배경 JSON이 깨져 있다");
        }
    }

    @Nested
    @DisplayName("스타일 맵")
    class Style {

        private final StyleMapConverter converter = new StyleMapConverter(objectMapper);

        @Test
        @DisplayName("없거나 빈 맵은 {} 로 쓰고, 값이 있으면 그대로 쓴다")
        void writes() {
            assertThat(converter.convertToDatabaseColumn(null)).isEqualTo("{}");
            assertThat(converter.convertToDatabaseColumn(Map.of())).isEqualTo("{}");
            assertThat(converter.convertToDatabaseColumn(Map.of("opacity", 0.5))).isEqualTo("{\"opacity\":0.5}");
        }

        @Test
        @DisplayName("컬럼이 null·공백·깨진 JSON 이면 빈 맵, 아니면 읽은 맵")
        void reads() {
            assertThat(converter.convertToEntityAttribute(null)).isEmpty();
            assertThat(converter.convertToEntityAttribute(" ")).isEmpty();
            assertThat(converter.convertToEntityAttribute("{broken")).isEmpty();
            assertThat(converter.convertToEntityAttribute("{\"opacity\":0.5}")).isEqualTo(Map.of("opacity", 0.5));
        }
    }

    @Nested
    @DisplayName("셀 누끼")
    class CellCutouts {

        private final CellCutoutsConverter converter = new CellCutoutsConverter(objectMapper);

        @Test
        @DisplayName("어떤 입력이든 4칸으로 쓴다 — 없으면 전부 끔, 모자라면 뒤를 끔으로, 넘치면 자른다")
        void writesExactlyFour() {
            assertThat(converter.convertToDatabaseColumn(null)).isEqualTo("[false,false,false,false]");
            assertThat(converter.convertToDatabaseColumn(List.of(true))).isEqualTo("[true,false,false,false]");
            assertThat(converter.convertToDatabaseColumn(List.of(false, true, true, false, true)))
                    .isEqualTo("[false,true,true,false]");
        }

        @Test
        @DisplayName("컬럼이 공백이거나 배열 안에 null 이 있어도 4칸 불리언으로 읽는다")
        void readsExactlyFour() {
            assertThat(converter.convertToEntityAttribute(" ")).containsExactly(false, false, false, false);
            assertThat(converter.convertToEntityAttribute("[true,null,true]")).containsExactly(true, false, true, false);
        }
    }

    @Nested
    @DisplayName("자유 사진 칸")
    class Cells {

        private final PhotoCellsConverter converter = new PhotoCellsConverter(objectMapper);

        @Test
        @DisplayName("값이 없으면 컬럼도 null(고정 레이아웃), 컬럼이 null·공백이면 값도 null")
        void nullBothWays() {
            assertThat(converter.convertToDatabaseColumn(null)).isNull();
            assertThat(converter.convertToEntityAttribute(null)).isNull();
            assertThat(converter.convertToEntityAttribute(" ")).isNull();
        }

        @Test
        @DisplayName("칸 목록은 그대로 왕복한다")
        void roundTrip() {
            List<PhotoCell> cells = List.of(new PhotoCell(150, 200, 1700, 1200, -4.5,
                    new PhotoCell.Shape(PhotoCell.ShapeType.RECT, 40, null), 3));

            assertThat(converter.convertToEntityAttribute(converter.convertToDatabaseColumn(cells))).isEqualTo(cells);
        }

        @Test
        @DisplayName("깨진 JSON 은 고정 레이아웃으로 내려앉지 않고 실패한다")
        void corruptFailsLoud() {
            assertThatThrownBy(() -> converter.convertToEntityAttribute("[broken"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("[broken");
        }
    }
}
