-- V40 — 옛 카카오 로그인 앱 가입자를 새 회원 번호에 잇는 것은 계정마다 한 번뿐이다(2026-11-30 보안 점검, Codex 리뷰 harucut/Harucut#78).
-- 이은 시각을 남기고, 남아 있으면 다시 잇지 않는다 — 나중에 그 이메일을 넘겨받은 사람이 새 카카오 계정으로 이 계정에 들어오지 못하게.
-- 빈 칸을 허용하는 열 추가만이라 기존 행·앱에 영향이 없다.
ALTER TABLE users ADD COLUMN provider_relinked_at DATETIME(6) NULL;
