import datetime
import io
import json
from decimal import Decimal
from unittest.mock import MagicMock

import pytest

from src.data_cleanser import DataCleanser
from src.failure_store import (
    ERROR_INVALID_EVENT,
    ERROR_PARSE,
    STATUS_DISCARDED,
    STATUS_PENDING,
    STATUS_RESOLVED,
    FailureStore,
)
from src.models import (
    DwSettlementSummary,
    MerchantFeePolicy,
    SettlementDetail,
    SettlementFailure,
)
from src.replay_failures import FailureReplayer, run_cli
from src.settlement_engine import SettlementEngine


def _event(ref="PAY-001", receiver_id=100, amount="10000", currency="KRW"):
    return {
        "paymentReference": ref,
        "senderId": "1",
        "receiverId": str(receiver_id),
        "amount": amount,
        "currency": currency,
        "status": "COMPLETED",
    }


def _add_policy(session_factory, merchant_id=100, currency="KRW", fee_value="0.0350"):
    with session_factory() as s:
        s.add(
            MerchantFeePolicy(
                merchant_id=merchant_id,
                fee_type="PERCENTAGE",
                fee_value=Decimal(fee_value),
                currency=currency,
                effective_from=datetime.date(2020, 1, 1),
            )
        )
        s.commit()


def _record(store, payload, offset=1, ref="PAY-001", error_type=ERROR_INVALID_EVENT):
    return store.record(
        topic="payment-events",
        partition=0,
        offset=offset,
        payload=payload if isinstance(payload, str) else json.dumps(payload),
        payment_reference=ref,
        error_type=error_type,
        error_message="No fee policy found",
    )


@pytest.fixture
def store(session_factory):
    return FailureStore(session_factory)


@pytest.fixture
def replayer(session_factory, store):
    return FailureReplayer(
        failure_store=store,
        settlement_engine=SettlementEngine(session_factory),
        data_cleanser=DataCleanser(session_factory),
    )


def _status(session_factory, failure_id):
    with session_factory() as s:
        return s.get(SettlementFailure, failure_id)


class TestReplayPending:
    def test_resolves_after_policy_is_fixed(self, session_factory, store, replayer):
        failure_id = _record(store, _event())
        _add_policy(session_factory)

        report = replayer.replay_pending(limit=100)

        assert report.resolved == [failure_id]
        assert _status(session_factory, failure_id).status == STATUS_RESOLVED
        with session_factory() as s:
            detail = s.query(SettlementDetail).one()
            assert detail.payment_reference == "PAY-001"
            assert detail.fee_amount == Decimal("350.00")
            assert s.query(DwSettlementSummary).one().total_count == 1

    def test_still_failing_increments_retry_count(self, session_factory, store, replayer):
        failure_id = _record(store, _event())

        report = replayer.replay_pending(limit=100)

        assert report.still_failing == [failure_id]
        row = _status(session_factory, failure_id)
        assert row.status == STATUS_PENDING
        assert row.retry_count == 1
        assert "No fee policy found" in row.error_message

    def test_already_settled_is_resolved_without_duplicate(self, session_factory, store, replayer):
        _add_policy(session_factory)
        SettlementEngine(session_factory).process_payment(_event())
        failure_id = _record(store, _event())

        report = replayer.replay_pending(limit=100)

        assert report.resolved == [failure_id]
        with session_factory() as s:
            assert s.query(SettlementDetail).count() == 1

    def test_parse_error_is_skipped(self, session_factory, store, replayer):
        failure_id = _record(store, "not-json{{", ref=None, error_type=ERROR_PARSE)

        report = replayer.replay_pending(limit=100)

        assert report.skipped == [failure_id]
        row = _status(session_factory, failure_id)
        assert row.status == STATUS_PENDING
        assert row.retry_count == 0

    def test_dry_run_changes_nothing(self, session_factory, store, replayer):
        failure_id = _record(store, _event())
        _add_policy(session_factory)

        report = replayer.replay_pending(limit=100, dry_run=True)

        assert report.would_replay == [failure_id]
        assert _status(session_factory, failure_id).status == STATUS_PENDING
        with session_factory() as s:
            assert s.query(SettlementDetail).count() == 0

    def test_transient_error_stops_and_keeps_pending(self, session_factory, store):
        first = _record(store, _event("PAY-1"), offset=1, ref="PAY-1")
        second = _record(store, _event("PAY-2"), offset=2, ref="PAY-2")
        engine = MagicMock()
        engine.process_payment.side_effect = RuntimeError("DB connection lost")
        replayer = FailureReplayer(
            failure_store=store, settlement_engine=engine, data_cleanser=MagicMock()
        )

        report = replayer.replay_pending(limit=100)

        assert report.errors == [first]
        assert engine.process_payment.call_count == 1
        for failure_id in (first, second):
            row = _status(session_factory, failure_id)
            assert row.status == STATUS_PENDING
            assert row.retry_count == 0

    def test_respects_limit(self, session_factory, store, replayer):
        for offset in range(3):
            _record(store, _event(f"PAY-{offset}"), offset=offset, ref=f"PAY-{offset}")
        _add_policy(session_factory)

        report = replayer.replay_pending(limit=2)

        assert len(report.resolved) == 2


class TestReplaySingleAndDiscard:
    def test_replay_one_by_id(self, session_factory, store, replayer):
        failure_id = _record(store, _event())
        _add_policy(session_factory)

        report = replayer.replay_one(failure_id)

        assert report.resolved == [failure_id]

    def test_replay_one_rejects_non_pending(self, session_factory, store, replayer):
        failure_id = _record(store, _event())
        store.mark_discarded(failure_id)

        with pytest.raises(ValueError, match="not PENDING"):
            replayer.replay_one(failure_id)

    def test_discard(self, session_factory, store, replayer):
        failure_id = _record(store, "not-json{{", ref=None, error_type=ERROR_PARSE)

        replayer.discard(failure_id)

        assert _status(session_factory, failure_id).status == STATUS_DISCARDED


class TestCli:
    def test_list_prints_pending(self, store, replayer):
        _record(store, _event())
        out = io.StringIO()

        code = run_cli(["--list"], replayer, store, out)

        assert code == 0
        assert "PAY-001" in out.getvalue()
        assert "INVALID_EVENT" in out.getvalue()

    def test_replay_all_exit_code_zero_when_resolved(self, session_factory, store, replayer):
        _record(store, _event())
        _add_policy(session_factory)
        out = io.StringIO()

        code = run_cli([], replayer, store, out)

        assert code == 0
        assert "resolved=1" in out.getvalue()

    def test_exit_code_one_when_still_failing(self, store, replayer):
        _record(store, _event())

        assert run_cli([], replayer, store, io.StringIO()) == 1

    def test_discard_via_cli(self, session_factory, store, replayer):
        failure_id = _record(store, _event())

        code = run_cli(["--discard", str(failure_id)], replayer, store, io.StringIO())

        assert code == 0
        assert _status(session_factory, failure_id).status == STATUS_DISCARDED

    def test_unknown_id_returns_error_code(self, store, replayer):
        out = io.StringIO()

        assert run_cli(["--id", "999"], replayer, store, out) == 2
        assert "not found" in out.getvalue()


class TestReplaySummaryConsistency:
    def test_transient_summary_failure_does_not_lose_summary(self, session_factory, store):
        """요약 반영이 일시 실패하면 정산 상세도 롤백되어, 다음 재처리에서 요약까지 함께 반영된다."""
        failure_id = _record(store, _event())
        _add_policy(session_factory)

        class FlakyCleanser(DataCleanser):
            """첫 호출만 일시 오류를 내는 요약 반영기."""

            calls = 0

            def apply_in_session(self, session, detail):
                FlakyCleanser.calls += 1
                if FlakyCleanser.calls == 1:
                    raise RuntimeError("lock wait timeout")
                super().apply_in_session(session, detail)

        flaky = FlakyCleanser(session_factory)
        replayer = FailureReplayer(
            failure_store=store,
            settlement_engine=SettlementEngine(session_factory),
            data_cleanser=flaky,
        )

        first = replayer.replay_pending(limit=10)
        second = replayer.replay_pending(limit=10)

        assert first.errors == [failure_id]
        assert second.resolved == [failure_id]
        with session_factory() as s:
            assert s.query(SettlementDetail).count() == 1
            assert s.query(DwSettlementSummary).one().total_count == 1
