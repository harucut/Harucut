-- V41 — 쿠폰 기능을 통째로 지운다(2026-12-04 사용자 결정 「쿠폰 아예 삭제 / ddl로도 db에서 아예 삭제」).
-- 쿠폰이 만든 것은 coupon·user_coupon 테이블, 구독의 쿠폰 예약 열(reserved_user_coupon_id),
-- 구독 출처 COUPON·상태 GRANTED 다. 구독 행은 쿠폰 말고도 쓰이므로 지우지 않고 값만 거둔다.
-- ⚠️ 아직 남은 쿠폰 무료 구독(GRANTED·COUPON)은 여기서 BASIC 으로 끝난다 — 운영 행 수를 확인한 뒤에 배포한다.

-- 남은 쿠폰 구독을 만료(BASIC)로 — UserSubscription.expireToFree 와 같은 값. 없으면 0행이다
UPDATE `user_subscription`
   SET `source` = NULL, `plan_tier` = 'BASIC', `subscription_status` = 'EXPIRED',
       `current_period_start` = NULL, `current_period_end` = NULL, `auto_renew` = b'0'
 WHERE `subscription_status` = 'GRANTED' OR `source` = 'COUPON';

-- 위에서 GRANTED·COUPON 이 남지 않았으므로 enum 을 줄여도 잘리는 값이 없다
ALTER TABLE `user_subscription`
  DROP COLUMN `reserved_user_coupon_id`,
  MODIFY COLUMN `source` enum('WEB','APP_STORE','PLAY_STORE') COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  MODIFY COLUMN `subscription_status` enum('ACTIVE','CANCELED','EXPIRED','PAST_DUE') COLLATE utf8mb4_unicode_ci NOT NULL;

-- user_coupon 이 coupon 을 외래 키로 가리키므로 user_coupon 먼저
DROP TABLE `user_coupon`;
DROP TABLE `coupon`;
