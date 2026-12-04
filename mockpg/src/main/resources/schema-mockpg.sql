-- Mock PG 거래 원장 (mock-pg-server 소유). 대사 배치가 내려받는 일일 거래 CSV 의 원천.
-- 시각은 UTC 로 저장한다. 기동 때마다 실행되지만 IF NOT EXISTS 라 기존 테이블은 바꾸지 않는다:
-- 컬럼·제약을 바꾸면 운영 DB 에는 ALTER 를 직접 적용해야 한다.
CREATE TABLE IF NOT EXISTS mock_pg_transaction (
    pg_transaction_id VARCHAR(64) PRIMARY KEY,
    payment_reference VARCHAR(255) NOT NULL,
    amount            DECIMAL(20, 2) NOT NULL,
    currency          VARCHAR(10) NOT NULL,
    status            VARCHAR(20) NOT NULL,
    created_at        DATETIME(6) NOT NULL,
    decided_at        DATETIME(6),
    INDEX idx_mock_pg_decided_at (decided_at),
    CONSTRAINT chk_mock_pg_status CHECK (status IN ('RECEIVED', 'APPROVED', 'REJECTED'))
);
