package com.harucut.common.converter;

import com.harucut.entitlement.converter.FeaturesConverter;
import com.harucut.entitlement.enums.Feature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("EnumSetCsvConverter")
class EnumSetCsvConverterTest {

    private final FeaturesConverter converter = new FeaturesConverter();

    @Test
    @DisplayName("저장 — 넣은 순서와 상관없이 enum 순서의 쉼표 목록, 빈 집합·null 은 빈 문자열")
    void toColumn() {
        Set<Feature> reversed = new LinkedHashSet<>(List.of(Feature.BULK_DOWNLOAD, Feature.WHITE_LABEL));

        assertThat(converter.convertToDatabaseColumn(reversed)).isEqualTo("WHITE_LABEL,BULK_DOWNLOAD");
        assertThat(converter.convertToDatabaseColumn(EnumSet.of(Feature.CUSTOM_THEME))).isEqualTo("CUSTOM_THEME");
        assertThat(converter.convertToDatabaseColumn(Set.of())).isEmpty();
        assertThat(converter.convertToDatabaseColumn(null)).isEmpty();
    }

    @Test
    @DisplayName("읽기 — 공백과 빈 칸을 건너뛰고, 빈 문자열·공백·null 은 고칠 수 있는 빈 집합")
    void toAttribute() {
        assertThat(converter.convertToEntityAttribute("BULK_DOWNLOAD, WHITE_LABEL,,")).containsExactly(Feature.WHITE_LABEL, Feature.BULK_DOWNLOAD);
        // 가운데·맨 앞의 빈 칸도 건너뛴다(끝의 빈 칸은 split 이 버린다)
        assertThat(converter.convertToEntityAttribute("BULK_DOWNLOAD,,WHITE_LABEL")).containsExactly(Feature.WHITE_LABEL, Feature.BULK_DOWNLOAD);
        assertThat(converter.convertToEntityAttribute(" , BULK_DOWNLOAD")).containsExactly(Feature.BULK_DOWNLOAD);
        assertThat(converter.convertToEntityAttribute(",")).isEmpty();
        assertThat(converter.convertToEntityAttribute("")).isEmpty();
        assertThat(converter.convertToEntityAttribute("   ")).isEmpty();
        assertThat(converter.convertToEntityAttribute(null)).isEmpty();

        Set<Feature> empty = converter.convertToEntityAttribute(null);
        empty.add(Feature.CUSTOM_THEME);
        assertThat(empty).containsExactly(Feature.CUSTOM_THEME);
    }

    @Test
    @DisplayName("모르는 이름은 조용히 버리지 않고 실패한다")
    void unknownName() {
        assertThatThrownBy(() -> converter.convertToEntityAttribute("WHITE_LABEL,NO_SUCH_FEATURE"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("저장한 문자열을 다시 읽으면 같은 집합이다")
    void roundTrip() {
        Set<Feature> all = EnumSet.allOf(Feature.class);

        assertThat(converter.convertToEntityAttribute(converter.convertToDatabaseColumn(all))).isEqualTo(all);
    }
}
