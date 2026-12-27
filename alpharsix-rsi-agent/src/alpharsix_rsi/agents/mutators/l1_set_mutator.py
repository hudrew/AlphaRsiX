from __future__ import annotations

import hashlib
from typing import Any

from alpharsix_rsi.agents.mutators.base import EvolutionLevel, MutationContext, MutationResult
from alpharsix_rsi.analytics.optuna_search import suggest_l1_params_with_engine
from alpharsix_rsi.domain.schemas import (
    L1MutationProposalRequest,
    L1MutationProposalResponse,
    ParamChange,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_not_holdout


def _parse_set_content(base_set_content: str) -> tuple[list[str], dict[str, tuple[int, str]]]:
    lines = base_set_content.splitlines()
    index: dict[str, tuple[int, str]] = {}
    for i, raw in enumerate(lines):
        stripped = raw.strip()
        if not stripped or stripped.startswith(";") or "=" not in stripped:
            continue
        key, val = stripped.split("=", 1)
        key = key.strip()
        if key:
            index[key] = (i, val.strip())
    return lines, index


def _coerce_numeric(raw: Any, fallback: float) -> float:
    try:
        return float(str(raw).split("||", 1)[0].strip())
    except (TypeError, ValueError):
        return fallback


def _format_value(value: float, is_int: bool) -> str:
    if is_int:
        return str(round(value))
    return f"{value:.4f}".rstrip("0").rstrip(".") or "0"


def _extract_hypothesis_priority_keys(hypothesis: dict[str, Any] | None, param_bounds: dict[str, Any]) -> list[str]:
    """Identify declared param_bounds keys explicitly referenced by the Strategist hypothesis."""
    if not hypothesis or not param_bounds:
        return []
    haystack = " ".join(
        str(hypothesis.get(f, ""))
        for f in ("title", "rationale", "evidence_summary", "proposed_change")
    ).lower()
    if not haystack.strip():
        return []
    matched: list[str] = []
    for key in sorted(param_bounds.keys()):
        k_low = key.lower()
        # Match direct parameter name or stem without InpMin/InpMax/Inp prefix
        stem = k_low
        for prefix in ("inpmin", "inpmax", "inp"):
            if stem.startswith(prefix) and len(stem) > len(prefix) + 2:
                stem = stem[len(prefix) :]
                break
        if k_low in haystack or (len(stem) >= 5 and stem in haystack):
            matched.append(key)
    return matched


def propose_l1_set_mutation(req: L1MutationProposalRequest) -> L1MutationProposalResponse:
    """Bounded L1 .set parameter mutator enforcing max_mutated_params & Fail-Closed holdout firewall."""
    assert_not_holdout(req.dataset_role)

    lines, index = _parse_set_content(req.base_set_content)
    max_changes = max(1, min(req.max_mutated_params, 10))
    generation = max(1, req.generation)

    changes: list[ParamChange] = []
    mutated_lines = list(lines)

    guided, search_engine = (
        suggest_l1_params_with_engine(
            req.param_bounds, req.past_trials, max_mutated_params=max_changes, seed=42 + generation
        )
        if req.past_trials
        else ({}, "deterministic-sweep")
    )
    step_factors = [-0.15, 0.15, -0.30, 0.30, -0.10, 0.10]
    factor = step_factors[(generation - 1) % len(step_factors)]

    priority_keys = _extract_hypothesis_priority_keys(req.hypothesis, req.param_bounds)
    base_keys = list(guided.keys()) if guided else sorted(req.param_bounds.keys())
    candidate_keys: list[str] = []
    for k in [*priority_keys, *base_keys, *sorted(req.param_bounds.keys())]:
        if k not in candidate_keys and k in req.param_bounds:
            candidate_keys.append(k)
    if priority_keys and search_engine == "deterministic-sweep":
        search_engine = "hypothesis-guided-sweep"
    for key in candidate_keys:
        if len(changes) >= max_changes:
            break
        bound = req.param_bounds.get(key)
        if not isinstance(bound, dict):
            continue
        lo = _coerce_numeric(bound.get("min"), 0.0)
        hi = _coerce_numeric(bound.get("max"), lo)
        if hi <= lo:
            continue
        step = _coerce_numeric(bound.get("step"), (hi - lo) * 0.1)
        if step <= 0:
            step = (hi - lo) * 0.1
        is_int = bool(bound.get("integer", False))

        old_raw = index[key][1] if key in index else _format_value((lo + hi) * 0.5, is_int)
        cur_val = _coerce_numeric(old_raw, (lo + hi) * 0.5)
        span = hi - lo
        proposed = guided[key] if key in guided else (cur_val + factor * span)
        snapped = lo + round((proposed - lo) / step) * step
        clamped = max(lo, min(hi, snapped))
        if abs(clamped - cur_val) < 1e-9:
            alt = cur_val + step if (cur_val + step) <= hi else cur_val - step
            clamped = max(lo, min(hi, alt))
        if abs(clamped - cur_val) < 1e-9:
            continue

        new_str = _format_value(clamped, is_int)
        if key in index:
            line_idx, _ = index[key]
            mutated_lines[line_idx] = f"{key}={new_str}"
        else:
            mutated_lines.append(f"{key}={new_str}")

        changes.append(
            ParamChange(
                param=key,
                old_value=old_raw,
                new_value=new_str,
                min_bound=lo,
                max_bound=hi,
            )
        )

    mutated_set_content = "\n".join(mutated_lines)
    if req.base_set_content.endswith("\n") and mutated_set_content:
        mutated_set_content += "\n"

    diff_lines = [
        f"--- base.set ({req.symbol})",
        f"+++ gen_{generation}.set ({req.symbol})",
    ]
    for ch in changes:
        diff_lines.append(f"-{ch.param}={ch.old_value}")
        diff_lines.append(f"+{ch.param}={ch.new_value}")
    if not changes:
        diff_lines.append("; no bounded parameter delta available")
    diff_text = "\n".join(diff_lines)

    artifact_sha256 = hashlib.sha256(mutated_set_content.encode("utf-8")).hexdigest()
    rationale = (
        f"Generation {generation} L1 bounded mutation on {req.symbol} via {search_engine} "
        f"({len(changes)}/{max_changes} params adjusted within declared bounds)."
    )
    return L1MutationProposalResponse(
        symbol=req.symbol,
        generation=generation,
        mutation_type="L1_SET",
        mutated_params=changes,
        mutation_diff_text=diff_text,
        mutated_set_content=mutated_set_content,
        artifact_sha256=artifact_sha256,
        rationale=rationale,
    )


class L1SetMutator:
    level: EvolutionLevel = "L1_SET"

    def mutate(self, ctx: MutationContext) -> MutationResult:
        search_engine = "deterministic-sweep"
        if ctx.past_trials:
            _, search_engine = suggest_l1_params_with_engine(
                ctx.param_bounds,
                ctx.past_trials,
                max_mutated_params=ctx.max_mutated_params,
                seed=42 + ctx.generation,
            )
        mut = propose_l1_set_mutation(
            L1MutationProposalRequest(
                symbol=ctx.symbol,
                dataset_role=ctx.dataset_role,
                generation=ctx.generation,
                base_set_content=ctx.base_set_content,
                param_bounds=ctx.param_bounds,
                max_mutated_params=ctx.max_mutated_params,
                hypothesis=ctx.hypothesis.model_dump(),
                past_trials=ctx.past_trials,
            )
        )
        mutated_params_map: dict[str, Any] = {}
        for ch in mut.mutated_params:
            mutated_params_map[ch.param] = _coerce_numeric(ch.new_value, 0.0)
        return MutationResult(
            mutation_type="L1_SET",
            artifact_content=mut.mutated_set_content,
            diff_text=mut.mutation_diff_text,
            artifact_sha256=mut.artifact_sha256,
            audit_source="// L1 parameter mutation only (no executable MQL5 logic)\n",
            mutated_count=len(mut.mutated_params),
            mutated_keys=[ch.param for ch in mut.mutated_params],
            search_engine=search_engine,
            mutated_params=mutated_params_map,
        )
