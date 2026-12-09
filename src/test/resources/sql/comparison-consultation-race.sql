-- 동시성 테스트 전용 데이터
-- 이 테스트 클래스는 롤백하지 않고 커밋하기 때문에, 다른 테스트와 겹치지 않도록 9101번대 id를 쓴다.
-- 기존 시드(property-/comparison-consultation-test-data.sql)는 넣지 않는다 → 커밋되는 데이터를 최소로 유지

INSERT INTO users (id, kakao_id, nickname, login_email, created_at, updated_at)
VALUES (9101, 9900009101, 'race', 'race@test.com', now(), now());

INSERT INTO comparison_ai_consultations
(id, user_id, property_snapshots, status, is_saved, completed_at, expires_at, created_at, updated_at)
VALUES (9101, 9101, '[]'::jsonb, 'COMPLETED', false, now(),
        '2030-01-01 12:00:00',  -- expires_at: 테스트 코드의 EXPIRES_AT과 반드시 같은 값
        now(), now());
