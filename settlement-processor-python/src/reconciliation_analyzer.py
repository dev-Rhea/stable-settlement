from __future__ import annotations

import logging
from collections import Counter, defaultdict
from decimal import Decimal, InvalidOperation
from typing import Callable

logger = logging.getLogger(__name__)

_MODEL = "claude-haiku-4-5-20251001"
_MAX_TOKENS = 512
# SDK 기본값(600초, 재시도 2회)이면 분석 컨슈머 스레드가 오래 묶인다.
_TIMEOUT_SECONDS = 60.0
_MAX_RETRIES = 1


class ReconciliationAnalyzer:
    """대사 불일치 배치를 Claude API로 분석해 자연어 인사이트를 반환한다."""

    def __init__(self, api_key: str, model: str = _MODEL):
        self._api_key = api_key
        self._model = model

    @property
    def model(self) -> str:
        return self._model

    def analyze(self, reconciliation_date: str, mismatches: list[dict]) -> str:
        from anthropic import Anthropic

        client = Anthropic(api_key=self._api_key, timeout=_TIMEOUT_SECONDS, max_retries=_MAX_RETRIES)
        prompt = self._build_prompt(reconciliation_date, mismatches)
        response = client.messages.create(
            model=self._model,
            max_tokens=_MAX_TOKENS,
            messages=[{"role": "user", "content": prompt}],
        )
        return response.content[0].text

    def _build_prompt(self, reconciliation_date: str, mismatches: list[dict]) -> str:
        counts = Counter(m.get("status", "UNKNOWN") for m in mismatches)
        external_only = [m for m in mismatches if m.get("status") == "EXTERNAL_ONLY"]
        internal_only = [m for m in mismatches if m.get("status") == "INTERNAL_ONLY"]
        amount_mismatch = [m for m in mismatches if m.get("status") == "AMOUNT_MISMATCH"]

        lines = [
            "You are an operational analyst for a stablecoin payment settlement system.",
            f"Reconciliation mismatches detected for {reconciliation_date}:",
            "",
            "Summary (all counts and amounts below are precomputed; use them as-is"
            " and do not recalculate):",
            f"  Total mismatches: {len(mismatches)}",
            f"  EXTERNAL_ONLY: {counts.get('EXTERNAL_ONLY', 0)}"
            " (PG has a record but internal system does not — most critical)",
            f"  INTERNAL_ONLY: {counts.get('INTERNAL_ONLY', 0)}"
            " (internal system has a record but PG does not)",
            f"  AMOUNT_MISMATCH: {counts.get('AMOUNT_MISMATCH', 0)}"
            " (both records exist but amounts differ)",
        ]
        lines += _amount_total_lines(external_only, internal_only, amount_mismatch)
        lines.append("")

        if external_only:
            lines.append("EXTERNAL_ONLY examples (up to 3):")
            for m in external_only[:3]:
                lines.append(
                    f"  ref={m.get('paymentReference')} "
                    f"externalAmount={m.get('externalAmount')} {m.get('currency', '')}"
                )
            lines.append("")

        if internal_only:
            lines.append("INTERNAL_ONLY examples (up to 3):")
            for m in internal_only[:3]:
                lines.append(
                    f"  ref={m.get('paymentReference')} "
                    f"internalAmount={m.get('internalAmount')} {m.get('currency', '')}"
                )
            lines.append("")

        if amount_mismatch:
            lines.append("AMOUNT_MISMATCH examples (up to 3):")
            for m in amount_mismatch[:3]:
                lines.append(
                    f"  ref={m.get('paymentReference')} "
                    f"internal={m.get('internalAmount')} "
                    f"external={m.get('externalAmount')} {m.get('currency', '')}"
                )
            lines.append("")

        lines += [
            "Please provide a concise analysis (max 200 words) covering:",
            "1. Most likely root cause(s) for each mismatch type present",
            "2. Severity assessment (Critical / High / Medium / Low)",
            "3. Recommended immediate actions for the operations team",
        ]

        return "\n".join(lines)


def _amount_total_lines(
    external_only: list[dict], internal_only: list[dict], amount_mismatch: list[dict]
) -> list[str]:
    """LLM 은 금액 합계를 자주 틀린다. 전체 불일치(예시 3건이 아닌)의 합계를 코드로 계산해 넘긴다."""
    specs: list[tuple[str, list[dict], Callable[[dict], Decimal | None]]] = [
        ("EXTERNAL_ONLY external amount total", external_only,
         lambda m: _to_decimal(m.get("externalAmount"))),
        ("INTERNAL_ONLY internal amount total", internal_only,
         lambda m: _to_decimal(m.get("internalAmount"))),
        ("AMOUNT_MISMATCH absolute difference total", amount_mismatch, _absolute_difference),
    ]
    return [f"  {label}: {_format_totals(items, amount_of)}" for label, items, amount_of in specs if items]


def _format_totals(items: list[dict], amount_of: Callable[[dict], Decimal | None]) -> str:
    totals: dict[str, Decimal] = defaultdict(Decimal)
    invalid = 0
    for m in items:
        amount = amount_of(m)
        if amount is None:
            invalid += 1
            continue
        totals[m.get("currency") or "UNKNOWN"] += amount
    text = ", ".join(
        f"{total.quantize(Decimal('0.01'))} {currency}" for currency, total in sorted(totals.items())
    ) or "n/a"
    if invalid:
        text += f" ({invalid} without a valid amount)"
    return text


def _absolute_difference(m: dict) -> Decimal | None:
    internal = _to_decimal(m.get("internalAmount"))
    external = _to_decimal(m.get("externalAmount"))
    if internal is None or external is None:
        return None
    return abs(internal - external)


def _to_decimal(value) -> Decimal | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        amount = Decimal(str(value))
    except InvalidOperation:
        return None
    return amount if amount.is_finite() else None
