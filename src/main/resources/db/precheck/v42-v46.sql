-- V42~V46 을 막는 행 찾기 — 읽기 전용(SELECT 만). V41 까지 적용된 DB 에서 돌린다.
-- 한 줄도 나오지 않으면 올릴 수 있다. 나오면 row_id 의 행을 사람이 보고 고친 뒤 올린다(종류마다 20행까지만 보인다).
-- 앱도 기동할 때 같은 파일을 먼저 돌려, 한 줄이라도 나오면 스키마를 건드리지 않고 멈춘다(MigrationPrecheck).
-- 문장은 모두 problem, row_id, detail 세 열이고 세미콜론으로 끝난다.

SELECT 'contract.event_ids 를 읽을 수 없다' AS problem, contract_id AS row_id, event_ids AS detail
  FROM contract
 WHERE event_ids IS NOT NULL AND event_ids NOT REGEXP '^[0-9]{1,18}(,[0-9]{1,18})*$'
 ORDER BY contract_id LIMIT 20;

SELECT 'contract.event_ids 에 없는 행사가 있다' AS problem, c.contract_id AS row_id, CONCAT('event_id=', item.event_id) AS detail
  FROM contract c
  JOIN JSON_TABLE(IF(c.event_ids REGEXP '^[0-9]{1,18}(,[0-9]{1,18})*$', CONCAT('[', c.event_ids, ']'), '[]'), '$[*]'
         COLUMNS (event_id bigint PATH '$')) item
  LEFT JOIN event e ON e.event_id = item.event_id
 WHERE c.event_ids IS NOT NULL AND e.event_id IS NULL
 ORDER BY c.contract_id LIMIT 20;

SELECT 'contract.event_ids 에 같은 행사가 두 번 있다' AS problem, c.contract_id AS row_id, CONCAT('event_id=', item.event_id) AS detail
  FROM contract c
  JOIN JSON_TABLE(IF(c.event_ids REGEXP '^[0-9]{1,18}(,[0-9]{1,18})*$', CONCAT('[', c.event_ids, ']'), '[]'), '$[*]'
         COLUMNS (event_id bigint PATH '$')) item
 WHERE c.event_ids IS NOT NULL
 GROUP BY c.contract_id, item.event_id HAVING COUNT(*) > 1
 ORDER BY c.contract_id LIMIT 20;

SELECT '열린 booth_pairing 의 lookup 이 겹친다' AS problem, MIN(booth_pairing_id) AS row_id,
       CONCAT('lookup=', lookup, ' booth_pairing_id=', GROUP_CONCAT(booth_pairing_id ORDER BY booth_pairing_id)) AS detail
  FROM booth_pairing
 WHERE status = 'OPEN'
 GROUP BY lookup HAVING COUNT(*) > 1
 ORDER BY row_id LIMIT 20;

SELECT 'export_job_item 에 같은 사진이 두 번 있다' AS problem, MIN(export_job_item_id) AS row_id,
       CONCAT('export_job_id=', export_job_id, ' compose_job_id=', compose_job_id,
              ' export_job_item_id=', GROUP_CONCAT(export_job_item_id ORDER BY export_job_item_id)) AS detail
  FROM export_job_item
 GROUP BY export_job_id, compose_job_id HAVING COUNT(*) > 1
 ORDER BY row_id LIMIT 20;

SELECT 'billing_key 의 회원이 없다' AS problem, b.billing_key_id AS row_id, CONCAT('user_id=', b.user_id) AS detail
  FROM billing_key b LEFT JOIN users u ON u.user_id = b.user_id
 WHERE u.user_id IS NULL
 ORDER BY b.billing_key_id LIMIT 20;

SELECT 'payment_order 의 회원이 없다' AS problem, o.payment_order_id AS row_id, CONCAT('user_id=', o.user_id) AS detail
  FROM payment_order o LEFT JOIN users u ON u.user_id = o.user_id
 WHERE u.user_id IS NULL
 ORDER BY o.payment_order_id LIMIT 20;

SELECT 'user_subscription 의 회원이 없다' AS problem, s.user_subscription_id AS row_id, CONCAT('user_id=', s.user_id) AS detail
  FROM user_subscription s LEFT JOIN users u ON u.user_id = s.user_id
 WHERE u.user_id IS NULL
 ORDER BY s.user_subscription_id LIMIT 20;
