import json
from unittest.mock import MagicMock, patch

import pytest

from config.settings import Settings
from src.consumer import PaymentEventConsumer
from src.models import SettlementDetail


def _make_settings():
    return Settings(
        db_url="sqlite:///:memory:",
        kafka_bootstrap_servers="localhost:9092",
        kafka_group_id="test-group",
        kafka_topic="payment-events",
        kms_enabled=False,
        aws_region="ap-northeast-2",
        aws_kms_key_id="alias/test-key",
        aws_endpoint_url=None,
    )


def _make_message(payload: dict | None = None, error=None):
    msg = MagicMock()
    msg.error.return_value = error
    if payload is not None:
        msg.value.return_value = json.dumps(payload).encode("utf-8")
    else:
        msg.value.return_value = b""
    return msg


def _make_located_message(value: bytes, topic="payment-events", partition=2, offset=42):
    msg = MagicMock()
    msg.error.return_value = None
    msg.value.return_value = value
    msg.topic.return_value = topic
    msg.partition.return_value = partition
    msg.offset.return_value = offset
    return msg


def _assert_rewound(kafka, msg):
    """커밋하지 않은 메시지는 같은 오프셋으로 되감아야 다음 성공 커밋이 이를 건너뛰지 않는다."""
    kafka.seek.assert_called_once()
    tp = kafka.seek.call_args.args[0]
    assert (tp.topic, tp.partition, tp.offset) == (
        msg.topic(),
        msg.partition(),
        msg.offset(),
    )


def _make_completed_event():
    return {
        "paymentReference": "PAY-001",
        "senderId": "1",
        "receiverId": "100",
        "amount": "10000",
        "currency": "KRW",
        "status": "COMPLETED",
    }


class TestPaymentEventConsumer:
    def test_completed_event_calls_engine_and_cleanser(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()
        detail = MagicMock(spec=SettlementDetail)
        engine.process_payment.return_value = detail

        consumer = PaymentEventConsumer(settings, engine, cleanser)
        msg = _make_message(_make_completed_event())
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        engine.process_payment.assert_called_once_with(
            _make_completed_event(), on_settled=cleanser.apply_in_session
        )
        cleanser.upsert_summary.assert_not_called()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)

    def test_json_parse_failure_skips_and_commits(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)
        msg = MagicMock()
        msg.value.return_value = b"not-json{{"
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        engine.process_payment.assert_not_called()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)

    def test_non_completed_status_skips_and_commits(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)
        event = _make_completed_event()
        event["status"] = "PENDING"
        msg = _make_message(event)
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        engine.process_payment.assert_not_called()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)

    def test_value_error_commits_offset(self):
        settings = _make_settings()
        engine = MagicMock()
        engine.process_payment.side_effect = ValueError("No fee policy")
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)
        msg = _make_message(_make_completed_event())
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        cleanser.upsert_summary.assert_not_called()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)

    def test_retryable_error_does_not_commit(self):
        settings = _make_settings()
        engine = MagicMock()
        engine.process_payment.side_effect = RuntimeError("DB connection lost")
        cleanser = MagicMock()

        sleep = MagicMock()
        consumer = PaymentEventConsumer(settings, engine, cleanser, sleep=sleep)
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        mock_kafka_consumer.commit.assert_not_called()
        _assert_rewound(mock_kafka_consumer, msg)
        sleep.assert_called_once()

    def test_poll_timeout_returns_none_continues(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)

        call_count = 0

        def poll_side_effect(timeout):
            nonlocal call_count
            call_count += 1
            if call_count >= 2:
                consumer._running = False
            return None

        with patch("confluent_kafka.Consumer") as MockConsumer:
            mock_kafka = MockConsumer.return_value
            mock_kafka.poll.side_effect = poll_side_effect

            consumer.start()

            engine.process_payment.assert_not_called()
            mock_kafka.close.assert_called_once()

    def test_graceful_shutdown(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)

        def poll_side_effect(timeout):
            consumer._running = False
            return None

        with patch("confluent_kafka.Consumer") as MockConsumer:
            mock_kafka = MockConsumer.return_value
            mock_kafka.poll.side_effect = poll_side_effect

            consumer.start()

            mock_kafka.close.assert_called_once()

    def test_completed_event_calls_merchant_data_service(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()
        merchant_svc = MagicMock()
        detail = MagicMock(spec=SettlementDetail)
        detail.merchant_id = 100
        detail.currency = "KRW"
        detail.payment_reference = "PAY-001"
        engine.process_payment.return_value = detail

        consumer = PaymentEventConsumer(
            settings, engine, cleanser, merchant_data_service=merchant_svc
        )
        msg = _make_message(_make_completed_event())
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        merchant_svc.store_sensitive_data.assert_called_once_with(
            merchant_id=100,
            account_info={
                "merchant_id": 100,
                "currency": "KRW",
                "last_settlement_ref": "PAY-001",
            },
        )

    def test_merchant_data_service_failure_non_blocking(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()
        merchant_svc = MagicMock()
        merchant_svc.store_sensitive_data.side_effect = RuntimeError("KMS down")
        detail = MagicMock(spec=SettlementDetail)
        engine.process_payment.return_value = detail

        consumer = PaymentEventConsumer(
            settings, engine, cleanser, merchant_data_service=merchant_svc
        )
        msg = _make_message(_make_completed_event())
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        engine.process_payment.assert_called_once()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)

    def test_empty_payload_skips_and_commits(self):
        settings = _make_settings()
        engine = MagicMock()
        cleanser = MagicMock()

        consumer = PaymentEventConsumer(settings, engine, cleanser)
        msg = MagicMock()
        msg.value.return_value = b"{}"
        mock_kafka_consumer = MagicMock()

        consumer._handle_message(mock_kafka_consumer, msg)

        engine.process_payment.assert_not_called()
        mock_kafka_consumer.commit.assert_called_once_with(message=msg)


class TestPaymentEventConsumerFailureStore:
    """처리할 수 없는 이벤트는 오프셋을 커밋하기 전에 실패 테이블에 남겨, 나중에 재처리할 수 있게 한다."""

    def test_value_error_records_failure_then_commits(self):
        engine = MagicMock()
        engine.process_payment.side_effect = ValueError("No fee policy found for merchant=100")
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), engine, MagicMock(), failure_store=store
        )
        raw = json.dumps(_make_completed_event()).encode("utf-8")
        msg = _make_located_message(raw)
        kafka = MagicMock()

        consumer._handle_message(kafka, msg)

        store.record.assert_called_once_with(
            topic="payment-events",
            partition=2,
            offset=42,
            payload=raw.decode("utf-8"),
            payment_reference="PAY-001",
            error_type="INVALID_EVENT",
            error_message="No fee policy found for merchant=100",
        )
        kafka.commit.assert_called_once_with(message=msg)

    def test_parse_error_records_failure_then_commits(self):
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), MagicMock(), MagicMock(), failure_store=store
        )
        msg = _make_located_message(b"not-json{{")
        kafka = MagicMock()

        consumer._handle_message(kafka, msg)

        kwargs = store.record.call_args.kwargs
        assert kwargs["error_type"] == "PARSE_ERROR"
        assert kwargs["payment_reference"] is None
        assert kwargs["payload"] == "not-json{{"
        kafka.commit.assert_called_once_with(message=msg)

    def test_undecodable_bytes_are_stored_with_replacement(self):
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), MagicMock(), MagicMock(), failure_store=store
        )
        msg = _make_located_message(b"\xff\xfe\xfa")

        consumer._handle_message(MagicMock(), msg)

        assert store.record.call_args.kwargs["error_type"] == "PARSE_ERROR"
        assert "�" in store.record.call_args.kwargs["payload"]

    def test_failure_store_error_does_not_commit(self):
        engine = MagicMock()
        engine.process_payment.side_effect = ValueError("invalid")
        store = MagicMock()
        store.record.side_effect = RuntimeError("DB down")
        consumer = PaymentEventConsumer(
            _make_settings(), engine, MagicMock(), failure_store=store, sleep=MagicMock()
        )
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())
        kafka = MagicMock()

        consumer._handle_message(kafka, msg)

        # 기록에 실패하면 커밋하지 않고 되감아 같은 메시지를 다시 읽는다 (유실 방지).
        kafka.commit.assert_not_called()
        _assert_rewound(kafka, msg)

    def test_success_does_not_record_failure(self):
        engine = MagicMock()
        engine.process_payment.return_value = MagicMock(spec=SettlementDetail)
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), engine, MagicMock(), failure_store=store
        )
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())

        consumer._handle_message(MagicMock(), msg)

        store.record.assert_not_called()

    def test_retryable_error_does_not_record_failure(self):
        engine = MagicMock()
        engine.process_payment.side_effect = RuntimeError("DB connection lost")
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), engine, MagicMock(), failure_store=store, sleep=MagicMock()
        )
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())
        kafka = MagicMock()

        consumer._handle_message(kafka, msg)

        store.record.assert_not_called()
        kafka.commit.assert_not_called()


class TestPaymentEventConsumerRobustness:
    def test_successful_message_is_not_rewound(self):
        engine = MagicMock()
        consumer = PaymentEventConsumer(_make_settings(), engine, MagicMock())
        kafka = MagicMock()
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())

        consumer._handle_message(kafka, msg)

        kafka.seek.assert_not_called()
        kafka.commit.assert_called_once_with(message=msg)

    @pytest.mark.parametrize("raw", [b"123", b'"text"', b"[1, 2]", b"null"])
    def test_non_object_json_is_recorded_as_parse_error(self, raw):
        store = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), MagicMock(), MagicMock(), failure_store=store
        )
        kafka = MagicMock()
        msg = _make_located_message(raw)

        consumer._handle_message(kafka, msg)

        assert store.record.call_args.kwargs["error_type"] == "PARSE_ERROR"
        kafka.commit.assert_called_once_with(message=msg)

    def test_unexpected_exception_rewinds_instead_of_crashing(self):
        engine = MagicMock()
        engine.process_payment.side_effect = AttributeError("unexpected bug")
        sleep = MagicMock()
        consumer = PaymentEventConsumer(
            _make_settings(), engine, MagicMock(), sleep=sleep
        )
        kafka = MagicMock()
        msg = _make_located_message(json.dumps(_make_completed_event()).encode())

        consumer._handle_message(kafka, msg)

        kafka.commit.assert_not_called()
        _assert_rewound(kafka, msg)
        sleep.assert_called_once()
