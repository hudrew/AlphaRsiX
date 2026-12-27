from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from typing import Any, Literal

from alpharsix_rsi.agents.llm_factory import invoke_json_chat_sync, resolve_provider
from alpharsix_rsi.agents.prompts import load_versioned_prompt
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    HypothesisSpec,
    L2DslRenderRequest,
    L2DslRule,
    L3ExitCondition,
    L3ExitRule,
    L3SlotRenderRequest,
)

PROMPT_VERSION = "strategist_v1"


def load_strategist_prompt() -> str:
    try:
        return load_versioned_prompt(PROMPT_VERSION).content
    except FileNotFoundError:
        return "Propose one bounded, falsifiable, dimensionless strategy hypothesis."


@dataclass(frozen=True)
class StrategistOutput:
    hypothesis: HypothesisSpec
    l2_dsl: L2DslRenderRequest | None
    l3_exit: L3SlotRenderRequest | None
    token_usage: int
    trace_sha256: str
    llm_used: bool = False
    provider: str = "mock"
    model: str = "deterministic-strategist-v1"


def _try_llm_strategist(
    *,
    settings: Settings | None,
    override_provider: str | None,
    role_models: dict[str, str] | None,
    system_prompt: str,
    user_payload: dict[str, Any],
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"],
) -> tuple[HypothesisSpec | None, L2DslRenderRequest | None, L3SlotRenderRequest | None, int, str, str]:
    if settings is None:
        return None, None, None, 0, "mock", "deterministic-strategist-v1"
    target = resolve_provider(
        settings,
        override_provider=override_provider,
        role="strategist",
        role_models=role_models,
    )
    if not target.is_remote:
        return None, None, None, 0, target.provider, target.model

    res = invoke_json_chat_sync(
        target=target,
        system_prompt=system_prompt,
        user_payload=user_payload,
        timeout_sec=settings.rsi_request_timeout_sec,
        temperature=0.2,
    )
    if res is None:
        return None, None, None, 0, f"{target.provider}:fallback", "deterministic-strategist-v1"

    parsed = res.parsed
    hyp: HypothesisSpec | None = None
    l2_req: L2DslRenderRequest | None = None
    l3_req: L3SlotRenderRequest | None = None
    try:
        raw_hyp = parsed.get("hypothesis", parsed)
        if isinstance(raw_hyp, dict):
            raw_hyp_copy = dict(raw_hyp)
            raw_hyp_copy["target_slot"] = evolution_level
            hyp = HypothesisSpec.model_validate(raw_hyp_copy)
        if evolution_level == "L2_DSL" and isinstance(parsed.get("l2_dsl"), dict):
            l2_req = L2DslRenderRequest.model_validate(parsed["l2_dsl"])
        if evolution_level == "L3_SLOT_CODE" and isinstance(parsed.get("l3_exit"), dict):
            l3_req = L3SlotRenderRequest.model_validate(parsed["l3_exit"])
    except Exception:  # noqa: BLE001
        return None, None, None, res.token_usage, f"{target.provider}:fallback", "deterministic-strategist-v1"

    return hyp, l2_req, l3_req, res.token_usage, res.provider, res.model


def propose_strategy_hypothesis(
    *,
    symbol: str,
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"],
    generation: int,
    feedback: str | None = None,
    compile_error_feedback: str | None = None,
    compile_retry_count: int = 0,
    seed_diagnosis: dict[str, Any] | None = None,
    past_trials: list[dict[str, Any]] | None = None,
    failed_lessons: list[dict[str, str]] | None = None,
    l2_dsl_context: dict[str, Any] | None = None,
    l3_slot_context: dict[str, Any] | None = None,
    explicit_hypothesis: HypothesisSpec | None = None,
    explicit_l2_dsl: L2DslRenderRequest | None = None,
    explicit_l3_exit: L3SlotRenderRequest | None = None,
    settings: Settings | None = None,
    provider: str | None = None,
    role_models: dict[str, str] | None = None,
) -> StrategistOutput:
    """Strategist node supporting remote LLM reasoning (when configured) with deterministic fallback."""
    prompt_text = load_strategist_prompt()
    seed_hyps = (seed_diagnosis or {}).get("hypotheses")
    first_seed = seed_hyps[0] if isinstance(seed_hyps, list) and seed_hyps and isinstance(seed_hyps[0], dict) else {}
    past_count = len(past_trials or [])
    lesson_count = len(failed_lessons or [])
    effective_feedback = (
        f"[MT5 Compile Self-Heal #{compile_retry_count + 1}] {compile_error_feedback.strip()}"
        if compile_error_feedback and compile_error_feedback.strip()
        else feedback
    )

    llm_hyp: HypothesisSpec | None = None
    llm_l2: L2DslRenderRequest | None = None
    llm_l3: L3SlotRenderRequest | None = None
    llm_tokens = 0
    used_provider = "mock"
    used_model = "deterministic-strategist-v1"
    llm_used = False

    if explicit_hypothesis is None and settings is not None:
        user_ctx: dict[str, Any] = {
            "symbol": symbol,
            "evolution_level": evolution_level,
            "generation": generation,
            "feedback": effective_feedback,
            "compile_retry_count": compile_retry_count,
            "seed_diagnosis": seed_diagnosis,
            "past_trials_tail": (past_trials or [])[:10],
            "failed_lessons_tail": (failed_lessons or [])[:10],
            "l2_dsl_context": l2_dsl_context,
            "l3_slot_context": l3_slot_context,
            "output_schema_hint": {
                "hypothesis": [
                    "title",
                    "target_slot",
                    "rationale",
                    "evidence_summary",
                    "proposed_change",
                    "falsification_criteria",
                ],
                "optional_slot_payload": "l2_dsl" if evolution_level == "L2_DSL" else ("l3_exit" if evolution_level == "L3_SLOT_CODE" else None),
            },
        }
        llm_hyp, llm_l2, llm_l3, llm_tokens, used_provider, used_model = _try_llm_strategist(
            settings=settings,
            override_provider=provider,
            role_models=role_models,
            system_prompt=prompt_text,
            user_payload=user_ctx,
            evolution_level=evolution_level,
        )
        llm_used = llm_hyp is not None

    if explicit_hypothesis is not None:
        hyp = explicit_hypothesis
    elif llm_hyp is not None:
        hyp = llm_hyp
    else:
        title_base = (
            f"{symbol} Compile Self-Heal #{compile_retry_count + 1}"
            if compile_error_feedback and compile_error_feedback.strip()
            else str(first_seed.get("title") or f"{symbol} Gen {generation} {evolution_level} refinement")
        )
        evidence = str(
            first_seed.get("evidence_summary")
            or f"Observed {past_count} historical trials and {lesson_count} failed lessons on {symbol}."
        )
        proposed_change = (
            effective_feedback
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

    l2_req = explicit_l2_dsl or llm_l2
    if evolution_level == "L2_DSL" and l2_req is None:
        ctx = l2_dsl_context or {}
        fm = (seed_diagnosis or {}).get("factor_mining") if isinstance(seed_diagnosis, dict) else None
        raw_rec_l2 = fm.get("recommended_l2_dsl") if isinstance(fm, dict) else None
        if isinstance(raw_rec_l2, dict) and (raw_rec_l2.get("rules") or raw_rec_l2.get("composite_rules")):
            try:
                rec = L2DslRenderRequest.model_validate(raw_rec_l2)
                # Gently vary threshold across generations around mined rule center so retries/gens explore plateau
                scale = 1.0 + (((generation % 5) - 2) * 0.05)
                varied_rules = [
                    r.model_copy(update={"threshold": round(r.threshold * scale, 4)})
                    for r in rec.rules[:3]
                ]
                varied_comp = [
                    comp.model_copy(
                        update={
                            "conditions": [
                                c.model_copy(update={"threshold": round(c.threshold * scale, 4)})
                                for c in comp.conditions
                            ]
                        }
                    )
                    for comp in rec.composite_rules[:2]
                ]
                l2_req = rec.model_copy(
                    update={
                        "allowed_regimes": [str(r) for r in (ctx.get("allowed_regimes") or rec.allowed_regimes)],
                        "event_cooldown_before_min": int(
                            ctx.get("event_cooldown_before_min", rec.event_cooldown_before_min or 15)
                        ),
                        "event_cooldown_after_min": int(
                            ctx.get("event_cooldown_after_min", rec.event_cooldown_after_min or 15)
                        ),
                        "rules": varied_rules,
                        "composite_rules": varied_comp,
                    }
                )
            except Exception:  # noqa: BLE001
                l2_req = None
        if l2_req is None:
            blocked_sessions = list(ctx.get("blocked_sessions") or ["ROLLOVER"])
            spread_thr = round(0.32 - ((generation % 4) * 0.03), 3)
            l2_req = L2DslRenderRequest(
                blocked_sessions=[str(s) for s in blocked_sessions],
                allowed_regimes=[str(r) for r in (ctx.get("allowed_regimes") or [])],
                event_cooldown_before_min=int(ctx.get("event_cooldown_before_min", 15)),
                event_cooldown_after_min=int(ctx.get("event_cooldown_after_min", 15)),
                preserve_base_params=bool(ctx.get("preserve_base_params", False)),
                rules=[
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=spread_thr, action="BLOCK"),
                ],
            )

    l3_req = explicit_l3_exit or llm_l3
    if evolution_level == "L3_SLOT_CODE" and l3_req is None:
        ctx = l3_slot_context or {}
        exit_diag = (seed_diagnosis or {}).get("exit_diagnostics") if isinstance(seed_diagnosis, dict) else None
        base_trail = 1.10
        if isinstance(exit_diag, dict):
            loss_mfe = exit_diag.get("loss_mfe_p75_atr")
            if isinstance(loss_mfe, (int, float)) and 0.6 <= float(loss_mfe) <= 3.0:
                base_trail = max(0.80, round(float(loss_mfe) * 0.75, 2))
        trail_r = round(base_trail + ((generation % 4) * 0.15), 2)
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
        "compile_retry_count": compile_retry_count,
        "llm_used": llm_used,
    }
    raw_trace = json.dumps(trace_payload, sort_keys=True, ensure_ascii=False)
    trace_sha = hashlib.sha256(raw_trace.encode("utf-8")).hexdigest()
    total_tokens = llm_tokens if llm_used and llm_tokens > 0 else max(1, int((len(prompt_text) + len(raw_trace)) / 4))
    return StrategistOutput(
        hypothesis=hyp,
        l2_dsl=l2_req,
        l3_exit=l3_req,
        token_usage=total_tokens,
        trace_sha256=trace_sha,
        llm_used=llm_used,
        provider=used_provider,
        model=used_model,
    )
