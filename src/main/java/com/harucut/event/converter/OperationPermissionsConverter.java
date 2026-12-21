package com.harucut.event.converter;

import com.harucut.common.converter.EnumSetCsvConverter;
import com.harucut.event.enums.OperationPermission;
import jakarta.persistence.Converter;

// 운영 권한 집합 ↔ 쉼표 목록
@Converter
public class OperationPermissionsConverter extends EnumSetCsvConverter<OperationPermission> {

    public OperationPermissionsConverter() {
        super(OperationPermission.class);
    }
}
