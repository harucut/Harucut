package com.harucut.entitlement.service;

// 문의가 저장됐다. 연락처를 싣지 않는다 — 이벤트가 로그나 예외 메시지에 찍혀도 개인정보가 새지 않게
public record InquiryReceivedEvent(String inquiryPublicId) {
}
