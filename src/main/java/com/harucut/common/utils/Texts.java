package com.harucut.common.utils;

/** 사람이 적는 선택 입력(메모·연락처)의 정리 — 서비스마다 같은 한 줄을 갖지 않게 여기 둔다 */
public final class Texts {

    private Texts() {
    }

    /** 없거나 공백뿐이면 null, 아니면 앞뒤 공백을 뗀 값 */
    public static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
