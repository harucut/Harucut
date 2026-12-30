-- V42 — 계약이 적용되는 행사를 표로 (contract.event_ids 의 쉼표 목록 → contract_event)
-- 옛 칸 contract.event_ids 는 지우지 않는다 — 이전 이미지로 되돌려도 읽을 수 있게 앱이 함께 쓴다. 새 표로 읽고 쓰는 것이
-- 운영에서 확인되면 다음 마이그레이션에서 지운다.
-- ⚠️ 읽을 수 없는 목록·없는 행사가 있으면 여기서 실패한다. db/precheck/v42-v46.sql 이 그 행을 먼저 찾아 준다(MigrationPrecheck)

CREATE TABLE `contract_event` (
  `contract_id` bigint NOT NULL,
  `event_id` bigint NOT NULL,
  -- 계약에 적은 순서(0부터)
  `sort_order` int NOT NULL,
  PRIMARY KEY (`contract_id`, `event_id`),
  KEY `idx_contract_event_event_id` (`event_id`),
  CONSTRAINT `fk_contract_event_contract` FOREIGN KEY (`contract_id`) REFERENCES `contract` (`contract_id`),
  CONSTRAINT `fk_contract_event_event` FOREIGN KEY (`event_id`) REFERENCES `event` (`event_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO `contract_event` (`contract_id`, `event_id`, `sort_order`)
SELECT c.`contract_id`, item.`event_id`, item.`position` - 1
  FROM `contract` c
  JOIN JSON_TABLE(CONCAT('[', c.`event_ids`, ']'), '$[*]'
         COLUMNS (`position` FOR ORDINALITY, `event_id` bigint PATH '$' ERROR ON ERROR)) item
 WHERE c.`event_ids` IS NOT NULL;
