-- V43 — 목록·배치가 조건으로 거는 열의 인덱스. 데이터는 바꾸지 않는다

-- 내 사진 목록(회원의 사진을 최신순으로)
CREATE INDEX `idx_user_media_user_created` ON `user_media` (`user_id`, `created_at`);
-- 시스템 프레임 목록
CREATE INDEX `idx_frame_system_created` ON `frame` (`is_system`, `created_at`);
-- 구독 갱신·만료 배치
CREATE INDEX `idx_user_subscription_status_end` ON `user_subscription` (`subscription_status`, `current_period_end`);
-- 갱신 청구 배치
CREATE INDEX `idx_payment_order_status_type` ON `payment_order` (`status`, `order_type`);
-- 탈퇴 배치
CREATE INDEX `idx_users_status_delete_requested` ON `users` (`user_status`, `delete_requested_at`);
