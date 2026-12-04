import datetime
from decimal import Decimal

import pytest

from src.models import MerchantFeePolicy, SettlementDetail
from src.settlement_engine import SettlementEngine


def _insert_policy(
    session,
    merchant_id=100,
    fee_type="PERCENTAGE",
    fee_value=Decimal("0.0350"),
    currency="KRW",
    min_fee=None,
    max_fee=None,
    effective_from=None,
    effective_to=None,
):
    if effective_from is None:
        effective_from = datetime.date(2020, 1, 1)
    policy = MerchantFeePolicy(
        merchant_id=merchant_id,
        fee_type=fee_type,
        fee_value=fee_value,
        currency=currency,
        min_fee=min_fee,
        max_fee=max_fee,
        effective_from=effective_from,
        effective_to=effective_to,
    )
    session.add(policy)
    session.commit()
    return policy


def _make_event(
    payment_reference="PAY-001",
    receiver_id=100,
    amount="10000",
    currency="KRW",
    status="COMPLETED",
):
    return {
        "paymentReference": payment_reference,
        "senderId": "1",
        "receiverId": str(receiver_id),
        "amount": amount,
        "currency": currency,
        "status": status,
    }


class TestSettlementEnginePercentage:
    def test_percentage_fee_calculation(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0350"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="10000"))

        assert detail is not None
        assert detail.fee_amount == Decimal("350.00")
        assert detail.net_amount == Decimal("9650.00")
        assert detail.fee_type == "PERCENTAGE"
        assert detail.fee_rate == Decimal("0.0350")

    def test_min_fee_applied(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0100"), min_fee=Decimal("500.00"))

        engine = SettlementEngine(session_factory)
        # 1% of 10000 = 100, but min_fee = 500
        detail = engine.process_payment(_make_event(amount="10000"))

        assert detail is not None
        assert detail.fee_amount == Decimal("500.00")
        assert detail.net_amount == Decimal("9500.00")

    def test_max_fee_applied(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.1000"), max_fee=Decimal("500.00"))

        engine = SettlementEngine(session_factory)
        # 10% of 10000 = 1000, but max_fee = 500
        detail = engine.process_payment(_make_event(amount="10000"))

        assert detail is not None
        assert detail.fee_amount == Decimal("500.00")
        assert detail.net_amount == Decimal("9500.00")


class TestSettlementEngineFixed:
    def test_fixed_fee_calculation(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="FIXED", fee_value=Decimal("1000.0000"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="50000"))

        assert detail is not None
        assert detail.fee_amount == Decimal("1000.00")
        assert detail.net_amount == Decimal("49000.00")
        assert detail.fee_type == "FIXED"


class TestSettlementEngineEdgeCases:
    def test_no_fee_policy_raises_value_error(self, session_factory):
        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="No fee policy found"):
            engine.process_payment(_make_event())

    def test_duplicate_payment_reference_returns_none(self, session_factory):
        with session_factory() as s:
            _insert_policy(s)

        engine = SettlementEngine(session_factory)
        first = engine.process_payment(_make_event(payment_reference="PAY-DUP"))
        assert first is not None

        second = engine.process_payment(_make_event(payment_reference="PAY-DUP"))
        assert second is None

    def test_zero_amount(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0350"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="0"))

        assert detail is not None
        assert detail.fee_amount == Decimal("0.00")
        assert detail.net_amount == Decimal("0.00")

    def test_large_amount_precision(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0350"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="99999999999.99"))

        assert detail is not None
        assert detail.fee_amount == Decimal("3500000000.00")
        assert detail.net_amount == Decimal("96499999999.99")

    def test_multi_currency_policy(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, currency="KRW", fee_value=Decimal("0.0350"))
            _insert_policy(
                s,
                currency="USD",
                fee_value=Decimal("0.0250"),
                effective_from=datetime.date(2020, 1, 2),
            )

        engine = SettlementEngine(session_factory)
        detail_krw = engine.process_payment(
            _make_event(payment_reference="PAY-KRW", currency="KRW", amount="10000")
        )
        detail_usd = engine.process_payment(
            _make_event(payment_reference="PAY-USD", currency="USD", amount="10000")
        )

        assert detail_krw.fee_amount == Decimal("350.00")
        assert detail_usd.fee_amount == Decimal("250.00")

    def test_expired_policy_not_used(self, session_factory):
        with session_factory() as s:
            _insert_policy(
                s,
                effective_from=datetime.date(2020, 1, 1),
                effective_to=datetime.date(2020, 12, 31),
            )

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="No fee policy found"):
            engine.process_payment(_make_event())

    def test_net_amount_equals_gross_minus_fee(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0333"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="12345.67"))

        expected_fee = (Decimal("12345.67") * Decimal("0.0333")).quantize(
            Decimal("0.01")
        )
        assert detail.fee_amount == expected_fee
        assert detail.net_amount == Decimal("12345.67") - expected_fee


class TestSettlementEngineFeeCap:
    """수수료가 결제 금액을 넘으면 정산액이 음수가 되지 않도록 결제 금액으로 상한을 둔다."""

    def test_fixed_fee_larger_than_amount_is_capped(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="FIXED", fee_value=Decimal("1000.0000"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="300"))

        assert detail is not None
        assert detail.fee_amount == Decimal("300.00")
        assert detail.net_amount == Decimal("0.00")

    def test_min_fee_larger_than_amount_is_capped(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("0.0100"), min_fee=Decimal("500.00"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="200"))

        assert detail is not None
        assert detail.fee_amount == Decimal("200.00")
        assert detail.net_amount == Decimal("0.00")

    def test_fee_equal_to_amount_is_not_changed(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="FIXED", fee_value=Decimal("100.0000"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="100"))

        assert detail is not None
        assert detail.fee_amount == Decimal("100.00")
        assert detail.net_amount == Decimal("0.00")


class TestSettlementEnginePolicyValidation:
    """잘못 입력된 수수료 정책(예: 2.5% 를 2.5 로 입력)으로 정산이 만들어지지 않아야 한다."""

    @pytest.mark.parametrize(
        "fee_value",
        [Decimal("2.5000"), Decimal("1.0001"), Decimal("-0.0100")],
    )
    def test_percentage_rate_out_of_range_raises(self, session_factory, fee_value):
        with session_factory() as s:
            _insert_policy(s, fee_value=fee_value)

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())

        with session_factory() as s:
            assert s.query(SettlementDetail).count() == 0

    def test_percentage_rate_of_one_is_allowed(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_value=Decimal("1.0000"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="100"))

        assert detail.fee_amount == Decimal("100.00")
        assert detail.net_amount == Decimal("0.00")

    def test_negative_fixed_fee_raises(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="FIXED", fee_value=Decimal("-1.0000"))

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())

    def test_unknown_fee_type_raises(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="TIERED")

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())

    def test_min_fee_greater_than_max_fee_raises(self, session_factory):
        with session_factory() as s:
            _insert_policy(
                s, min_fee=Decimal("500.00"), max_fee=Decimal("100.00")
            )

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())

    def test_negative_min_fee_raises(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, min_fee=Decimal("-1.00"))

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())

    def test_negative_max_fee_raises(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, max_fee=Decimal("-1.00"))

        engine = SettlementEngine(session_factory)
        with pytest.raises(ValueError, match="Invalid fee policy"):
            engine.process_payment(_make_event())


class TestSettlementEngineFeeCapRounding:
    def test_cap_never_exceeds_gross_with_extra_decimals(self, session_factory):
        with session_factory() as s:
            _insert_policy(s, fee_type="FIXED", fee_value=Decimal("1.0000"))

        engine = SettlementEngine(session_factory)
        detail = engine.process_payment(_make_event(amount="0.005"))

        assert detail is not None
        assert detail.fee_amount == Decimal("0.00")
        assert detail.net_amount >= Decimal("0")


class TestSettlementEngineSameTransactionCallback:
    """정산 상세와 요약은 한 트랜잭션이어야 '중복 = 요약 반영됨' 이 성립한다."""

    def test_on_settled_runs_in_same_session_before_commit(self, session_factory):
        with session_factory() as s:
            _insert_policy(s)
        seen = {}

        def on_settled(session, detail):
            seen["pending"] = detail in session
            seen["ref"] = detail.payment_reference

        detail = SettlementEngine(session_factory).process_payment(
            _make_event(), on_settled=on_settled
        )

        assert detail is not None
        assert seen == {"pending": True, "ref": "PAY-001"}

    def test_on_settled_failure_rolls_back_detail(self, session_factory):
        with session_factory() as s:
            _insert_policy(s)

        def on_settled(session, detail):
            raise RuntimeError("summary write failed")

        with pytest.raises(RuntimeError):
            SettlementEngine(session_factory).process_payment(
                _make_event(), on_settled=on_settled
            )

        with session_factory() as s:
            assert s.query(SettlementDetail).count() == 0

    def test_duplicate_does_not_call_on_settled(self, session_factory):
        with session_factory() as s:
            _insert_policy(s)
        engine = SettlementEngine(session_factory)
        engine.process_payment(_make_event())
        calls = []

        result = engine.process_payment(
            _make_event(), on_settled=lambda session, d: calls.append(d)
        )

        assert result is None
        assert calls == []
