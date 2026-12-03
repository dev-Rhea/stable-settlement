import json
import time
from unittest.mock import MagicMock, patch

import pytest

from config.settings import Settings
from src.reconciliation_consumer import ReconciliationEventConsumer


def _make_settings(window_seconds: int = 30) -> Settings:
    return Settings(
        db_url="sqlite:///:memory:",
        kafka_bootstrap_servers="localhost:9092",
        kafka_group_id="test-group",
        kafka_topic="payment-events",
        kms_enabled=False,
        aws_region="ap-northeast-2",
        aws_kms_key_id="alias/test-key",
        aws_endpoint_url=None,
        reconciliation_topic="reconciliation-events",
        analysis_enabled=True,
        anthropic_api_key="test-key",
        analysis_batch_window_seconds=window_seconds,
    )


def _make_msg(payload: dict | None = None, error=None):
    msg = MagicMock()
    msg.error.return_value = error
    if payload is not None:
        msg.value.return_value = json.dumps(payload).encode("utf-8")
    else:
        msg.value.return_value = b""
    return msg


def _mismatch_event(ref: str, date: str = "2026-12-01", status: str = "EXTERNAL_ONLY"):
    return {
        "eventType": "RECONCILIATION_MISMATCH_DETECTED",
        "reconciliationDate": date,
        "paymentReference": ref,
        "status": status,
        "internalAmount": None,
        "externalAmount": "100.00",
        "currency": "USDT",
    }


class TestReconciliationEventConsumer:
    def test_valid_message_is_buffered_and_committed(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(), analyzer)
        kafka = MagicMock()
        msg = _make_msg(_mismatch_event("PAY-001"))

        consumer._handle_message(kafka, msg)

        assert "2026-12-01" in consumer._buffers
        assert len(consumer._buffers["2026-12-01"]) == 1
        kafka.commit.assert_called_once_with(message=msg)

    def test_multiple_messages_same_date_accumulated(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(), analyzer)
        kafka = MagicMock()

        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-001")))
        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-002")))
        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-003")))

        assert len(consumer._buffers["2026-12-01"]) == 3

    def test_messages_different_dates_buffered_separately(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(), analyzer)
        kafka = MagicMock()

        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-001", date="2026-12-01")))
        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-002", date="2026-12-02")))

        assert len(consumer._buffers["2026-12-01"]) == 1
        assert len(consumer._buffers["2026-12-02"]) == 1

    def test_invalid_json_skips_and_commits(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(), analyzer)
        kafka = MagicMock()
        msg = MagicMock()
        msg.error.return_value = None
        msg.value.return_value = b"not-json{{"

        consumer._handle_message(kafka, msg)

        assert not consumer._buffers
        kafka.commit.assert_called_once_with(message=msg)

    def test_missing_date_skips_and_commits(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(), analyzer)
        kafka = MagicMock()
        msg = _make_msg({"paymentReference": "PAY-001", "status": "EXTERNAL_ONLY"})

        consumer._handle_message(kafka, msg)

        assert not consumer._buffers
        kafka.commit.assert_called_once_with(message=msg)

    def test_flush_expired_calls_analyzer_after_window(self):
        analyzer = MagicMock()
        analyzer.analyze.return_value = "analysis result"
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=1), analyzer)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic() - 2  # expired

        consumer._flush_expired()

        analyzer.analyze.assert_called_once_with("2026-12-01", [_mismatch_event("PAY-001")])
        assert "2026-12-01" not in consumer._buffers

    def test_flush_expired_does_not_call_analyzer_before_window(self):
        analyzer = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=60), analyzer)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic()  # just started

        consumer._flush_expired()

        analyzer.analyze.assert_not_called()
        assert "2026-12-01" in consumer._buffers

    def test_analyzer_failure_does_not_crash_consumer(self):
        analyzer = MagicMock()
        analyzer.analyze.side_effect = RuntimeError("Claude API down")
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=1), analyzer)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic() - 2

        # Should not raise
        consumer._flush_expired()

        assert "2026-12-01" not in consumer._buffers

    def test_flush_all_drains_all_buffers(self):
        analyzer = MagicMock()
        analyzer.analyze.return_value = "ok"
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=9999), analyzer)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffers["2026-12-02"] = [_mismatch_event("PAY-002", date="2026-12-02")]
        consumer._buffer_start["2026-12-01"] = time.monotonic()
        consumer._buffer_start["2026-12-02"] = time.monotonic()

        consumer._flush_all()

        assert not consumer._buffers
        assert analyzer.analyze.call_count == 2

    def test_graceful_shutdown_flushes_remaining(self):
        analyzer = MagicMock()
        analyzer.analyze.return_value = "ok"
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=9999), analyzer)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic()

        def poll_side_effect(timeout):
            consumer._running = False
            return None

        with patch("confluent_kafka.Consumer") as MockConsumer:
            mock_kafka = MockConsumer.return_value
            mock_kafka.poll.side_effect = poll_side_effect
            consumer.start()

        analyzer.analyze.assert_called_once()
        mock_kafka.close.assert_called_once()
