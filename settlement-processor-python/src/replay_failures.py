"""정산 실패 이벤트 재처리 CLI.

수수료 정책 누락·오입력 등으로 정산하지 못한 이벤트(settlement_failure, status=PENDING)를
정책을 바로잡은 뒤 다시 정산한다.

    python -m src.replay_failures --list          # 대기 중인 실패 목록
    python -m src.replay_failures --dry-run       # 재처리 대상만 확인
    python -m src.replay_failures                 # 대기 중인 실패 전부 재처리 (기본 100건)
    python -m src.replay_failures --id 12         # 한 건만 재처리
    python -m src.replay_failures --discard 12    # 재처리하지 않을 건 폐기 처리

종료 코드: 0 = 모두 처리, 1 = 아직 실패하는 건 있음, 2 = 일시적 오류 또는 잘못된 인자
"""

from __future__ import annotations

import argparse
import json
import logging
import sys
from dataclasses import dataclass, field
from typing import TextIO

from src.consumer import apply_settlement
from src.failure_store import ERROR_PARSE, STATUS_PENDING, FailureStore

logger = logging.getLogger(__name__)

DEFAULT_LIMIT = 100


@dataclass
class ReplayReport:
    resolved: list[int] = field(default_factory=list)
    still_failing: list[int] = field(default_factory=list)
    skipped: list[int] = field(default_factory=list)
    errors: list[int] = field(default_factory=list)
    would_replay: list[int] = field(default_factory=list)

    def summary(self) -> str:
        return (
            f"resolved={len(self.resolved)} still_failing={len(self.still_failing)} "
            f"skipped={len(self.skipped)} errors={len(self.errors)} "
            f"would_replay={len(self.would_replay)}"
        )

    def exit_code(self) -> int:
        if self.errors:
            return 2
        if self.still_failing:
            return 1
        return 0


class FailureReplayer:
    def __init__(
        self,
        failure_store: FailureStore,
        settlement_engine,
        data_cleanser,
        merchant_data_service=None,
    ):
        self._store = failure_store
        self._settlement_engine = settlement_engine
        self._data_cleanser = data_cleanser
        self._merchant_data_service = merchant_data_service

    def replay_pending(self, limit: int, dry_run: bool = False) -> ReplayReport:
        report = ReplayReport()
        for failure in self._store.list_pending(limit=limit):
            if not self._replay(failure, report, dry_run):
                # 일시적 오류(DB 연결 등)면 나머지도 실패할 가능성이 높으므로 멈춘다.
                break
        return report

    def replay_one(self, failure_id: int, dry_run: bool = False) -> ReplayReport:
        failure = self._store.get(failure_id)
        if failure.status != STATUS_PENDING:
            raise ValueError(
                f"settlement_failure id={failure_id} is not PENDING (status={failure.status})"
            )
        report = ReplayReport()
        self._replay(failure, report, dry_run)
        return report

    def discard(self, failure_id: int) -> None:
        self._store.mark_discarded(failure_id)
        logger.info("Discarded settlement failure id=%s", failure_id)

    def _replay(self, failure, report: ReplayReport, dry_run: bool) -> bool:
        """한 건을 재처리한다. 계속 진행해도 되면 True, 멈춰야 하면 False."""
        if failure.error_type == ERROR_PARSE:
            report.skipped.append(failure.id)
            return True

        try:
            payload = json.loads(failure.payload)
        except json.JSONDecodeError:
            report.skipped.append(failure.id)
            return True

        if dry_run:
            report.would_replay.append(failure.id)
            return True

        try:
            # 이미 정산된 건(중복)은 None 이 돌아오며, 그것도 해결된 것으로 본다.
            apply_settlement(
                self._settlement_engine,
                self._data_cleanser,
                self._merchant_data_service,
                payload,
            )
        except ValueError as e:
            self._store.mark_retry_failed(failure.id, str(e))
            report.still_failing.append(failure.id)
            logger.warning("Replay still failing id=%s: %s", failure.id, e)
            return True
        except Exception:
            report.errors.append(failure.id)
            logger.exception("Transient error while replaying id=%s, stopping", failure.id)
            return False

        self._store.mark_resolved(failure.id)
        report.resolved.append(failure.id)
        logger.info("Replayed settlement failure id=%s ref=%s", failure.id, failure.payment_reference)
        return True


def _parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="python -m src.replay_failures",
        description="정산 실패 이벤트(settlement_failure) 재처리",
    )
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--list", action="store_true", help="대기 중인 실패 목록 출력")
    group.add_argument("--id", type=int, help="지정한 실패 한 건만 재처리")
    group.add_argument("--discard", type=int, help="지정한 실패를 폐기(DISCARDED) 처리")
    parser.add_argument("--limit", type=int, default=DEFAULT_LIMIT, help="최대 처리 건수")
    parser.add_argument("--dry-run", action="store_true", help="변경 없이 대상만 확인")
    args = parser.parse_args(argv)
    if args.limit <= 0:
        parser.error("--limit must be positive")
    return args


def run_cli(
    argv: list[str], replayer: FailureReplayer, store: FailureStore, out: TextIO
) -> int:
    try:
        args = _parse_args(argv)
    except SystemExit:
        return 2

    try:
        if args.list:
            pending = store.list_pending(limit=args.limit)
            for f in pending:
                print(
                    f"id={f.id} ref={f.payment_reference} type={f.error_type} "
                    f"retries={f.retry_count} created_at={f.created_at:%Y-%m-%d %H:%M:%S} "
                    f"error={f.error_message}",
                    file=out,
                )
            print(f"pending={len(pending)}", file=out)
            return 0

        if args.discard is not None:
            replayer.discard(args.discard)
            print(f"discarded id={args.discard}", file=out)
            return 0

        if args.id is not None:
            report = replayer.replay_one(args.id, dry_run=args.dry_run)
        else:
            report = replayer.replay_pending(limit=args.limit, dry_run=args.dry_run)
    except (LookupError, ValueError) as e:
        print(f"error: {e}", file=out)
        return 2

    print(report.summary(), file=out)
    return report.exit_code()


def main() -> None:
    from sqlalchemy import create_engine
    from sqlalchemy.orm import sessionmaker

    from config.settings import Settings
    from src.data_cleanser import DataCleanser
    from src.main import build_merchant_data_service
    from src.settlement_engine import SettlementEngine

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
    )
    settings = Settings.from_env()
    session_factory = sessionmaker(bind=create_engine(settings.db_url, pool_pre_ping=True))
    store = FailureStore(session_factory)
    replayer = FailureReplayer(
        failure_store=store,
        settlement_engine=SettlementEngine(session_factory),
        data_cleanser=DataCleanser(session_factory),
        merchant_data_service=build_merchant_data_service(settings, session_factory),
    )
    sys.exit(run_cli(sys.argv[1:], replayer, store, sys.stdout))


if __name__ == "__main__":
    main()
