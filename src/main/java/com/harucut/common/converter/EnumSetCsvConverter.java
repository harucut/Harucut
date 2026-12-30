package com.harucut.common.converter;

import jakarta.persistence.AttributeConverter;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Collectors;

// enum 집합 ↔ 쉼표 목록. 순서는 enum 순서로 고정해 같은 집합이 같은 문자열이 되게 한다. 빈 집합·null 은 빈 문자열
public abstract class EnumSetCsvConverter<E extends Enum<E>> implements AttributeConverter<Set<E>, String> {

    private final Class<E> type;

    protected EnumSetCsvConverter(Class<E> type) {
        this.type = type;
    }

    @Override
    public String convertToDatabaseColumn(Set<E> values) {
        if (values == null || values.isEmpty()) {
            return "";
        }
        return EnumSet.copyOf(values).stream().map(Enum::name).collect(Collectors.joining(","));
    }

    @Override
    public Set<E> convertToEntityAttribute(String value) {
        EnumSet<E> values = EnumSet.noneOf(type);
        if (value == null) {
            return values;
        }
        // 빈 문자열·공백뿐인 값은 아래에서 빈 칸으로 걸러져 같은 빈 집합이 된다
        Arrays.stream(value.split(",")).map(String::strip).filter(name -> !name.isEmpty())
                .map(name -> Enum.valueOf(type, name)).forEach(values::add);
        return values;
    }
}
