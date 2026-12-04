from __future__ import annotations

import datetime
import logging
from decimal import ROUND_DOWN, ROUND_HALF_UP, Decimal

from sqlalchemy import and_, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from src.models import MerchantFeePolicy, SettlementDetail

logger = logging.getLogger(__name__)

TWO_PLACES = Decimal("0.01")
ZERO = Decimal("0")
MAX_PERCENTAGE_RATE = Decimal("1")  # fee_value 는 비율이다 (2.5% == 0.025)
SUPPORTED_FEE_TYPES = frozenset({"PERCENTAGE", "FIXED"})


class SettlementEngine:
    def __init__(self, session_factory):
        self._session_factory = session_factory

    def process_payment(
        self, event: dict, on_settled=None
    ) -> SettlementDetail | None:
        """이벤트를 정산한다. 이미 정산된 결제면 None.

        on_settled(session, detail) 는 정산 상세 INSERT 와 같은 트랜잭션에서 커밋 직전에 호출된다
        (예: DataCleanser.apply_in_session). 콜백이 실패하면 상세도 함께 롤백된다.
        """
        required = ("receiverId", "amount", "currency", "paymentReference")
        missing = [k for k in required if k not in event]
        if missing:
            raise ValueError(f"Missing required event fields: {missing}")

        merchant_id = int(event["receiverId"])
        gross_amount = Decimal(str(event["amount"]))
        if gross_amount < Decimal("0"):
            raise ValueError(f"amount must be non-negative, got {gross_amount}")

        currency = str(event["currency"]).strip()
        if not currency:
            raise ValueError("currency must not be empty")

        payment_reference = str(event["paymentReference"]).strip()
        if not payment_reference:
            raise ValueError("paymentReference must not be empty")

        with self._session_factory() as session:
            return self._settle(
                session,
                payment_reference,
                merchant_id,
                gross_amount,
                currency,
                on_settled,
            )

    def _settle(
        self,
        session: Session,
        payment_reference: str,
        merchant_id: int,
        gross_amount: Decimal,
        currency: str,
        on_settled=None,
    ) -> SettlementDetail | None:
        today = datetime.date.today()
        policy = self._find_policy(session, merchant_id, currency, today)
        if policy is None:
            raise ValueError(
                f"No fee policy found for merchant={merchant_id}, "
                f"currency={currency}, date={today}"
            )

        self._validate_policy(policy)
        fee_amount = self._cap_fee(
            self._calculate_fee(gross_amount, policy), gross_amount, payment_reference
        )
        net_amount = (gross_amount - fee_amount).quantize(
            TWO_PLACES, rounding=ROUND_HALF_UP
        )

        detail = SettlementDetail(
            payment_reference=payment_reference,
            merchant_id=merchant_id,
            gross_amount=gross_amount,
            fee_amount=fee_amount,
            net_amount=net_amount,
            fee_type=policy.fee_type,
            fee_rate=policy.fee_value,
            currency=currency,
            settled_at=datetime.datetime.now(datetime.timezone.utc),
        )

        try:
            session.add(detail)
            # 중복 여부는 상세 INSERT(flush) 시점에만 판단한다. 커밋 시 다른 제약 위반은 재시도 대상이다.
            session.flush()
        except IntegrityError:
            session.rollback()
            logger.warning(
                "Duplicate payment_reference=%s, skipping", payment_reference
            )
            return None

        try:
            if on_settled is not None:
                on_settled(session, detail)
            session.commit()
        except Exception:
            session.rollback()
            raise

        session.refresh(detail)
        session.expunge(detail)
        logger.info(
            "Settlement created: ref=%s, gross=%s, fee=%s, net=%s",
            payment_reference,
            gross_amount,
            fee_amount,
            net_amount,
        )
        return detail

    @staticmethod
    def _find_policy(
        session: Session,
        merchant_id: int,
        currency: str,
        today: datetime.date,
    ) -> MerchantFeePolicy | None:
        stmt = (
            select(MerchantFeePolicy)
            .where(
                and_(
                    MerchantFeePolicy.merchant_id == merchant_id,
                    MerchantFeePolicy.currency == currency,
                    MerchantFeePolicy.effective_from <= today,
                    (
                        (MerchantFeePolicy.effective_to.is_(None))
                        | (MerchantFeePolicy.effective_to >= today)
                    ),
                )
            )
            .order_by(MerchantFeePolicy.effective_from.desc())
        )
        return session.execute(stmt).scalars().first()

    @staticmethod
    def _validate_policy(policy: MerchantFeePolicy) -> None:
        """잘못 입력된 정책으로 정산이 만들어지지 않도록 계산 전에 검증한다."""
        errors = []
        fee_value = Decimal(str(policy.fee_value))

        if policy.fee_type not in SUPPORTED_FEE_TYPES:
            errors.append(f"unsupported fee_type={policy.fee_type}")
        if fee_value < ZERO:
            errors.append(f"fee_value must be non-negative, got {fee_value}")
        if policy.fee_type == "PERCENTAGE" and fee_value > MAX_PERCENTAGE_RATE:
            errors.append(
                f"PERCENTAGE fee_value is a rate in [0, 1] (2.5% = 0.025), got {fee_value}"
            )

        min_fee = None if policy.min_fee is None else Decimal(str(policy.min_fee))
        max_fee = None if policy.max_fee is None else Decimal(str(policy.max_fee))
        if min_fee is not None and min_fee < ZERO:
            errors.append(f"min_fee must be non-negative, got {min_fee}")
        if max_fee is not None and max_fee < ZERO:
            errors.append(f"max_fee must be non-negative, got {max_fee}")
        if min_fee is not None and max_fee is not None and min_fee > max_fee:
            errors.append(f"min_fee({min_fee}) must not exceed max_fee({max_fee})")

        if errors:
            raise ValueError(
                f"Invalid fee policy id={policy.id}, merchant={policy.merchant_id}: "
                + "; ".join(errors)
            )

    @staticmethod
    def _cap_fee(
        fee_amount: Decimal, gross_amount: Decimal, payment_reference: str
    ) -> Decimal:
        """수수료가 결제 금액을 넘으면 결제 금액으로 제한해 정산액이 음수가 되지 않게 한다."""
        if fee_amount <= gross_amount:
            return fee_amount
        # 내림: 소수 셋째 자리 이상 금액에서 반올림으로 상한이 결제 금액을 넘지 않게 한다.
        capped = gross_amount.quantize(TWO_PLACES, rounding=ROUND_DOWN)
        logger.warning(
            "Fee exceeds gross amount, capped: ref=%s, fee=%s, gross=%s",
            payment_reference,
            fee_amount,
            gross_amount,
        )
        return capped

    @staticmethod
    def _calculate_fee(
        gross_amount: Decimal, policy: MerchantFeePolicy
    ) -> Decimal:
        if policy.fee_type == "FIXED":
            return Decimal(str(policy.fee_value)).quantize(
                TWO_PLACES, rounding=ROUND_HALF_UP
            )

        fee = (gross_amount * Decimal(str(policy.fee_value))).quantize(
            TWO_PLACES, rounding=ROUND_HALF_UP
        )

        if policy.min_fee is not None:
            min_fee = Decimal(str(policy.min_fee))
            fee = max(fee, min_fee)

        if policy.max_fee is not None:
            max_fee = Decimal(str(policy.max_fee))
            fee = min(fee, max_fee)

        return fee
