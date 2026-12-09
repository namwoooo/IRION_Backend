-- 테스트가 끝날 때마다 실행. FK 때문에 자식(컨설팅) → 부모(회원) 순서로 지운다.
DELETE FROM comparison_ai_consultations WHERE user_id = 9101;
DELETE FROM users WHERE id = 9101;
