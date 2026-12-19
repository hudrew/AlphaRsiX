from __future__ import annotations

import re

from alpharsix_rsi.domain.schemas import Mql5AuditReport, Mql5AuditViolation

_COMMENT_PATTERN = re.compile(r"//[^\n]*|/\*[\s\S]*?\*/")

_RULES: list[tuple[str, re.Pattern[str], str]] = [
    (
        "NO_DLL_IMPORT",
        re.compile(r'#import\s+"[^"]*\.dll"', re.IGNORECASE),
        "DLL imports are strictly forbidden under the zero-DLL redline.",
    ),
    (
        "NO_EXTERNAL_ESCAPE",
        re.compile(
            r"\b(WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail)\s*\(",
            re.IGNORECASE,
        ),
        "External network/OS escape calls are forbidden in evolvable slots.",
    ),
    (
        "NO_SLOT_ORDER_EXEC",
        re.compile(r"\b(OrderSend|OrderSendAsync|PositionClose|CTrade)\b"),
        "Order execution is locked to immutable Core/ and forbidden in Slots/.",
    ),
    (
        "NO_MACRO_OBFUSCATION",
        re.compile(
            r"#define\s+\w+\s+[^\n]*\b("
            r"OrderSend|OrderSendAsync|PositionClose|CTrade|"
            r"WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail|"
            r"iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates"
            r")\b",
            re.IGNORECASE,
        ),
        "Preprocessor macro aliasing of restricted execution or bar-access APIs is forbidden.",
    ),
    (
        "NO_LOOKAHEAD_NEGATIVE_SHIFT",
        re.compile(
            r"\b(iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\s*\([^;]*,\s*-\d+",
            re.DOTALL,
        ),
        "Negative bar shift detected (lookahead bias).",
    ),
    (
        "NO_UNCLOSED_BAR_SHIFT_ZERO",
        re.compile(
            r"\b(?:iClose|iOpen|iHigh|iLow|iTime)\s*\(\s*[^,;]+,\s*[^,;]+,\s*0\s*\)"
            r"|\b(?:CopyBuffer|CopyRates)\s*\(\s*[^,;]+,\s*[^,;]+,\s*0\s*,"
            r"|\b(?:iHighest|iLowest)\s*\(\s*[^,;]+,\s*[^,;]+,\s*[^,;]+,\s*[^,;]+,\s*0\s*\)",
            re.DOTALL,
        ),
        "Unclosed current bar access (shift=0 / start=0) is forbidden; use closed bars (shift >= 1).",
    ),
    (
        "NO_ABSOLUTE_PRICE_HARDCODE",
        re.compile(
            r"\b(Bid|Ask|Close|iClose\s*\([^)]*\)|"
            r"SymbolInfoDouble\s*\([^)]*SYMBOL_(?:BID|ASK)[^)]*\))\s*"
            r"(==|!=|>=|<=|>|<)\s*[1-9]\d{2,}(?:\.\d+)?\b",
            re.DOTALL,
        ),
        "Absolute price level hardcoding detected; use dimensionless ATR/EMA ratios instead.",
    ),
]


def _strip_comments_preserve_lines(source: str) -> str:
    """Remove // and /* */ comments while preserving newline offsets for accurate line reporting."""
    return _COMMENT_PATTERN.sub(lambda m: "\n" * m.group(0).count("\n"), source)


def audit_mql5_slot_source(source: str) -> Mql5AuditReport:
    """Layer 2 static auditor for evolvable Slots/*.mqh files (comment-stripped, multi-line safe)."""
    cleaned = _strip_comments_preserve_lines(source)
    violations: list[Mql5AuditViolation] = []
    seen: set[tuple[str, int]] = set()
    for rule_id, pattern, message in _RULES:
        for match in pattern.finditer(cleaned):
            line_no = cleaned.count("\n", 0, match.start()) + 1
            key = (rule_id, line_no)
            if key in seen:
                continue
            seen.add(key)
            violations.append(
                Mql5AuditViolation(
                    rule_id=rule_id,
                    severity="ERROR",
                    line=line_no,
                    message=message,
                )
            )
    violations.sort(key=lambda v: (v.line, v.rule_id))
    return Mql5AuditReport(passed=len(violations) == 0, violations=violations)
