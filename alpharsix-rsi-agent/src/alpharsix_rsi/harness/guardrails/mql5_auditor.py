from __future__ import annotations

import re

from alpharsix_rsi.domain.schemas import Mql5AuditReport, Mql5AuditViolation

_RULES: list[tuple[str, re.Pattern[str], str]] = [
    (
        "NO_DLL_IMPORT",
        re.compile(r"#import\s+\"[^\"]*\.dll\"", re.IGNORECASE),
        "DLL imports are strictly forbidden under the zero-DLL redline.",
    ),
    (
        "NO_EXTERNAL_ESCAPE",
        re.compile(r"\b(WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail)\s*\(", re.IGNORECASE),
        "External network/OS escape calls are forbidden in evolvable slots.",
    ),
    (
        "NO_SLOT_ORDER_EXEC",
        re.compile(r"\b(OrderSend|OrderSendAsync|PositionClose|CTrade)\b"),
        "Order execution is locked to immutable Core/ and forbidden in Slots/.",
    ),
    (
        "NO_LOOKAHEAD_NEGATIVE_SHIFT",
        re.compile(r"\b(iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\s*\([^;]*,\s*-\d+"),
        "Negative bar shift detected (lookahead bias).",
    ),
    (
        "NO_ABSOLUTE_PRICE_HARDCODE",
        re.compile(
            r"\b(Bid|Ask|Close|iClose|SymbolInfoDouble\s*\([^)]*SYMBOL_(BID|ASK)[^)]*\))\s*"
            r"(==|!=|>=|<=|>|<)\s*[1-9]\d{2,}(?:\.\d+)?\b"
        ),
        "Absolute price level hardcoding detected; use dimensionless ATR/EMA ratios instead.",
    ),
]


def audit_mql5_slot_source(source: str) -> Mql5AuditReport:
    """Layer 2 static auditor for evolvable Slots/*.mqh files."""
    violations: list[Mql5AuditViolation] = []
    for idx, line in enumerate(source.splitlines(), start=1):
        stripped = line.strip()
        if stripped.startswith("//"):
            continue
        for rule_id, pattern, message in _RULES:
            if pattern.search(line):
                violations.append(
                    Mql5AuditViolation(
                        rule_id=rule_id,
                        severity="ERROR",
                        line=idx,
                        message=message,
                    )
                )
    return Mql5AuditReport(passed=len(violations) == 0, violations=violations)
