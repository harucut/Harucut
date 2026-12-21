package com.harucut.entitlement.converter;

import com.harucut.common.converter.EnumSetCsvConverter;
import com.harucut.entitlement.enums.Feature;
import jakarta.persistence.Converter;

// 기능 집합 ↔ 쉼표 목록
@Converter
public class FeaturesConverter extends EnumSetCsvConverter<Feature> {

    public FeaturesConverter() {
        super(Feature.class);
    }
}
