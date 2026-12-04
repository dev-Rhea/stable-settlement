import pytest

from src.failure_store import (
    ERROR_INVALID_EVENT,
    ERROR_PARSE,
    STATUS_DISCARDED,
    STATUS_PENDING,
    STATUS_RESOLVED,
    FailureStore,
)
from src.models import SettlementFailure


def _record(store, offset=10, ref="PAY-001", error_type=ERROR_INVALID_EVENT, message="boom"):
    return store.record(
        topic="payment-events",
        partition=0,
        offset=offset,
        payload='{"paymentReference": "PAY-001"}',
        payment_reference=ref,
        error_type=error_type,
        error_message=message,
    )


class TestFailureStoreRecord:
    def test_record_creates_pending_failure(self, session_factory):
        store = FailureStore(session_factory)

        failure_id = _record(store)

        with session_factory() as s:
            row = s.get(SettlementFailure, failure_id)
            assert row.status == STATUS_PENDING
            assert row.source_topic == "payment-events"
            assert row.kafka_partition == 0
            assert row.kafka_offset == 10
            assert row.payment_reference == "PAY-001"
            assert row.error_type == ERROR_INVALID_EVENT
            assert row.error_message == "boom"
            assert row.retry_count == 0
            assert row.resolved_at is None

    def test_redelivered_message_does_not_duplicate(self, session_factory):
        store = FailureStore(session_factory)

        first = _record(store, message="first")
        second = _record(store, message="second")

        assert first == second
        with session_factory() as s:
            rows = s.query(SettlementFailure).all()
            assert len(rows) == 1
            assert rows[0].error_message == "second"

    def test_parse_error_without_reference(self, session_factory):
        store = FailureStore(session_factory)

        failure_id = _record(store, ref=None, error_type=ERROR_PARSE)

        with session_factory() as s:
            row = s.get(SettlementFailure, failure_id)
            assert row.payment_reference is None
            assert row.error_type == ERROR_PARSE

    def test_long_error_message_is_truncated(self, session_factory):
        store = FailureStore(session_factory)

        failure_id = _record(store, message="x" * 10_000)

        with session_factory() as s:
            assert len(s.get(SettlementFailure, failure_id).error_message) <= 2000


class TestFailureStoreLifecycle:
    def test_list_pending_returns_only_pending_in_id_order(self, session_factory):
        store = FailureStore(session_factory)
        a = _record(store, offset=1)
        b = _record(store, offset=2)
        c = _record(store, offset=3)
        store.mark_resolved(b)

        pending = store.list_pending(limit=10)

        assert [f.id for f in pending] == [a, c]

    def test_list_pending_respects_limit(self, session_factory):
        store = FailureStore(session_factory)
        for offset in range(5):
            _record(store, offset=offset)

        assert len(store.list_pending(limit=2)) == 2

    def test_mark_resolved_sets_status_and_time(self, session_factory):
        store = FailureStore(session_factory)
        failure_id = _record(store)

        store.mark_resolved(failure_id)

        with session_factory() as s:
            row = s.get(SettlementFailure, failure_id)
            assert row.status == STATUS_RESOLVED
            assert row.resolved_at is not None

    def test_mark_retry_failed_increments_count_and_keeps_pending(self, session_factory):
        store = FailureStore(session_factory)
        failure_id = _record(store)

        store.mark_retry_failed(failure_id, "still broken")
        store.mark_retry_failed(failure_id, "still broken again")

        with session_factory() as s:
            row = s.get(SettlementFailure, failure_id)
            assert row.status == STATUS_PENDING
            assert row.retry_count == 2
            assert row.error_message == "still broken again"

    def test_mark_discarded(self, session_factory):
        store = FailureStore(session_factory)
        failure_id = _record(store)

        store.mark_discarded(failure_id)

        with session_factory() as s:
            assert s.get(SettlementFailure, failure_id).status == STATUS_DISCARDED
        assert store.list_pending(limit=10) == []

    def test_unknown_id_raises(self, session_factory):
        store = FailureStore(session_factory)

        with pytest.raises(LookupError):
            store.mark_resolved(999)


class TestFailureStoreRobustness:
    def test_long_payment_reference_is_truncated(self, session_factory):
        store = FailureStore(session_factory)

        failure_id = _record(store, ref="R" * 1000)

        with session_factory() as s:
            assert len(s.get(SettlementFailure, failure_id).payment_reference) == 255

    def test_concurrent_insert_conflict_returns_existing_row(self, session_factory):
        # 다른 컨슈머가 먼저 같은 메시지를 기록한 상황: INSERT 가 유니크 충돌하면 기존 행을 갱신한다.
        store = FailureStore(session_factory)
        existing = _record(store, message="first")

        again = _record(store, message="from another consumer")

        assert again == existing
        with session_factory() as s:
            assert s.query(SettlementFailure).count() == 1

    def test_redelivery_keeps_terminal_status(self, session_factory):
        store = FailureStore(session_factory)
        failure_id = _record(store)
        store.mark_discarded(failure_id)

        _record(store, message="redelivered after offset reset")

        with session_factory() as s:
            assert s.get(SettlementFailure, failure_id).status == STATUS_DISCARDED

    def test_discard_requires_pending(self, session_factory):
        store = FailureStore(session_factory)
        failure_id = _record(store)
        store.mark_resolved(failure_id)

        with pytest.raises(ValueError, match="not PENDING"):
            store.mark_discarded(failure_id)

        with session_factory() as s:
            assert s.get(SettlementFailure, failure_id).status == STATUS_RESOLVED
