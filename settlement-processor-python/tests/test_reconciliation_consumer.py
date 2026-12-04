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

    def test_same_payment_republished_by_rerun_is_counted_once(self):
        """같은 날짜를 다시 대사하면 같은 불일치 이벤트가 재발행된다. 결제 건당 최신 이벤트 하나만 분석한다."""
        consumer = ReconciliationEventConsumer(_make_settings(), MagicMock())
        kafka = MagicMock()
        stale = _mismatch_event("PAY-001", status="AMOUNT_MISMATCH")
        latest = _mismatch_event("PAY-001", status="INTERNAL_ONLY")

        consumer._handle_message(kafka, _make_msg(stale))
        consumer._handle_message(kafka, _make_msg(_mismatch_event("PAY-002")))
        consumer._handle_message(kafka, _make_msg(latest))

        assert consumer._buffers["2026-12-01"] == [latest, _mismatch_event("PAY-002")]
        assert kafka.commit.call_count == 3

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

    def test_graceful_shutdown_records_pending_buffers_without_llm_call(self):
        """종료 중에는 LLM 응답을 기다릴 시간이 없다. 오프셋은 이미 커밋됐으므로 유실 대신 FAILED 로 남긴다."""
        analyzer = MagicMock()
        analyzer.model = "claude-test"
        store = MagicMock()
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=9999), analyzer, store)

        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic()

        def poll_side_effect(timeout):
            consumer.stop()
            return None

        with patch("confluent_kafka.Consumer") as MockConsumer:
            mock_kafka = MockConsumer.return_value
            mock_kafka.poll.side_effect = poll_side_effect
            consumer.start()

        analyzer.analyze.assert_not_called()
        args = store.save_failure.call_args.args
        assert args[0] == "2026-12-01"
        assert "shutdown" in args[2]
        mock_kafka.close.assert_called_once()

    def test_stop_before_start_does_not_poll(self):
        consumer = ReconciliationEventConsumer(_make_settings(), MagicMock())
        consumer.stop()

        with patch("confluent_kafka.Consumer") as MockConsumer:
            consumer.start()

        MockConsumer.return_value.poll.assert_not_called()
        MockConsumer.return_value.close.assert_called_once()

    @pytest.mark.parametrize("bad_date", ["2026-13-01", "yesterday", 20261201])
    def test_invalid_date_is_skipped_without_buffering(self, bad_date):
        consumer = ReconciliationEventConsumer(_make_settings(), MagicMock())
        kafka = MagicMock()
        event = _mismatch_event("PAY-001")
        event["reconciliationDate"] = bad_date
        msg = _make_msg(event)

        consumer._handle_message(kafka, msg)

        assert not consumer._buffers
        kafka.commit.assert_called_once_with(message=msg)

class TestRunsInWorkerThread:
    """main.py 는 분석 컨슈머를 별도 스레드에서 실행한다. 메인 스레드 전용 API 를 쓰면 시작 즉시 죽는다."""

    def test_start_in_worker_thread_runs_until_stopped(self):
        import threading

        consumer = ReconciliationEventConsumer(_make_settings(), MagicMock())
        errors: list[BaseException] = []
        polled = threading.Event()

        def poll_side_effect(timeout):
            polled.set()
            time.sleep(0.01)
            return None

        def run():
            try:
                consumer.start()
            except BaseException as e:  # noqa: BLE001 - 스레드 예외를 테스트로 전달
                errors.append(e)

        with patch("confluent_kafka.Consumer") as MockConsumer:
            mock_kafka = MockConsumer.return_value
            mock_kafka.poll.side_effect = poll_side_effect
            worker = threading.Thread(target=run)
            worker.start()
            assert polled.wait(timeout=2), "worker thread never started polling"
            consumer.stop()
            worker.join(timeout=2)

        assert errors == []
        assert not worker.is_alive()
        mock_kafka.close.assert_called_once()


class TestAnalysisPersistence:
    """분석 결과는 로그뿐 아니라 DB 에 남겨, 결제 서비스의 운영 API 로 조회할 수 있어야 한다."""

    def _expired_consumer(self, analyzer, store):
        consumer = ReconciliationEventConsumer(_make_settings(window_seconds=1), analyzer, store)
        consumer._buffers["2026-12-01"] = [_mismatch_event("PAY-001")]
        consumer._buffer_start["2026-12-01"] = time.monotonic() - 2
        return consumer

    def test_successful_analysis_is_saved(self):
        analyzer = MagicMock()
        analyzer.analyze.return_value = "analysis text"
        analyzer.model = "claude-test"
        store = MagicMock()

        self._expired_consumer(analyzer, store)._flush_expired()

        store.save_success.assert_called_once_with(
            "2026-12-01", [_mismatch_event("PAY-001")], "analysis text", "claude-test"
        )
        store.save_failure.assert_not_called()

    def test_failed_analysis_is_saved_as_failure(self):
        analyzer = MagicMock()
        analyzer.analyze.side_effect = RuntimeError("Claude API down")
        analyzer.model = "claude-test"
        store = MagicMock()

        self._expired_consumer(analyzer, store)._flush_expired()

        args = store.save_failure.call_args.args
        assert args[0] == "2026-12-01"
        assert "Claude API down" in args[2]
        assert args[3] == "claude-test"
        store.save_success.assert_not_called()

    def test_store_error_does_not_crash_consumer(self):
        analyzer = MagicMock()
        analyzer.analyze.return_value = "analysis text"
        analyzer.model = "claude-test"
        store = MagicMock()
        store.save_success.side_effect = RuntimeError("DB down")
        consumer = self._expired_consumer(analyzer, store)

        consumer._flush_expired()

        assert "2026-12-01" not in consumer._buffers
