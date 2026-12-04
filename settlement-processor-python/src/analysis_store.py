"""대사 불일치 LLM 분석 결과 저장소 (reconciliation_analysis)."""

from __future__ import annotations

import datetime
from collections import Counter

from src.models import ReconciliationAnalysis

STATUS_ANALYZED = "ANALYZED"
STATUS_FAILED = "FAILED"

_MAX_ERROR_LENGTH = 2000


class AnalysisStore:
    def __init__(self, session_factory):
        self._session_factory = session_factory

    def save_success(
        self, reconciliation_date: str, mismatches: list[dict], analysis: str, model: str
    ) -> int:
        return self._save(reconciliation_date, mismatches, STATUS_ANALYZED, model, analysis=analysis)

    def save_failure(
        self, reconciliation_date: str, mismatches: list[dict], error: str, model: str
    ) -> int:
        return self._save(
            reconciliation_date, mismatches, STATUS_FAILED, model, error=error[:_MAX_ERROR_LENGTH]
        )

    def _save(
        self,
        reconciliation_date: str,
        mismatches: list[dict],
        status: str,
        model: str,
        analysis: str | None = None,
        error: str | None = None,
    ) -> int:
        counts = Counter(m.get("status") for m in mismatches)
        row = ReconciliationAnalysis(
            reconciliation_date=datetime.date.fromisoformat(reconciliation_date),
            status=status,
            total_count=len(mismatches),
            external_only_count=counts.get("EXTERNAL_ONLY", 0),
            internal_only_count=counts.get("INTERNAL_ONLY", 0),
            amount_mismatch_count=counts.get("AMOUNT_MISMATCH", 0),
            analysis_text=analysis,
            error_message=error,
            model=model,
            created_at=datetime.datetime.now(datetime.timezone.utc).replace(tzinfo=None),
        )
        with self._session_factory() as session:
            session.add(row)
            session.commit()
            return row.id
