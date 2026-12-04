from __future__ import annotations

import json
import logging
import signal
import time
from typing import TYPE_CHECKING

from config.settings import Settings
from src.data_cleanser import DataCleanser
from src.failure_store import ERROR_INVALID_EVENT, ERROR_PARSE
from src.settlement_engine import SettlementEngine

if TYPE_CHECKING:
    from src.failure_store import FailureStore
    from src.merchant_data_service import MerchantDataService

logger = logging.getLogger(__name__)

DEFAULT_RETRY_BACKOFF_SECONDS = 5.0


def apply_settlement(
    settlement_engine: SettlementEngine,
    data_cleanser: DataCleanser,
    merchant_data_service: MerchantDataService | None,
    payload: dict,
):
    """결제 이벤트 하나를 정산하고 요약·가맹점 데이터를 갱신한다. 컨슈머와 재처리 CLI 가 공유한다.

    ValueError 는 재시도해도 같은 결과인 오류(잘못된 이벤트·정책)이고,
    그 밖의 예외는 일시적 오류로 본다.
    """
    # 정산 상세와 일별 요약을 한 트랜잭션으로 커밋한다. 그래야 "이미 정산됨(None)" 이
    # "요약까지 반영됨" 을 뜻하게 되어, 재전달·재처리 때 요약이 빠지거나 중복되지 않는다.
    detail = settlement_engine.process_payment(
        payload, on_settled=data_cleanser.apply_in_session
    )
    if detail is not None:
        _encrypt_merchant_data(merchant_data_service, detail)
    return detail


def _encrypt_merchant_data(merchant_data_service, detail) -> None:
    if merchant_data_service is None:
        return
    try:
        merchant_data_service.store_sensitive_data(
            merchant_id=detail.merchant_id,
            account_info={
                "merchant_id": detail.merchant_id,
                "currency": detail.currency,
                "last_settlement_ref": detail.payment_reference,
            },
        )
    except Exception:
        logger.exception(
            "Failed to encrypt merchant data for merchant_id=%s (non-blocking)",
            detail.merchant_id,
        )


class PaymentEventConsumer:
    def __init__(
        self,
        settings: Settings,
        settlement_engine: SettlementEngine,
        data_cleanser: DataCleanser,
        merchant_data_service: MerchantDataService | None = None,
        failure_store: FailureStore | None = None,
        retry_backoff_seconds: float = DEFAULT_RETRY_BACKOFF_SECONDS,
        sleep=time.sleep,
    ):
        self._settings = settings
        self._settlement_engine = settlement_engine
        self._data_cleanser = data_cleanser
        self._merchant_data_service = merchant_data_service
        self._failure_store = failure_store
        self._retry_backoff_seconds = retry_backoff_seconds
        self._sleep = sleep
        self._running = False

    def start(self) -> None:
        from confluent_kafka import Consumer

        consumer = Consumer(
            {
                "bootstrap.servers": self._settings.kafka_bootstrap_servers,
                "group.id": self._settings.kafka_group_id,
                "auto.offset.reset": "earliest",
                "enable.auto.commit": False,
            }
        )
        consumer.subscribe([self._settings.kafka_topic])

        self._running = True

        def _shutdown(signum, frame):
            logger.info("Received signal %s, shutting down...", signum)
            self._running = False

        signal.signal(signal.SIGTERM, _shutdown)
        signal.signal(signal.SIGINT, _shutdown)

        logger.info(
            "Consumer started, topic=%s, group=%s",
            self._settings.kafka_topic,
            self._settings.kafka_group_id,
        )

        try:
            while self._running:
                msg = consumer.poll(1.0)
                if msg is None:
                    continue
                if msg.error():
                    logger.error("Kafka error: %s", msg.error())
                    continue

                self._handle_message(consumer, msg)
        finally:
            consumer.close()
            logger.info("Consumer closed")

    def _handle_message(self, consumer, msg) -> None:
        try:
            self._dispatch(consumer, msg)
        except Exception:
            # 예상하지 못한 오류로 컨슈머 프로세스가 죽지 않게 하고, 같은 메시지를 다시 읽는다.
            logger.exception(
                "Unexpected error at %s[%s]@%s, rewinding",
                msg.topic(),
                msg.partition(),
                msg.offset(),
            )
            self._rewind(consumer, msg)

    def _dispatch(self, consumer, msg) -> None:
        raw = msg.value()
        try:
            payload = json.loads(raw.decode("utf-8"))
        except (json.JSONDecodeError, UnicodeDecodeError) as e:
            logger.error("Failed to parse message: %s", e)
            self._record_failure_and_commit(
                consumer, msg, raw, None, ERROR_PARSE, str(e)
            )
            return

        if not isinstance(payload, dict):
            self._record_failure_and_commit(
                consumer, msg, raw, None, ERROR_PARSE, "payload is not a JSON object"
            )
            return

        if not payload:
            logger.warning("Empty payload, skipping")
            consumer.commit(message=msg)
            return

        status = payload.get("status")
        if status != "COMPLETED":
            logger.debug("Skipping non-COMPLETED event: status=%s", status)
            consumer.commit(message=msg)
            return

        payment_reference = payload.get("paymentReference")
        try:
            apply_settlement(
                self._settlement_engine,
                self._data_cleanser,
                self._merchant_data_service,
                payload,
            )
            consumer.commit(message=msg)
        except ValueError as e:
            logger.error(
                "Non-retryable error for ref=%s: %s",
                payment_reference or "unknown",
                e,
            )
            self._record_failure_and_commit(
                consumer, msg, raw, payment_reference, ERROR_INVALID_EVENT, str(e)
            )
        except Exception:
            logger.exception(
                "Retryable error for ref=%s, not committing offset",
                payment_reference or "unknown",
            )
            self._rewind(consumer, msg)

    def _record_failure_and_commit(
        self, consumer, msg, raw: bytes, payment_reference, error_type, error_message
    ) -> None:
        """실패를 보관한 뒤에만 커밋한다. 보관에 실패하면 커밋하지 않아 재전달되게 한다."""
        if self._failure_store is not None:
            try:
                self._failure_store.record(
                    topic=msg.topic(),
                    partition=msg.partition(),
                    offset=msg.offset(),
                    payload=raw.decode("utf-8", errors="replace"),
                    payment_reference=(
                        None if payment_reference is None else str(payment_reference)
                    ),
                    error_type=error_type,
                    error_message=error_message,
                )
            except Exception:
                logger.exception(
                    "Failed to record settlement failure for ref=%s, not committing offset",
                    payment_reference or "unknown",
                )
                self._rewind(consumer, msg)
                return
        consumer.commit(message=msg)

    def _rewind(self, consumer, msg) -> None:
        """커밋하지 않은 메시지 위치로 되감고 잠시 쉰다.

        되감지 않으면 다음 poll 이 N+1 을 돌려주고, N+1 의 커밋이 N 까지 함께 커밋해
        N 이 조용히 유실된다. 쉬는 동안 같은 파티션은 진행하지 않으므로 순서도 유지된다.
        """
        from confluent_kafka import TopicPartition

        consumer.seek(TopicPartition(msg.topic(), msg.partition(), msg.offset()))
        self._sleep(self._retry_backoff_seconds)
