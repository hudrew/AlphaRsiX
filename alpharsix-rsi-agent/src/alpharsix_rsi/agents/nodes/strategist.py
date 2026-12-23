from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Literal

from alpharsix_rsi.domain.schemas import (
    HypothesisSpec,
    L2DslRenderRequest,
    L2DslRule,
    L3ExitCondition,
    L3ExitRule,
    L3SlotRenderRequest,
)

_PROMPT_PATH = Path(__file__).resolve().parent.parent / "prompts" / "strategist_v1.md"


def load_strategist_prompt() -> str:
    if _PROMPT_PATH.is_file():
        return _PROMPT_PATH.read_text(encoding="utf-8").strip()
    return "Propose one bounded, falsifiable, dimensionless strategy hypothesis."


@dataclass(frozen=True)
class StrategistOutput:
    hypothesis: HypothesisSpec
    l2_dsl: L2DslRenderRequest | None
    l3_exit: L3SlotRenderRequest | None
    token_usage: int
    trace_sha256: str


def propose_strategy_hypothesis(
    *,
    symbol: str,
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"],
    generation: int,
    feedback: str | None = None,
    seed_diagnosis: dict[str, Any] | None = None,
    past_trials: list[dict[str, Any]] | None = None,
    failed_lessons: list[dict[str, str]] | None = None,
    l2_dsl_context: dict[str, Any] | None = None,
    l3_slot_context: dict[str, Any] | None = None,
    explicit_hypothesis: HypothesisSpec | None = None,
    explicit_l2_dsl: L2DslRenderRequest | None = None,
    explicit_l3_exit: L3SlotRenderRequest | None = None,
) -> StrategistOutput:
    """Strategist node grounded in strategist_v1.md, seed diagnosis, past_trials, and L1/L2/L3 slot contexts."""
    prompt_text = load_strategist_prompt()
    seed_hyps = (seed_diagnosis or {}).get("hypotheses")
    first_seed = seed_hyps[0] if isinstance(seed_hyps, list) and seed_hyps and isinstance(seed_hyps[0], dict) else {}
    past_count = len(past_trials or [])
    lesson_count = len(failed_lessons or [])

    if explicit_hypothesis is not None:
        hyp = explicit_hypothesis
    else:
        title_base = str(first_seed.get("title") or f"{symbol} Gen {generation} {evolution_level} refinement")
        evidence = str(
            first_seed.get("evidence_summary")
            or f"Observed {past_count} historical trials and {lesson_count} failed lessons on {symbol}."
        )
        proposed_change = (
            feedback
            or str(first_seed.get("proposed_change") or "")
            or f"Apply dimensionless {evolution_level} adjustment for generation {generation} (variant {generation % 5 + 1})."
        )
        hyp = HypothesisSpec(
            title=f"{title_base} [G{generation}]"[:120],
            target_slot=evolution_level,
            rationale=str(
                first_seed.get("rationale")
                or f"Bounded dimensionless {evolution_level} optimization avoiding {lesson_count} known traps."
            ),
            evidence_summary=evidence,
            proposed_change=proposed_change,
            falsification_criteria=str(
                first_seed.get("falsification_criteria")
                or "WFA OOS expectancy > 0, profitable folds >= 60%, stress PF >= 1.15, plateau retention >= 70%."
            ),
        )

    l2_req = explicit_l2_dsl
    if evolution_level == "L2_DSL" and l2_req is None:
        ctx = l2_dsl_context or {}
        blocked_sessions = list(ctx.get("blocked_sessions") or ["ROLLOVER"])
        spread_thr = round(0.32 - ((generation % 4) * 0.03), 3)
        l2_req = L2DslRenderRequest(
            blocked_sessions=[str(s) for s in blocked_sessions],
            allowed_regimes=[str(r) for r in (ctx.get("allowed_regimes") or [])],
            event_cooldown_before_min=int(ctx.get("event_cooldown_before_min", 15)),
            event_cooldown_after_min=int(ctx.get("event_cooldown_after_min", 15)),
            rules=[
                L2DslRule(feature="spread_atr_ratio", op=">", threshold=spread_thr, action="BLOCK"),
            ],
        )

    l3_req = explicit_l3_exit
    if evolution_level == "L3_SLOT_CODE" and l3_req is None:
        ctx = l3_slot_context or {}
        trail_r = round(1.10 + ((generation % 4) * 0.15), 2)
        max_hold = int(ctx.get("max_hold_duration_sec", 2400))
        l3_req = L3SlotRenderRequest(
            rules=[
                L3ExitRule(
                    combinator="ALL",
                    conditions=[
                        L3ExitCondition(feature="unrealized_r", op=">=", threshold=trail_r),
                    ],
                    action="ALPHA_EXIT_TRAIL_BE",
                    comment=f"Gen {generation} dimensionless trail-to-BE rule",
                ),
                L3ExitRule(
                    combinator="ALL",
                    conditions=[
                        L3ExitCondition(feature="hold_duration_sec", op=">=", threshold=float(max_hold)),
                        L3ExitCondition(feature="unrealized_r", op="<", threshold=0.40),
                    ],
                    action="ALPHA_EXIT_CLOSE_NOW",
                    comment=f"Gen {generation} stale position exit",
                ),
            ]
        )

    trace_payload = {
        "prompt_sha256": hashlib.sha256(prompt_text.encode("utf-8")).hexdigest()[:16],
        "symbol": symbol,
        "evolution_level": evolution_level,
        "generation": generation,
        "hypothesis": hyp.model_dump(),
        "past_trials_count": past_count,
    }
    raw_trace = json.dumps(trace_payload, sort_keys=True, ensure_ascii=False)
    trace_sha = hashlib.sha256(raw_trace.encode("utf-8")).hexdigest()
    # Conservative deterministic token accounting when operating without external LLM billable calls
    est_tokens = max(0, int((len(prompt_text) + len(raw_trace)) / 4))
    return StrategistOutput(
        hypothesis=hyp,
        l2_dsl=l2_req,
        l3_exit=l3_req,
        token_usage=est_tokens,
        trace_sha256=trace_sha,
    )
