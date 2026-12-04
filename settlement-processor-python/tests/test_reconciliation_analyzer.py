from unittest.mock import MagicMock, patch

import pytest

from src.reconciliation_analyzer import ReconciliationAnalyzer


def _make_mismatch(ref: str, status: str, internal=None, external=None, currency="USDT"):
    return {
        "paymentReference": ref,
        "reconciliationDate": "2026-12-01",
        "status": status,
        "internalAmount": internal,
        "externalAmount": external,
        "currency": currency,
    }


def _make_analyzer():
    return ReconciliationAnalyzer(api_key="test-key")


class TestReconciliationAnalyzerPrompt:
    def test_prompt_includes_date_and_total_count(self):
        analyzer = _make_analyzer()
        mismatches = [
            _make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00"),
            _make_mismatch("PAY-002", "INTERNAL_ONLY", internal="200.00"),
        ]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        assert "2026-12-01" in prompt
        assert "Total mismatches: 2" in prompt

    def test_prompt_counts_each_status_type(self):
        analyzer = _make_analyzer()
        mismatches = [
            _make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00"),
            _make_mismatch("PAY-002", "EXTERNAL_ONLY", external="200.00"),
            _make_mismatch("PAY-003", "INTERNAL_ONLY", internal="50.00"),
            _make_mismatch("PAY-004", "AMOUNT_MISMATCH", internal="100.00", external="99.00"),
        ]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        assert "EXTERNAL_ONLY: 2" in prompt
        assert "INTERNAL_ONLY: 1" in prompt
        assert "AMOUNT_MISMATCH: 1" in prompt

    def test_prompt_includes_example_references(self):
        analyzer = _make_analyzer()
        mismatches = [
            _make_mismatch("PAY-XYZ", "EXTERNAL_ONLY", external="500.00"),
        ]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        assert "PAY-XYZ" in prompt

    def test_prompt_caps_examples_at_three(self):
        analyzer = _make_analyzer()
        mismatches = [
            _make_mismatch(f"PAY-{i:03d}", "EXTERNAL_ONLY", external="100.00")
            for i in range(10)
        ]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        # Only first 3 should appear as examples; PAY-003 onward should not
        assert "PAY-000" in prompt
        assert "PAY-001" in prompt
        assert "PAY-002" in prompt
        assert "PAY-003" not in prompt

    def test_prompt_omits_section_when_no_mismatches_of_that_type(self):
        analyzer = _make_analyzer()
        mismatches = [_make_mismatch("PAY-001", "INTERNAL_ONLY", internal="100.00")]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        assert "INTERNAL_ONLY examples" in prompt
        assert "EXTERNAL_ONLY examples" not in prompt
        assert "AMOUNT_MISMATCH examples" not in prompt

    def test_prompt_includes_action_request(self):
        analyzer = _make_analyzer()
        mismatches = [_make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00")]
        prompt = analyzer._build_prompt("2026-12-01", mismatches)

        assert "root cause" in prompt.lower()
        assert "severity" in prompt.lower()
        assert "recommended" in prompt.lower()


class TestReconciliationAnalyzerApiCall:
    def test_analyze_calls_claude_and_returns_text(self):
        analyzer = _make_analyzer()
        mismatches = [_make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00")]

        mock_response = MagicMock()
        mock_response.content = [MagicMock(text="Root cause: PG callback lost. Severity: High.")]

        with patch("anthropic.Anthropic") as MockClient:
            MockClient.return_value.messages.create.return_value = mock_response
            result = analyzer.analyze("2026-12-01", mismatches)

        assert result == "Root cause: PG callback lost. Severity: High."
        MockClient.return_value.messages.create.assert_called_once()

    def test_analyze_passes_correct_model_and_max_tokens(self):
        analyzer = _make_analyzer()
        mismatches = [_make_mismatch("PAY-001", "INTERNAL_ONLY", internal="50.00")]

        mock_response = MagicMock()
        mock_response.content = [MagicMock(text="analysis")]

        with patch("anthropic.Anthropic") as MockClient:
            MockClient.return_value.messages.create.return_value = mock_response
            analyzer.analyze("2026-12-01", mismatches)

        call_kwargs = MockClient.return_value.messages.create.call_args.kwargs
        assert call_kwargs["model"] == "claude-haiku-4-5-20251001"
        assert call_kwargs["max_tokens"] == 512

    def test_analyze_propagates_api_error(self):
        analyzer = _make_analyzer()
        mismatches = [_make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00")]

        with patch("anthropic.Anthropic") as MockClient:
            MockClient.return_value.messages.create.side_effect = RuntimeError("API error")
            with pytest.raises(RuntimeError, match="API error"):
                analyzer.analyze("2026-12-01", mismatches)

    def test_analyze_uses_provided_api_key(self):
        analyzer = ReconciliationAnalyzer(api_key="sk-ant-secret")
        mismatches = [_make_mismatch("PAY-001", "EXTERNAL_ONLY", external="100.00")]

        mock_response = MagicMock()
        mock_response.content = [MagicMock(text="ok")]

        with patch("anthropic.Anthropic") as MockClient:
            MockClient.return_value.messages.create.return_value = mock_response
            analyzer.analyze("2026-12-01", mismatches)

        MockClient.assert_called_once()
        assert MockClient.call_args.kwargs["api_key"] == "sk-ant-secret"

class TestReconciliationAnalyzerModel:
    def test_exposes_model_name_for_persistence(self):
        assert ReconciliationAnalyzer(api_key="k", model="claude-test").model == "claude-test"

    def test_client_uses_bounded_timeout(self):
        """기본 600초·재시도 2회면 컨슈머 스레드가 오래 묶인다."""
        mock_anthropic = MagicMock()
        mock_anthropic.return_value.messages.create.return_value.content = [MagicMock(text="ok")]
        with patch("anthropic.Anthropic", mock_anthropic):
            ReconciliationAnalyzer(api_key="k").analyze("2026-12-01", [])

        kwargs = mock_anthropic.call_args.kwargs
        assert kwargs["timeout"] <= 60
        assert kwargs["max_retries"] <= 1
