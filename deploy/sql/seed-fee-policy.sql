-- 운영 DB 가맹점 수수료 정책 입력 템플릿.
-- 정책이 없는 가맹점(결제의 receiverId)은 정산이 "No fee policy found" 로 실패하므로, 가맹점을 열기 전에 입력한다.
--
-- fee_type
--   PERCENTAGE : fee_value 는 비율이다. 2.5% → 0.025 (2.5 로 넣으면 CHECK 제약이 거부한다)
--   FIXED      : fee_value 는 건당 고정 금액이다.
-- min_fee / max_fee : PERCENTAGE 수수료의 하한/상한 (선택). 수수료는 결제 금액을 넘지 않도록 정산 시 제한된다.
-- effective_from / effective_to : 적용 기간. effective_to 가 NULL 이면 무기한.
--
-- 실행 예:
--   docker exec -i -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ss-mysql mysql -uroot stable_settlement < sql/seed-fee-policy.sql

INSERT INTO merchant_fee_policy
    (merchant_id, fee_type, fee_value, currency, min_fee, max_fee, effective_from, effective_to)
VALUES
    -- (가맹점 ID, 'PERCENTAGE', 0.0250, 'USDT', 0.10, NULL, '2026-01-01', NULL)
    (2, 'PERCENTAGE', 0.0250, 'USDT', 0.10, NULL, '2026-01-01', NULL);

-- 기존 DB(이 제약이 생기기 전에 만들어진 테이블)에는 CHECK 제약이 없다. 필요하면 한 번 실행한다:
-- ALTER TABLE merchant_fee_policy
--     ADD CONSTRAINT chk_fee_policy_type CHECK (fee_type IN ('PERCENTAGE', 'FIXED')),
--     ADD CONSTRAINT chk_fee_policy_value CHECK (fee_value >= 0 AND (fee_type <> 'PERCENTAGE' OR fee_value <= 1)),
--     ADD CONSTRAINT chk_fee_policy_bounds CHECK (
--         (min_fee IS NULL OR min_fee >= 0)
--         AND (max_fee IS NULL OR max_fee >= 0)
--         AND (min_fee IS NULL OR max_fee IS NULL OR min_fee <= max_fee));
