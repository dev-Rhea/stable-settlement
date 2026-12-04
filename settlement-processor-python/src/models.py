from __future__ import annotations

import datetime
from decimal import Decimal
from typing import Optional

from sqlalchemy import (
    BigInteger,
    CheckConstraint,
    Date,
    DateTime,
    Index,
    Numeric,
    String,
    Text,
    UniqueConstraint,
)
from sqlalchemy.dialects.mysql import DATETIME as MYSQL_DATETIME
from sqlalchemy.dialects.mysql import MEDIUMTEXT
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Base(DeclarativeBase):
    pass


class MerchantFeePolicy(Base):
    __tablename__ = "merchant_fee_policy"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    merchant_id: Mapped[int] = mapped_column(nullable=False)
    fee_type: Mapped[str] = mapped_column(String(20), nullable=False)
    fee_value: Mapped[Decimal] = mapped_column(Numeric(10, 4), nullable=False)
    currency: Mapped[str] = mapped_column(String(10), nullable=False)
    min_fee: Mapped[Optional[Decimal]] = mapped_column(Numeric(20, 2), nullable=True)
    max_fee: Mapped[Optional[Decimal]] = mapped_column(Numeric(20, 2), nullable=True)
    effective_from: Mapped[datetime.date] = mapped_column(Date, nullable=False)
    effective_to: Mapped[Optional[datetime.date]] = mapped_column(
        Date, nullable=True
    )

    __table_args__ = (
        UniqueConstraint(
            "merchant_id",
            "currency",
            "effective_from",
            name="uk_merchant_currency_effective",
        ),
    )


class SettlementDetail(Base):
    __tablename__ = "settlement_detail"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    payment_reference: Mapped[str] = mapped_column(
        String(255), nullable=False, unique=True
    )
    merchant_id: Mapped[int] = mapped_column(nullable=False)
    gross_amount: Mapped[Decimal] = mapped_column(Numeric(20, 2), nullable=False)
    fee_amount: Mapped[Decimal] = mapped_column(Numeric(20, 2), nullable=False)
    net_amount: Mapped[Decimal] = mapped_column(Numeric(20, 2), nullable=False)
    fee_type: Mapped[str] = mapped_column(String(20), nullable=False)
    fee_rate: Mapped[Decimal] = mapped_column(Numeric(10, 4), nullable=False)
    currency: Mapped[str] = mapped_column(String(10), nullable=False)
    settled_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )

    __table_args__ = (
        Index("idx_settlement_merchant", "merchant_id"),
        Index("idx_settlement_settled", "settled_at"),
    )


class DwSettlementSummary(Base):
    __tablename__ = "dw_settlement_summary"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    summary_date: Mapped[datetime.date] = mapped_column(Date, nullable=False)
    merchant_id: Mapped[int] = mapped_column(nullable=False)
    currency: Mapped[str] = mapped_column(String(10), nullable=False)
    total_count: Mapped[int] = mapped_column(nullable=False, default=0)
    total_gross: Mapped[Decimal] = mapped_column(
        Numeric(20, 2), nullable=False, default=Decimal("0")
    )
    total_fee: Mapped[Decimal] = mapped_column(
        Numeric(20, 2), nullable=False, default=Decimal("0")
    )
    total_net: Mapped[Decimal] = mapped_column(
        Numeric(20, 2), nullable=False, default=Decimal("0")
    )
    created_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )
    updated_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )

    __table_args__ = (
        UniqueConstraint(
            "summary_date",
            "merchant_id",
            "currency",
            name="uk_summary_date_merchant_currency",
        ),
    )


class MerchantSensitiveData(Base):
    __tablename__ = "merchant_sensitive_data"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    merchant_id: Mapped[int] = mapped_column(nullable=False)
    encrypted_account_info: Mapped[str] = mapped_column(Text, nullable=False)
    encrypted_data_key: Mapped[str] = mapped_column(Text, nullable=False)
    kms_key_id: Mapped[str] = mapped_column(String(255), nullable=False)
    created_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )
    updated_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )

    __table_args__ = (
        UniqueConstraint("merchant_id", name="uk_merchant_sensitive"),
    )


class SettlementFailure(Base):
    """정산하지 못한 결제 이벤트. 정책 보정 후 src.replay_failures 로 재처리한다."""

    __tablename__ = "settlement_failure"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    source_topic: Mapped[str] = mapped_column(String(255), nullable=False)
    kafka_partition: Mapped[int] = mapped_column(nullable=False)
    kafka_offset: Mapped[int] = mapped_column(BigInteger, nullable=False)
    payment_reference: Mapped[Optional[str]] = mapped_column(
        String(255), nullable=True
    )
    # MySQL TEXT(64KB) 는 Kafka 기본 최대 메시지(1MB)보다 작아 기록이 실패할 수 있다.
    payload: Mapped[str] = mapped_column(
        Text().with_variant(MEDIUMTEXT(), "mysql"), nullable=False
    )
    error_type: Mapped[str] = mapped_column(String(50), nullable=False)
    error_message: Mapped[str] = mapped_column(String(2000), nullable=False)
    status: Mapped[str] = mapped_column(String(20), nullable=False)
    retry_count: Mapped[int] = mapped_column(nullable=False, default=0)
    created_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )
    updated_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False), nullable=False
    )
    resolved_at: Mapped[Optional[datetime.datetime]] = mapped_column(
        DateTime(timezone=False), nullable=True
    )

    __table_args__ = (
        # 같은 메시지가 재전달되어도 실패 기록은 하나만 남는다.
        UniqueConstraint(
            "source_topic",
            "kafka_partition",
            "kafka_offset",
            name="uk_failure_message",
        ),
        Index("idx_failure_status", "status", "id"),
        Index("idx_failure_payment_ref", "payment_reference"),
    )


class ReconciliationAnalysis(Base):
    """대사 불일치에 대한 LLM 분석 결과. 결제 서비스의 운영 API 가 조회한다."""

    __tablename__ = "reconciliation_analysis"

    id: Mapped[int] = mapped_column(primary_key=True, autoincrement=True)
    reconciliation_date: Mapped[datetime.date] = mapped_column(Date, nullable=False)
    status: Mapped[str] = mapped_column(String(20), nullable=False)
    total_count: Mapped[int] = mapped_column(nullable=False)
    external_only_count: Mapped[int] = mapped_column(nullable=False)
    internal_only_count: Mapped[int] = mapped_column(nullable=False)
    amount_mismatch_count: Mapped[int] = mapped_column(nullable=False)
    analysis_text: Mapped[Optional[str]] = mapped_column(
        Text().with_variant(MEDIUMTEXT(), "mysql"), nullable=True
    )
    error_message: Mapped[Optional[str]] = mapped_column(String(2000), nullable=True)
    model: Mapped[str] = mapped_column(String(100), nullable=False)
    # UTC (naive). MySQL DDL 은 DATETIME(6).
    created_at: Mapped[datetime.datetime] = mapped_column(
        DateTime(timezone=False).with_variant(MYSQL_DATETIME(fsp=6), "mysql"), nullable=False
    )

    __table_args__ = (
        Index("idx_analysis_date", "reconciliation_date", "id"),
        CheckConstraint("status IN ('ANALYZED', 'FAILED')", name="chk_analysis_status"),
    )
