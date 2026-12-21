package com.harucut.subscription.enums;

/** 유료 등급의 출처 (ADR-0011 §2). 웹(PortOne 정기결제)만 우리 갱신 배치가 청구하고, 스토어 구독은 스토어 알림·재검증으로 바뀐다 */
public enum SubscriptionSource {
    WEB, APP_STORE, PLAY_STORE;

    /** 스토어(앱스토어·구글 플레이)가 관리하는 구독인가 — 출처가 없으면(null) 아니다 */
    public static boolean isStore(SubscriptionSource source) {
        return source == APP_STORE || source == PLAY_STORE;
    }
}
