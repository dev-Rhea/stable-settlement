from __future__ import annotations

import json
import logging
import signal
import time
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from config.settings import Settings
    from src.reconciliation_analyzer import ReconciliationAnalyzer

logger = logging.getLogger(__name__)

_GROUP_ID = "reconciliation-analyzer-group"


class ReconciliationEventConsumer:
    """
    reconciliation-events 토픽을 구독해 동일 reconciliationDate의 불일치를
    배치로 수집한 뒤 ReconciliationAnalyzer로 분석한다.

    배치 윈도우(analysis_batch_window_seconds) 동안 같은 날짜로 메시지가 더 이상
    도착하지 않으면 flush하여 LLM 분석을 트리거한다.
    """

    def __init__(self, settings: Settings, analyzer: ReconciliationAnalyzer):
        self._settings = settings
        self._analyzer = analyzer
        self._running = False
        # {reconciliationDate: [mismatch_dict, ...]}
        self._buffers: dict[str, list[dict]] = {}
        # {reconciliationDate: monotonic time of first message}
        self._buffer_start: dict[str, float] = {}

    def start(self) -> None:
        from confluent_kafka import Consumer

        consumer = Consumer(
            {
                "bootstrap.servers": self._settings.kafka_bootstrap_servers,
                "group.id": _GROUP_ID,
                "auto.offset.reset": "earliest",
                "enable.auto.commit": False,
            }
        )
        consumer.subscribe([self._settings.reconciliation_topic])
        self._running = True

        def _shutdown(signum, frame):
            logger.info("ReconciliationEventConsumer received signal %s, shutting down", signum)
            self._running = False

        signal.signal(signal.SIGTERM, _shutdown)
        signal.signal(signal.SIGINT, _shutdown)

        logger.info(
            "ReconciliationEventConsumer started, topic=%s, group=%s",
            self._settings.reconciliation_topic,
            _GROUP_ID,
        )

        try:
            while self._running:
                msg = consumer.poll(1.0)
                if msg is None:
                    self._flush_expired()
                    continue
                if msg.error():
                    logger.error("Kafka error: %s", msg.error())
                    continue
                self._handle_message(consumer, msg)
                self._flush_expired()
        finally:
            self._flush_all()
            consumer.close()
            logger.info("ReconciliationEventConsumer closed")

    def _handle_message(self, consumer, msg) -> None:
        try:
            payload = json.loads(msg.value().decode("utf-8"))
        except (json.JSONDecodeError, UnicodeDecodeError) as e:
            logger.error("Failed to parse reconciliation event: %s", e)
            consumer.commit(message=msg)
            return

        date = payload.get("reconciliationDate")
        if not date:
            logger.warning("Missing reconciliationDate in reconciliation event, skipping")
            consumer.commit(message=msg)
            return

        if date not in self._buffers:
            self._buffers[date] = []
            self._buffer_start[date] = time.monotonic()

        self._buffers[date].append(payload)
        consumer.commit(message=msg)
        logger.debug("Buffered mismatch ref=%s date=%s", payload.get("paymentReference"), date)

    def _flush_expired(self) -> None:
        window = self._settings.analysis_batch_window_seconds
        expired = [
            date for date, start in self._buffer_start.items()
            if time.monotonic() - start >= window
        ]
        for date in expired:
            self._analyze_and_clear(date)

    def _flush_all(self) -> None:
        for date in list(self._buffers.keys()):
            self._analyze_and_clear(date)

    def _analyze_and_clear(self, date: str) -> None:
        mismatches = self._buffers.pop(date, [])
        self._buffer_start.pop(date, None)
        if not mismatches:
            return
        logger.info(
            "Analyzing %d reconciliation mismatch(es) for date=%s", len(mismatches), date
        )
        try:
            analysis = self._analyzer.analyze(date, mismatches)
            logger.info("=== Reconciliation Analysis [%s] ===\n%s", date, analysis)
        except Exception:
            logger.exception(
                "LLM analysis failed for date=%s (non-blocking, %d mismatches skipped)",
                date,
                len(mismatches),
            )
