from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

_PROMPT_PATH = Path(__file__).resolve().parent.parent / "prompts" / "reflector_v1.md"


def load_reflector_prompt() -> str:
    if _PROMPT_PATH.is_file():
        return _PROMPT_PATH.read_text(encoding="utf-8").strip()
    return "Summarize trial outcome into a structured evolution lesson."


@dataclass(frozen=True)
class ReflectedLesson:
    lesson_type: str
    summary_text: str
    actionable_rule: str
    token_usage: int


def reflect_trial_outcome(
    *,
    target_slot: str,
    final_verdict: str,
    reject_code: str | None,
    reject_detail: str | None,
    proposed_change: str,
) -> ReflectedLesson:
    """Reflector node grounded in reflector_v1.md producing structured evolution lessons."""
    prompt_text = load_reflector_prompt()
    verdict = final_verdict.upper()
    code = (reject_code or "").upper()
    if verdict == "PASSED":
        lesson_type = "SUCCESS_PATTERN"
        rule = f"Preserve validated {target_slot} structure and explore local plateau neighborhood."
    elif verdict in ("FAILED_COMPILE", "REJECTED_GUARDRAIL"):
        lesson_type = "CODE_PITFALL"
        rule = f"Avoid {code or verdict} in {target_slot}: {reject_detail or proposed_change}"
    elif code == "GATE_STRESS_COST":
        lesson_type = "FRICTION_FAILURE"
        rule = "Increase spread/volatility filter selectivity to survive 1.5x slippage stress."
    elif code == "GATE_MIN_TRADES":
        lesson_type = "LOW_SAMPLE"
        rule = "Relax over-restrictive filters so OOS sample size exceeds min_oos_trades."
    else:
        lesson_type = "OVERFIT_TRAP"
        rule = f"Avoid repeating {code or verdict} pattern: {proposed_change}"

    summary = f"[{target_slot}/{verdict}] {reject_detail or proposed_change}"
    est_tokens = max(0, int((len(prompt_text) + len(summary) + len(rule)) / 4))
    return ReflectedLesson(
        lesson_type=lesson_type,
        summary_text=summary[:400],
        actionable_rule=rule[:400],
        token_usage=est_tokens,
    )
