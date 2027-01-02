from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass, field
from typing import Any, Literal

from alpharsix_rsi.agents.nodes.candidate_selector import l2_fingerprint as _l2_fingerprint
from alpharsix_rsi.agents.nodes.candidate_selector import l3_fingerprint as _l3_fingerprint
from alpharsix_rsi.agents.nodes.candidate_selector import past_param_fingerprints as _past_param_fingerprints
from alpharsix_rsi.agents.nodes.candidate_selector import (
    select_best_l2_candidate as _select_best_l2_candidate,
)
from alpharsix_rsi.agents.nodes.candidate_selector import (
    select_best_l3_candidate as _select_best_l3_candidate,
)
from alpharsix_rsi.agents.nodes.strategist_llm import (
    LlmErrorKind,
    invoke_structured_strategist_llm,
)
from alpharsix_rsi.agents.prompts import load_versioned_prompt
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    FeatureSnapshot,
    HypothesisSpec,
    L2DslRenderRequest,
    L3SlotRenderRequest,
)

PROMPT_VERSION = "strategist_v1"

__all__ = [
    "PROMPT_VERSION",
    "StrategistOutput",
    "_l2_fingerprint",
    "_l3_fingerprint",
    "_past_param_fingerprints",
    "_select_best_l2_candidate",
    "_select_best_l3_candidate",
    "load_strategist_prompt",
    "propose_strategy_hypothesis",
]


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
    llm_error_kind: LlmErrorKind = "NONE"
    fallback_reason: str | None = None
    prompt_version: str = PROMPT_VERSION
    l1_param_targets: dict[str, float] = field(default_factory=dict)


def _build_deterministic_hypothesis(
    *,
    symbol: str,
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"],
    generation: int,
    effective_feedback: str | None,
    compile_error_feedback: str | None,
    compile_retry_count: int,
    first_seed: dict[str, Any],
    past_count: int,
    lesson_count: int,
    timeframe: str | None = None,
    target_param_keys: list[str] | None = None,
    research_prompt: str | None = None,
    research_mode: Literal["AUTO", "GUIDED"] = "AUTO",
) -> HypothesisSpec:
    tf_tag = f" {timeframe.strip().upper()}" if timeframe and timeframe.strip() else ""
    title_base = (
        f"{symbol}{tf_tag} Compile Self-Heal #{compile_retry_count + 1}"
        if compile_error_feedback and compile_error_feedback.strip()
        else str(first_seed.get("title") or f"{symbol}{tf_tag} Gen {generation} {evolution_level} refinement")
    )
    evidence = str(
        first_seed.get("evidence_summary")
        or f"Observed {past_count} historical trials and {lesson_count} failed lessons on {symbol}{tf_tag}."
    )
    subset_hint = (
        f" focusing on target params ({', '.join(target_param_keys[:5])})"
        if target_param_keys
        else ""
    )
    guided_hint = (
        f" Guided focus: {research_prompt.strip()[:180]}."
        if research_mode == "GUIDED" and research_prompt and research_prompt.strip()
        else ""
    )
    proposed_change = (
        effective_feedback
        or str(first_seed.get("proposed_change") or "")
        or f"Apply dimensionless {evolution_level} adjustment on {symbol}{tf_tag}{subset_hint} for generation {generation} (variant {generation % 5 + 1}).{guided_hint}"
    )
    return HypothesisSpec(
        title=f"{title_base} [G{generation}]"[:120],
        target_slot=evolution_level,
        rationale=str(
            first_seed.get("rationale")
            or f"Bounded dimensionless {evolution_level} optimization ({research_mode}) avoiding {lesson_count} known traps.{guided_hint}"
        ),
        evidence_summary=evidence,
        proposed_change=proposed_change,
        falsification_criteria=str(
            first_seed.get("falsification_criteria")
            or "WFA OOS expectancy > 0, profitable folds >= 60%, stress PF >= 1.15, plateau retention >= 70%."
        ),
    )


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
    prescreen_snapshots: list[FeatureSnapshot] | None = None,
    explicit_hypothesis: HypothesisSpec | None = None,
    explicit_l2_dsl: L2DslRenderRequest | None = None,
    explicit_l3_exit: L3SlotRenderRequest | None = None,
    settings: Settings | None = None,
    provider: str | None = None,
    role_models: dict[str, str] | None = None,
    timeframe: str | None = None,
    target_param_keys: list[str] | None = None,
    research_prompt: str | None = None,
    research_mode: Literal["AUTO", "GUIDED"] = "AUTO",
) -> StrategistOutput:
    """Strategist node coordinating structured LLM proposals with deterministic fallback."""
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
    llm_l1_targets: dict[str, float] = {}
    llm_tokens = 0
    used_provider = "mock"
    used_model = "deterministic-strategist-v1"
    llm_used = False
    llm_error_kind: LlmErrorKind = "NONE"
    fallback_reason: str | None = None

    if explicit_hypothesis is None and settings is not None:
        user_ctx: dict[str, Any] = {
            "symbol": symbol,
            "timeframe": timeframe,
            "evolution_level": evolution_level,
            "generation": generation,
            "research_mode": research_mode,
            "research_prompt": research_prompt,
            "target_param_keys": target_param_keys or [],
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
                "optional_slot_payload": (
                    "l1_param_targets"
                    if evolution_level == "L1_SET"
                    else (
                        "l2_dsl"
                        if evolution_level == "L2_DSL"
                        else ("l3_exit" if evolution_level == "L3_SLOT_CODE" else None)
                    )
                ),
            },
        }
        llm_res = invoke_structured_strategist_llm(
            settings=settings,
            override_provider=provider,
            role_models=role_models,
            system_prompt=prompt_text,
            user_payload=user_ctx,
            evolution_level=evolution_level,
        )
        llm_hyp = llm_res.hypothesis
        llm_l2 = llm_res.l2_dsl
        llm_l3 = llm_res.l3_exit
        llm_l1_targets = dict(llm_res.l1_param_targets)
        llm_tokens = llm_res.token_usage
        used_provider = llm_res.provider
        used_model = llm_res.model
        llm_error_kind = llm_res.error_kind
        fallback_reason = llm_res.fallback_reason
        llm_used = llm_hyp is not None

    if explicit_hypothesis is not None:
        hyp = explicit_hypothesis
    elif llm_hyp is not None:
        hyp = llm_hyp
    else:
        hyp = _build_deterministic_hypothesis(
            symbol=symbol,
            evolution_level=evolution_level,
            generation=generation,
            effective_feedback=effective_feedback,
            compile_error_feedback=compile_error_feedback,
            compile_retry_count=compile_retry_count,
            first_seed=first_seed,
            past_count=past_count,
            lesson_count=lesson_count,
            timeframe=timeframe,
            target_param_keys=target_param_keys,
            research_prompt=research_prompt,
            research_mode=research_mode,
        )

    l2_req = explicit_l2_dsl or llm_l2
    if evolution_level == "L2_DSL" and l2_req is None:
        l2_req = _select_best_l2_candidate(
            generation=generation,
            ctx=l2_dsl_context or {},
            seed_diagnosis=seed_diagnosis,
            past_trials=past_trials,
            prescreen_snapshots=prescreen_snapshots,
        )

    l3_req = explicit_l3_exit or llm_l3
    if evolution_level == "L3_SLOT_CODE" and l3_req is None:
        l3_req = _select_best_l3_candidate(
            generation=generation,
            ctx=l3_slot_context or {},
            seed_diagnosis=seed_diagnosis,
            past_trials=past_trials,
            prescreen_snapshots=prescreen_snapshots,
        )

    trace_payload = {
        "prompt_version": PROMPT_VERSION,
        "prompt_sha256": hashlib.sha256(prompt_text.encode("utf-8")).hexdigest()[:16],
        "symbol": symbol,
        "timeframe": timeframe or "",
        "evolution_level": evolution_level,
        "research_mode": research_mode,
        "target_param_keys": list(target_param_keys or []),
        "generation": generation,
        "hypothesis": hyp.model_dump(),
        "past_trials_count": past_count,
        "compile_retry_count": compile_retry_count,
        "llm_used": llm_used,
        "llm_error_kind": llm_error_kind,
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
        llm_error_kind=llm_error_kind,
        fallback_reason=fallback_reason,
        prompt_version=PROMPT_VERSION,
        l1_param_targets=llm_l1_targets,
    )
