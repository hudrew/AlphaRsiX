from __future__ import annotations

from dataclasses import dataclass

from alpharsix_rsi.agents.llm_factory import invoke_json_chat_sync, resolve_provider
from alpharsix_rsi.agents.prompts import load_versioned_prompt
from alpharsix_rsi.config import Settings

PROMPT_VERSION = "reflector_v1"
_VALID_LESSON_TYPES = frozenset(
    {"SUCCESS_PATTERN", "OVERFIT_TRAP", "FRICTION_FAILURE", "LOW_SAMPLE", "CODE_PITFALL"}
)


def load_reflector_prompt() -> str:
    try:
        return load_versioned_prompt(PROMPT_VERSION).content
    except FileNotFoundError:
        return "Summarize trial outcome into a structured evolution lesson."


@dataclass(frozen=True)
class ReflectedLesson:
    lesson_type: str
    summary_text: str
    actionable_rule: str
    token_usage: int
    llm_used: bool = False


def reflect_trial_outcome(
    *,
    target_slot: str,
    final_verdict: str,
    reject_code: str | None,
    reject_detail: str | None,
    proposed_change: str,
    settings: Settings | None = None,
    provider: str | None = None,
    role_models: dict[str, str] | None = None,
) -> ReflectedLesson:
    """Reflector node supporting remote LLM summarization (when configured) with deterministic fallback."""
    prompt_text = load_reflector_prompt()
    verdict = final_verdict.upper()
    code = (reject_code or "").upper()

    if settings is not None:
        target = resolve_provider(
            settings,
            override_provider=provider,
            role="reflector",
            role_models=role_models,
        )
        if target.is_remote:
            res = invoke_json_chat_sync(
                target=target,
                system_prompt=prompt_text,
                user_payload={
                    "target_slot": target_slot,
                    "final_verdict": verdict,
                    "reject_code": code,
                    "reject_detail": reject_detail or "",
                    "proposed_change": proposed_change,
                    "output_keys": ["lesson_type", "summary_text", "actionable_rule"],
                },
                timeout_sec=settings.rsi_request_timeout_sec,
                temperature=0.1,
            )
            if res is not None:
                lt = str(res.parsed.get("lesson_type", "")).upper()
                st = str(res.parsed.get("summary_text", "")).strip()
                ar = str(res.parsed.get("actionable_rule", "")).strip()
                if lt in _VALID_LESSON_TYPES and st and ar:
                    return ReflectedLesson(
                        lesson_type=lt,
                        summary_text=st[:400],
                        actionable_rule=ar[:400],
                        token_usage=res.token_usage,
                        llm_used=True,
                    )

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
        llm_used=False,
    )
