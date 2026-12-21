package com.harucut.event.converter;

import com.harucut.common.converter.EnumSetCsvConverter;
import com.harucut.event.enums.PhotoPermission;
import jakarta.persistence.Converter;

// 사진 권한 집합 ↔ 쉼표 목록
@Converter
public class PhotoPermissionsConverter extends EnumSetCsvConverter<PhotoPermission> {

    public PhotoPermissionsConverter() {
        super(PhotoPermission.class);
    }
}
