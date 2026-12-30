-- V44 — 앱이 지키던 약속을 DB 도 지키게 한다: 중복 방지 유니크와 회원 FK
-- ⚠️ 중복·고아 행이 있으면 실패한다. 데이터를 지우지 않는다 — db/precheck/v42-v46.sql 이 막는 행을 찾아 준다(MigrationPrecheck)

-- 열린 연결 코드끼리는 앞 4자(lookup)가 겹치지 않는다. 닫힌 옛 코드와는 겹쳐도 되므로 열린 것만 값을 갖는 열에 건다
ALTER TABLE `booth_pairing`
  ADD COLUMN `open_lookup` char(4) COLLATE utf8mb4_unicode_ci GENERATED ALWAYS AS (IF(`status` = 'OPEN', `lookup`, NULL)) VIRTUAL,
  ADD UNIQUE KEY `uk_booth_pairing_open_lookup` (`open_lookup`);

-- 묶음 하나에 같은 사진은 한 번
ALTER TABLE `export_job_item`
  ADD UNIQUE KEY `uk_export_job_item_job_photo` (`export_job_id`, `compose_job_id`);

-- 회원 행은 탈퇴해도 지우지 않고 익명화한다(UserExitService) — 결제 기록의 user_id 는 계속 유효하다
ALTER TABLE `billing_key`
  ADD CONSTRAINT `fk_billing_key_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`);
ALTER TABLE `payment_order`
  ADD CONSTRAINT `fk_payment_order_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`);
ALTER TABLE `user_subscription`
  ADD CONSTRAINT `fk_user_subscription_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`user_id`);
