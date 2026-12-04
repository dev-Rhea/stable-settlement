import datetime

from src.analysis_store import STATUS_ANALYZED, STATUS_FAILED, AnalysisStore
from src.models import ReconciliationAnalysis


def _mismatches():
    return [
        {"paymentReference": "PAY-1", "status": "EXTERNAL_ONLY"},
        {"paymentReference": "PAY-2", "status": "EXTERNAL_ONLY"},
        {"paymentReference": "PAY-3", "status": "INTERNAL_ONLY"},
        {"paymentReference": "PAY-4", "status": "AMOUNT_MISMATCH"},
    ]


class TestAnalysisStore:
    def test_save_success_records_counts_text_and_model(self, session_factory):
        store = AnalysisStore(session_factory)

        analysis_id = store.save_success("2026-12-01", _mismatches(), "root cause: lost callbacks", "claude-x")

        with session_factory() as s:
            row = s.get(ReconciliationAnalysis, analysis_id)
            assert row.reconciliation_date == datetime.date(2026, 12, 1)
            assert row.status == STATUS_ANALYZED
            assert row.total_count == 4
            assert row.external_only_count == 2
            assert row.internal_only_count == 1
            assert row.amount_mismatch_count == 1
            assert row.analysis_text == "root cause: lost callbacks"
            assert row.model == "claude-x"
            assert row.error_message is None
            assert row.created_at is not None

    def test_save_failure_records_error_without_text(self, session_factory):
        store = AnalysisStore(session_factory)

        analysis_id = store.save_failure("2026-12-01", _mismatches(), "E" * 5000, "claude-x")

        with session_factory() as s:
            row = s.get(ReconciliationAnalysis, analysis_id)
            assert row.status == STATUS_FAILED
            assert row.analysis_text is None
            assert len(row.error_message) == 2000
            assert row.total_count == 4

    def test_unknown_status_counts_only_in_total(self, session_factory):
        store = AnalysisStore(session_factory)

        analysis_id = store.save_success("2026-12-01", [{"status": "WEIRD"}], "ok", "claude-x")

        with session_factory() as s:
            row = s.get(ReconciliationAnalysis, analysis_id)
            assert row.total_count == 1
            assert row.external_only_count == 0
            assert row.internal_only_count == 0
            assert row.amount_mismatch_count == 0
