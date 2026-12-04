from __future__ import annotations

import datetime
import json
import logging
import threading
import time
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from config.settings import Settings
    from src.analysis_store import AnalysisStore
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

    def __init__(
        self,
        settings: Settings,
        analyzer: ReconciliationAnalyzer,
        analysis_store: AnalysisStore | None = None,
    ):
        self._settings = settings
        self._analyzer = analyzer
        self._analysis_store = analysis_store
        self._running = False
        # start() 보다 stop() 이 먼저 불려도 루프가 돌지 않도록 이벤트로도 기록한다.
        self._stop_requested = threading.Event()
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
        # 이 컨슈머는 main.py 에서 별도 스레드로 실행된다. signal.signal() 은 메인 스레드에서만
        # 호출할 수 있으므로 여기서 시그널을 등록하지 않고, 종료는 메인 스레드가 stop() 으로 요청한다.

        logger.info(
            "ReconciliationEventConsumer started, topic=%s, group=%s",
            self._settings.reconciliation_topic,
            _GROUP_ID,
        )

        try:
            while self._running and not self._stop_requested.is_set():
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
            if self._stop_requested.is_set():
                self._record_interrupted()
            else:
                self._flush_all()
            consumer.close()
            logger.info("ReconciliationEventConsumer closed")

    def stop(self) -> None:
        """폴링 루프를 끝낸다. 남은 버퍼는 start() 의 finally 에서 분석된다."""
        self._stop_requested.set()
        self._running = False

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
        if not _is_iso_date(date):
            # 잘못된 날짜로 LLM 을 호출하면 비용만 들고 결과를 저장할 수도 없다.
            logger.warning("Invalid reconciliationDate=%r in reconciliation event, skipping", date)
            consumer.commit(message=msg)
            return

        if date not in self._buffers:
            self._buffers[date] = []
            self._buffer_start[date] = time.monotonic()

        self._buffers[date] = _upsert_by_reference(self._buffers[date], payload)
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

    def _record_interrupted(self) -> None:
        """종료 중에는 LLM 응답을 기다리지 않는다 (docker stop 유예 시간 안에 끝내야 한다).
        버퍼의 오프셋은 이미 커밋됐으므로 조용히 버리지 않고 FAILED 로 남겨 운영 API 에서 보이게 한다."""
        for date in list(self._buffers.keys()):
            mismatches = self._buffers.pop(date)
            self._buffer_start.pop(date, None)
            logger.warning(
                "Shutdown before analysis for date=%s (%d mismatches)", date, len(mismatches)
            )
            self._persist(lambda store, d=date, m=mismatches: store.save_failure(
                d, m, "Interrupted by shutdown before analysis", self._analyzer.model
            ), date)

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
        except Exception as e:
            logger.exception(
                "LLM analysis failed for date=%s (non-blocking, %d mismatches skipped)",
                date,
                len(mismatches),
            )
            self._persist(lambda store: store.save_failure(
                date, mismatches, f"{type(e).__name__}: {e}", self._analyzer.model
            ), date)
            return

        logger.info("=== Reconciliation Analysis [%s] ===\n%s", date, analysis)
        self._persist(lambda store: store.save_success(
            date, mismatches, analysis, self._analyzer.model
        ), date)

    def _persist(self, save, date: str) -> None:
        """분석 결과 저장 실패는 컨슈머를 멈추지 않는다 (분석 결과는 로그에도 남아 있다)."""
        if self._analysis_store is None:
            return
        try:
            save(self._analysis_store)
        except Exception:
            logger.exception("Failed to save reconciliation analysis for date=%s", date)


def _upsert_by_reference(buffer: list[dict], event: dict) -> list[dict]:
    """같은 날짜를 다시 대사하면 같은 결제의 불일치 이벤트가 재발행된다.
    결제 건당 최신 이벤트 하나만 남겨 분석 건수·금액이 부풀지 않게 한다(자리는 처음 위치 유지)."""
    reference = event.get("paymentReference")
    if reference is None or all(e.get("paymentReference") != reference for e in buffer):
        return [*buffer, event]
    return [event if e.get("paymentReference") == reference else e for e in buffer]


def _is_iso_date(value) -> bool:
    if not isinstance(value, str):
        return False
    try:
        datetime.date.fromisoformat(value)
    except ValueError:
        return False
    return True
