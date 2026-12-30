package com.harucut.frame.cell;

import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.layout.FrameLayout;
import com.harucut.media.compose.ComposeSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.params.provider.Arguments.arguments;

@DisplayName("자유 사진 칸 검증")
class PhotoCellsTest {

    private static final PhotoCell.Shape RECT = new PhotoCell.Shape(PhotoCell.ShapeType.RECT, 40, null);
    private static final PhotoCell.Shape ELLIPSE = new PhotoCell.Shape(PhotoCell.ShapeType.ELLIPSE, null, null);

    @Test
    @DisplayName("4칸·캔버스 안·shotIndex 0~3 한 번씩·RECT/ELLIPSE 는 통과, null 은 고정 레이아웃이라 검사하지 않는다")
    void valid() {
        assertThatCode(() -> PhotoCells.validate(cells(), FrameType.CLASSIC.getLayout())).doesNotThrowAnyException();
        assertThatCode(() -> PhotoCells.validate(null, FrameType.CLASSIC.getLayout())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("위반은 모아서 한 번에 400 GEN-002 + data.violations[{field, reason}]")
    void violations() {
        List<PhotoCell> cells = new ArrayList<>(cells());
        cells.set(0, new PhotoCell(-1, 200, 1700, 1200, 0, RECT, 0));                                   // 캔버스 밖
        cells.set(1, new PhotoCell(150, 1480, 50, 1200, 200, RECT, 0));                                 // 너무 작음·회전·shot 중복
        cells.set(2, new PhotoCell(150, 2760, 1700, 1200, 0, new PhotoCell.Shape(PhotoCell.ShapeType.RECT, 900, null), 2)); // 반지름
        cells.set(3, new PhotoCell(150, 4040, 1700, 1200, 0, new PhotoCell.Shape(PhotoCell.ShapeType.MASK, null, "Ab12"), 3)); // 마스크

        assertThatThrownBy(() -> PhotoCells.validate(cells, FrameType.CLASSIC.getLayout()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
                    @SuppressWarnings("unchecked")
                    List<Map<String, String>> violations = (List<Map<String, String>>) ((Map<?, ?>) e.getData()).get("violations");
                    assertThat(violations).extracting(v -> v.get("field")).contains(
                            "cells[0]", "cells[1]", "cells[1].rotation", "cells[1].shotIndex", "cells[2].shape.cornerRadius", "cells[3].shape");
                });
    }

    // 첫 칸 하나만 바꿔 위반 하나씩 — 어느 규칙이 어느 field 로 나오는지, 그 규칙만 걸리는지
    static Stream<Arguments> singleViolations() {
        PhotoCell.Shape rect = RECT;
        return Stream.of(
                arguments("빈 칸", null, List.of("cells[0]")),
                arguments("너비 99", new PhotoCell(150, 200, 99, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("높이 99", new PhotoCell(150, 200, 1700, 99, 0, rect, 3), List.of("cells[0]")),
                arguments("x 음수", new PhotoCell(-1, 200, 1700, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("y 음수", new PhotoCell(150, -1, 1700, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("오른쪽으로 1px 넘침", new PhotoCell(301, 200, 1700, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("아래로 1px 넘침", new PhotoCell(150, 4801, 1700, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("int 를 넘는 x+width", new PhotoCell(Integer.MAX_VALUE, 200, 1700, 1200, 0, rect, 3), List.of("cells[0]")),
                arguments("회전 NaN", new PhotoCell(150, 200, 1700, 1200, Double.NaN, rect, 3), List.of("cells[0].rotation")),
                arguments("회전 -180.5", new PhotoCell(150, 200, 1700, 1200, -180.5, rect, 3), List.of("cells[0].rotation")),
                arguments("회전 180.5", new PhotoCell(150, 200, 1700, 1200, 180.5, rect, 3), List.of("cells[0].rotation")),
                arguments("shotIndex -1", new PhotoCell(150, 200, 1700, 1200, 0, rect, -1), List.of("cells[0].shotIndex")),
                arguments("shotIndex 4", new PhotoCell(150, 200, 1700, 1200, 0, rect, 4), List.of("cells[0].shotIndex")),
                arguments("모양 없음", new PhotoCell(150, 200, 1700, 1200, 0, null, 3), List.of("cells[0].shape")),
                arguments("모양 종류 없음", new PhotoCell(150, 200, 1700, 1200, 0, new PhotoCell.Shape(null, 10, null), 3),
                        List.of("cells[0].shape")),
                arguments("반지름 음수", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.RECT, -1, null), 3),
                        List.of("cells[0].shape.cornerRadius")),
                arguments("반지름 min/2 + 1", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.RECT, 601, null), 3),
                        List.of("cells[0].shape.cornerRadius")),
                arguments("RECT 에 마스크", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.RECT, null, "Ab12"), 3),
                        List.of("cells[0].shape.maskAssetId")),
                arguments("ELLIPSE 에 반지름", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.ELLIPSE, 10, null), 3),
                        List.of("cells[0].shape")),
                arguments("ELLIPSE 에 마스크", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.ELLIPSE, null, "Ab12"), 3),
                        List.of("cells[0].shape")),
                arguments("MASK", new PhotoCell(150, 200, 1700, 1200, 0, shape(PhotoCell.ShapeType.MASK, null, "Ab12"), 3),
                        List.of("cells[0].shape")));
    }

    @ParameterizedTest(name = "{0} → {2}")
    @MethodSource("singleViolations")
    @DisplayName("첫 칸의 위반 하나는 그 규칙의 field 하나로만 나온다")
    void singleViolation(String name, PhotoCell first, List<String> fields) {
        List<PhotoCell> cells = new ArrayList<>(cells());
        cells.set(0, first);

        assertThat(violationFields(cells)).containsExactlyElementsOf(fields);
    }

    @Test
    @DisplayName("경계는 통과: 100px, 캔버스에 딱 붙은 칸, ±180 도, 반지름 0·min/2·생략")
    void boundariesPass() {
        List<PhotoCell> cells = List.of(
                new PhotoCell(0, 0, 100, 100, -180, shape(PhotoCell.ShapeType.RECT, 50, null), 0),
                new PhotoCell(300, 4800, 1700, 1200, 180, shape(PhotoCell.ShapeType.RECT, 600, null), 1),
                new PhotoCell(150, 1480, 1700, 1200, 0, shape(PhotoCell.ShapeType.RECT, 0, null), 2),
                new PhotoCell(150, 2760, 1700, 1200, 0, shape(PhotoCell.ShapeType.RECT, null, null), 3));

        assertThatCode(() -> PhotoCells.validate(cells, FrameType.CLASSIC.getLayout())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("칸 수가 4가 아니면 cells 위반 — 3칸이면 그것 하나, 5칸이면 넘친 칸의 shotIndex 도 함께")
    void wrongCount() {
        assertThat(violationFields(cells().subList(0, 3))).containsExactly("cells");

        List<PhotoCell> five = new ArrayList<>(cells());
        five.add(new PhotoCell(150, 200, 1700, 1200, 0, RECT, 0));
        assertThat(violationFields(five)).containsExactly("cells", "cells[4].shotIndex");
    }

    @Test
    @DisplayName("합성 스냅샷: slots 는 칸 순서 그대로의 회전 전 사각형, cells 는 회전·모양·반지름(생략이면 0)·순번")
    void composeSnapshot() {
        assertThat(PhotoCells.slots(cells())).containsExactly(
                new FrameLayout.Slot(150, 200, 1700, 1200), new FrameLayout.Slot(150, 1480, 1700, 1200),
                new FrameLayout.Slot(150, 2760, 1700, 1200), new FrameLayout.Slot(150, 4040, 1700, 1200));
        assertThat(PhotoCells.composeCells(cells())).containsExactly(
                new ComposeSpec.Cell(-4.5, ComposeSpec.CellShape.RECT, 40, 3),
                new ComposeSpec.Cell(3, ComposeSpec.CellShape.ELLIPSE, 0, 2),
                new ComposeSpec.Cell(0, ComposeSpec.CellShape.RECT, 40, 1),
                new ComposeSpec.Cell(180, ComposeSpec.CellShape.ELLIPSE, 0, 0));
        assertThat(PhotoCells.composeCell(0, shape(PhotoCell.ShapeType.RECT, null, null), 2))
                .isEqualTo(new ComposeSpec.Cell(0, ComposeSpec.CellShape.RECT, 0, 2));
    }

    @Test
    @DisplayName("이미지 마스크 칸은 그릴 수 없다 — 검증을 건너뛴 발행본이 와도 다른 모양으로 그리지 않는다")
    void maskCellCannotBeComposed() {
        assertThatThrownBy(() -> PhotoCells.composeCell(0, shape(PhotoCell.ShapeType.MASK, null, "Ab12"), 0))
                .isInstanceOf(IllegalStateException.class);
    }

    private static PhotoCell.Shape shape(PhotoCell.ShapeType type, Integer cornerRadius, String maskAssetId) {
        return new PhotoCell.Shape(type, cornerRadius, maskAssetId);
    }

    @SuppressWarnings("unchecked")
    private static List<String> violationFields(List<PhotoCell> cells) {
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> PhotoCells.validate(cells, FrameType.CLASSIC.getLayout()));
        assertThat(e).as("위반이 있어야 한다").isNotNull();
        assertThat(e.getErrorCode()).isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
        return ((List<Map<String, String>>) ((Map<?, ?>) e.getData()).get("violations")).stream()
                .map(v -> v.get("field")).toList();
    }

    /** CLASSIC 캔버스(2000×6000) 안의 기울어진 4칸, 촬영 순서는 거꾸로 */
    static List<PhotoCell> cells() {
        return List.of(
                new PhotoCell(150, 200, 1700, 1200, -4.5, RECT, 3),
                new PhotoCell(150, 1480, 1700, 1200, 3, ELLIPSE, 2),
                new PhotoCell(150, 2760, 1700, 1200, 0, RECT, 1),
                new PhotoCell(150, 4040, 1700, 1200, 180, ELLIPSE, 0));
    }
}
