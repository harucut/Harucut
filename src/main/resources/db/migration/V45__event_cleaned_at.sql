-- V45 — 보관 종료 행사의 부가 행(세션·결과 토큰·부스 기기) 정리를 마친 시각 (ADR-0008 §7)
-- 없으면 보관 정리 배치가 이미 치운 행사를 매일 전부 다시 훑는다. 기존 행사는 NULL 이라 다음 배치가 한 번 더 치우고 채운다(지우기는 멱등)

ALTER TABLE `event`
  ADD COLUMN `cleaned_at` datetime(6) DEFAULT NULL,
  ADD KEY `idx_event_cleanup` (`status`, `cleaned_at`, `archived_at`);
