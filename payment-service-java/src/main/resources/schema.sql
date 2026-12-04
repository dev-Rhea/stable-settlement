CREATE TABLE IF NOT EXISTS payment (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    payment_reference     VARCHAR(255) NOT NULL UNIQUE,
    sender_id             BIGINT NOT NULL,
    receiver_id           BIGINT NOT NULL,
    amount                DECIMAL(20, 2) NOT NULL,
    currency              VARCHAR(10) NOT NULL,
    status                VARCHAR(20) NOT NULL,
    failure_reason        VARCHAR(500),
    transaction_signature TEXT,
    pg_transaction_id     VARCHAR(255) UNIQUE,
    pg_requested_at       DATETIME(6),
    created_at            DATETIME(6) NOT NULL,
    updated_at            DATETIME(6),
    INDEX idx_payment_sender (sender_id),
    INDEX idx_payment_receiver (receiver_id)
);

CREATE TABLE IF NOT EXISTS user_balance (
    id       BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id  BIGINT NOT NULL UNIQUE,
    balance     DECIMAL(20, 2) NOT NULL,
    currency    VARCHAR(10) NOT NULL,
    held_amount DECIMAL(20, 2) NOT NULL DEFAULT 0,
    version     BIGINT NOT NULL DEFAULT 0,
    INDEX idx_balance_user (user_id)
);

CREATE TABLE IF NOT EXISTS outbox_event (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    aggregate_type VARCHAR(100) NOT NULL,
    aggregate_id   VARCHAR(255) NOT NULL,
    event_type     VARCHAR(100) NOT NULL,
    payload        TEXT NOT NULL,
    published      BOOLEAN NOT NULL DEFAULT FALSE,
    created_at     DATETIME(6) NOT NULL,
    published_at   DATETIME(6),
    INDEX idx_outbox_unpublished (published, created_at)
);

-- Phase 3: Settlement Processor tables

CREATE TABLE IF NOT EXISTS merchant_fee_policy (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    merchant_id    BIGINT NOT NULL,
    fee_type       VARCHAR(20) NOT NULL,
    fee_value      DECIMAL(10, 4) NOT NULL,
    currency       VARCHAR(10) NOT NULL,
    min_fee        DECIMAL(20, 2),
    max_fee        DECIMAL(20, 2),
    effective_from DATE NOT NULL,
    effective_to   DATE,
    UNIQUE KEY uk_merchant_currency_effective (merchant_id, currency, effective_from),
    -- fee_value 는 PERCENTAGE 일 때 비율(2.5% = 0.025), FIXED 일 때 금액이다.
    CONSTRAINT chk_fee_policy_type CHECK (fee_type IN ('PERCENTAGE', 'FIXED')),
    CONSTRAINT chk_fee_policy_value CHECK (fee_value >= 0 AND (fee_type <> 'PERCENTAGE' OR fee_value <= 1)),
    CONSTRAINT chk_fee_policy_bounds CHECK (
        (min_fee IS NULL OR min_fee >= 0)
        AND (max_fee IS NULL OR max_fee >= 0)
        AND (min_fee IS NULL OR max_fee IS NULL OR min_fee <= max_fee))
);

CREATE TABLE IF NOT EXISTS settlement_detail (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    payment_reference VARCHAR(255) NOT NULL UNIQUE,
    merchant_id       BIGINT NOT NULL,
    gross_amount      DECIMAL(20, 2) NOT NULL,
    fee_amount        DECIMAL(20, 2) NOT NULL,
    net_amount        DECIMAL(20, 2) NOT NULL,
    fee_type          VARCHAR(20) NOT NULL,
    fee_rate          DECIMAL(10, 4) NOT NULL,
    currency          VARCHAR(10) NOT NULL,
    settled_at        DATETIME(6) NOT NULL,
    INDEX idx_settlement_merchant (merchant_id),
    INDEX idx_settlement_settled (settled_at)
);

CREATE TABLE IF NOT EXISTS dw_settlement_summary (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    summary_date  DATE NOT NULL,
    merchant_id   BIGINT NOT NULL,
    currency      VARCHAR(10) NOT NULL,
    total_count   INT NOT NULL DEFAULT 0,
    total_gross   DECIMAL(20, 2) NOT NULL DEFAULT 0,
    total_fee     DECIMAL(20, 2) NOT NULL DEFAULT 0,
    total_net     DECIMAL(20, 2) NOT NULL DEFAULT 0,
    created_at    DATETIME(6) NOT NULL,
    updated_at    DATETIME(6) NOT NULL,
    UNIQUE KEY uk_summary_date_merchant_currency (summary_date, merchant_id, currency)
);

-- Phase 4: KMS tables

CREATE TABLE IF NOT EXISTS signing_key (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id               BIGINT NOT NULL UNIQUE,
    encrypted_private_key TEXT NOT NULL,
    encrypted_data_key    TEXT NOT NULL,
    kms_key_id            VARCHAR(255) NOT NULL,
    public_key            TEXT NOT NULL,
    algorithm             VARCHAR(50) NOT NULL DEFAULT 'SHA256withECDSA',
    created_at            DATETIME(6) NOT NULL,
    updated_at            DATETIME(6),
    INDEX idx_signing_key_user (user_id)
);

CREATE TABLE IF NOT EXISTS merchant_sensitive_data (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    merchant_id           BIGINT NOT NULL,
    encrypted_account_info TEXT NOT NULL,
    encrypted_data_key    TEXT NOT NULL,
    kms_key_id            VARCHAR(255) NOT NULL,
    created_at            DATETIME(6) NOT NULL,
    updated_at            DATETIME(6) NOT NULL,
    UNIQUE KEY uk_merchant_sensitive (merchant_id)
);

-- 정산하지 못한 결제 이벤트 보관함 (settlement-processor). 정책 보정 후 src.replay_failures 로 재처리한다.
CREATE TABLE IF NOT EXISTS settlement_failure (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    source_topic      VARCHAR(255) NOT NULL,
    kafka_partition   INT NOT NULL,
    kafka_offset      BIGINT NOT NULL,
    payment_reference VARCHAR(255),
    payload           MEDIUMTEXT NOT NULL,
    error_type        VARCHAR(50) NOT NULL,
    error_message     VARCHAR(2000) NOT NULL,
    status            VARCHAR(20) NOT NULL,
    retry_count       INT NOT NULL DEFAULT 0,
    created_at        DATETIME(6) NOT NULL,
    updated_at        DATETIME(6) NOT NULL,
    resolved_at       DATETIME(6),
    UNIQUE KEY uk_failure_message (source_topic, kafka_partition, kafka_offset),
    INDEX idx_failure_status (status, id),
    INDEX idx_failure_payment_ref (payment_reference),
    CONSTRAINT chk_failure_status CHECK (status IN ('PENDING', 'RESOLVED', 'DISCARDED'))
);

-- Phase 5: PG 승인 대기 (가예약-확정 2단계 모델)

CREATE TABLE IF NOT EXISTS balance_hold (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    payment_reference VARCHAR(255) NOT NULL UNIQUE,
    payer_id          BIGINT NOT NULL,
    amount            DECIMAL(20, 2) NOT NULL,
    currency          VARCHAR(10) NOT NULL,
    status            VARCHAR(20) NOT NULL,
    created_at        DATETIME(6) NOT NULL,
    updated_at        DATETIME(6),
    INDEX idx_balance_hold_payer (payer_id)
);

-- 결제 이벤트 기반 사용자 알림 (payment-events 구독)
CREATE TABLE IF NOT EXISTS payment_notification (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT NOT NULL,
    payment_reference VARCHAR(255) NOT NULL,
    event_type        VARCHAR(40) NOT NULL,
    message           VARCHAR(500) NOT NULL,
    created_at        DATETIME(6) NOT NULL,
    CONSTRAINT uk_payment_notification UNIQUE (payment_reference, event_type, user_id),
    INDEX idx_payment_notification_user (user_id, created_at)
);

-- 대사 불일치 운영 알림 (reconciliation-events 구독)
CREATE TABLE IF NOT EXISTS operational_alert (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    reconciliation_date DATE NOT NULL,
    payment_reference   VARCHAR(255) NOT NULL,
    mismatch_status     VARCHAR(30) NOT NULL,
    internal_amount     DECIMAL(20, 2),
    external_amount     DECIMAL(20, 2),
    currency            VARCHAR(10),
    created_at          DATETIME(6) NOT NULL,
    CONSTRAINT uk_operational_alert UNIQUE (reconciliation_date, payment_reference, mismatch_status)
);

-- 대사 결과 (reconciliation-batch 가 기록, 운영 API 가 조회).
-- 결제 서비스가 배치보다 먼저 기동해도 조회할 수 있도록 같은 정의를 둔다.
-- reconciliation-batch/src/main/resources/schema-reconciliation.sql 과 반드시 같아야 한다 (ReconciliationSchemaConsistencyTest).
CREATE TABLE IF NOT EXISTS reconciliation_result (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    reconciliation_date DATE NOT NULL,
    payment_reference   VARCHAR(255) NOT NULL,
    internal_amount     DECIMAL(20, 2),
    external_amount     DECIMAL(20, 2),
    currency            VARCHAR(10) NOT NULL,
    status              VARCHAR(20) NOT NULL,
    detected_at         DATETIME(6) NOT NULL,
    CONSTRAINT uk_reconciliation_result UNIQUE (reconciliation_date, payment_reference)
);

-- 대사 불일치 LLM 분석 결과 (settlement-processor 가 기록, 운영 API 가 조회)
CREATE TABLE IF NOT EXISTS reconciliation_analysis (
    id                    BIGINT AUTO_INCREMENT PRIMARY KEY,
    reconciliation_date   DATE NOT NULL,
    status                VARCHAR(20) NOT NULL,
    total_count           INT NOT NULL,
    external_only_count   INT NOT NULL,
    internal_only_count   INT NOT NULL,
    amount_mismatch_count INT NOT NULL,
    analysis_text         MEDIUMTEXT,
    error_message         VARCHAR(2000),
    model                 VARCHAR(100) NOT NULL,
    created_at            DATETIME(6) NOT NULL,
    INDEX idx_analysis_date (reconciliation_date, id),
    CONSTRAINT chk_analysis_status CHECK (status IN ('ANALYZED', 'FAILED'))
);
