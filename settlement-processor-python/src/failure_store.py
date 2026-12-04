"""정산하지 못한 결제 이벤트를 settlement_failure 테이블에 보관하고 상태를 관리한다."""

from __future__ import annotations

import datetime
import logging

from sqlalchemy import select
from sqlalchemy.exc import IntegrityError

from src.models import SettlementFailure

logger = logging.getLogger(__name__)

ERROR_PARSE = "PARSE_ERROR"
ERROR_INVALID_EVENT = "INVALID_EVENT"

STATUS_PENDING = "PENDING"
STATUS_RESOLVED = "RESOLVED"
STATUS_DISCARDED = "DISCARDED"

MAX_ERROR_MESSAGE_LENGTH = 2000
MAX_PAYMENT_REFERENCE_LENGTH = 255


def _now() -> datetime.datetime:
    # DB 컬럼은 timezone 없는 DATETIME 이므로 UTC 기준 naive 값으로 저장한다.
    return datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None)


def _truncate(message: str) -> str:
    return message[:MAX_ERROR_MESSAGE_LENGTH]


class FailureStore:
    def __init__(self, session_factory):
        self._session_factory = session_factory

    def record(
        self,
        *,
        topic: str,
        partition: int,
        offset: int,
        payload: str,
        payment_reference: str | None,
        error_type: str,
        error_message: str,
    ) -> int:
        """실패를 기록하고 id 를 돌려준다. 같은 메시지(topic/partition/offset)는 갱신만 한다.

        INSERT 를 먼저 시도하고 유니크 충돌이면 기존 행을 갱신한다. 리밸런스 직후 두 컨슈머가
        같은 메시지를 동시에 기록해도 한쪽이 실패하지 않는다. 기존 행의 상태(RESOLVED/DISCARDED)는 유지한다.
        """
        now = _now()
        if payment_reference is not None:
            payment_reference = payment_reference[:MAX_PAYMENT_REFERENCE_LENGTH]

        with self._session_factory() as session:
            failure = SettlementFailure(
                source_topic=topic,
                kafka_partition=partition,
                kafka_offset=offset,
                payment_reference=payment_reference,
                payload=payload,
                error_type=error_type,
                error_message=_truncate(error_message),
                status=STATUS_PENDING,
                retry_count=0,
                created_at=now,
                updated_at=now,
            )
            session.add(failure)
            try:
                session.commit()
            except IntegrityError:
                session.rollback()
                return self._update_existing(
                    session, topic, partition, offset, error_type, error_message, now
                )
            logger.warning(
                "Recorded settlement failure id=%s ref=%s type=%s",
                failure.id,
                payment_reference,
                error_type,
            )
            return failure.id

    @staticmethod
    def _update_existing(
        session, topic, partition, offset, error_type, error_message, now
    ) -> int:
        existing = session.execute(
            select(SettlementFailure).where(
                SettlementFailure.source_topic == topic,
                SettlementFailure.kafka_partition == partition,
                SettlementFailure.kafka_offset == offset,
            )
        ).scalar_one()
        existing.error_type = error_type
        existing.error_message = _truncate(error_message)
        existing.updated_at = now
        session.commit()
        return existing.id

    def list_pending(self, limit: int) -> list[SettlementFailure]:
        with self._session_factory() as session:
            rows = (
                session.execute(
                    select(SettlementFailure)
                    .where(SettlementFailure.status == STATUS_PENDING)
                    .order_by(SettlementFailure.id)
                    .limit(limit)
                )
                .scalars()
                .all()
            )
            session.expunge_all()
            return list(rows)

    def get(self, failure_id: int) -> SettlementFailure:
        with self._session_factory() as session:
            failure = session.get(SettlementFailure, failure_id)
            if failure is None:
                raise LookupError(f"settlement_failure id={failure_id} not found")
            session.expunge(failure)
            return failure

    def mark_resolved(self, failure_id: int) -> None:
        def apply(failure: SettlementFailure, now: datetime.datetime) -> None:
            failure.status = STATUS_RESOLVED
            failure.resolved_at = now

        self._update(failure_id, apply)

    def mark_discarded(self, failure_id: int) -> None:
        def apply(failure: SettlementFailure, now: datetime.datetime) -> None:
            # 이미 해결된 건을 폐기로 바꾸면 처리 이력이 틀어지므로 대기 중인 건만 폐기한다.
            if failure.status != STATUS_PENDING:
                raise ValueError(
                    f"settlement_failure id={failure.id} is not PENDING (status={failure.status})"
                )
            failure.status = STATUS_DISCARDED
            failure.resolved_at = now

        self._update(failure_id, apply)

    def mark_retry_failed(self, failure_id: int, error_message: str) -> None:
        def apply(failure: SettlementFailure, now: datetime.datetime) -> None:
            failure.retry_count += 1
            failure.error_message = _truncate(error_message)

        self._update(failure_id, apply)

    def _update(self, failure_id: int, apply) -> None:
        with self._session_factory() as session:
            failure = session.get(SettlementFailure, failure_id)
            if failure is None:
                raise LookupError(f"settlement_failure id={failure_id} not found")
            now = _now()
            apply(failure, now)
            failure.updated_at = now
            session.commit()
