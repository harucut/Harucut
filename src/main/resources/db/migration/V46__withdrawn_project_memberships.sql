-- V46 — 이미 탈퇴 처리된 회원에게 남은 프로젝트 권한을 지운다
-- 예전 탈퇴는 이 행을 지우지 않았다(지금은 WorkspaceService.deleteForUser 가 지운다). 유예 중(DELETED_REQUESTED)은 되돌릴 수 있어 두고,
-- 익명화가 끝난 DELETED 만 지운다. 지워질 수는 배포 전에 센다 — docs/deployment-strategy.md

DELETE m FROM `project_membership` m
  JOIN `users` u ON u.`user_id` = m.`user_id`
 WHERE u.`user_status` = 'DELETED';
