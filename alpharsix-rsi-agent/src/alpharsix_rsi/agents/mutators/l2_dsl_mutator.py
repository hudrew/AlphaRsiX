from __future__ import annotations

import hashlib
import math
import re
from typing import Literal

from alpharsix_rsi.agents.mutators.base import EvolutionLevel, MutationContext, MutationResult
from alpharsix_rsi.domain.schemas import L2DslRenderRequest, L2DslRenderResponse, L2DslRule
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source

_SAFE_ENUM_RE = re.compile(r"^[A-Z0-9_]{1,32}$")

_FIELD_MAP: dict[str, str] = {
    "atr_pct_rank_60m": "f.atr_pct_rank_60m",
    "atr_m1_pips": "f.atr_m1_pips",
    "atr_m5_pips": "f.atr_m5_pips",
    "move_5s_atr_ratio": "f.move_5s_atr_ratio",
    "move_30s_atr_ratio": "f.move_30s_atr_ratio",
    "spread_atr_ratio": "f.spread_atr_ratio",
    "spread_pips": "f.spread_pips",
    "dist_ema20_atr": "f.dist_ema20_atr",
    "tick_rate_zscore_30s": "f.tick_rate_zscore_30s",
    "hour_utc": "f.hour_utc",
    "weekday_utc": "f.weekday_utc",
    "mins_to_high_impact_event": "f.mins_to_high_impact_event",
    "mins_since_high_impact_event": "f.mins_since_high_impact_event",
    "ema_slope_m5_atr": "f.ema_slope_m5_atr",
    "rsi14_m5_norm": "f.rsi14_m5_norm",
    "ret_5bar_m5_atr": "f.ret_5bar_m5_atr",
    "atr_m1_m5_ratio": "f.atr_m1_m5_ratio",
    "bar_body_ratio_m1": "f.bar_body_ratio_m1",
    "wick_rejection_m1": "f.wick_rejection_m1",
    "tick_vol_ratio_60": "f.tick_vol_ratio_60",
}

_VALID_OPS: frozenset[str] = frozenset({"<", "<=", ">", ">=", "==", "!="})


def _render_condition(
    feature: str,
    op: str,
    value: float,
    *,
    abs_value: bool = False,
    ratio_to_feature: str | None = None,
) -> str:
    if feature not in _FIELD_MAP:
        raise ValueError(f"Unsupported or non-dimensionless DSL feature: {feature}")
    if op not in _VALID_OPS:
        raise ValueError(f"Unsupported DSL operator: {op}")
    if not math.isfinite(value):
        raise ValueError(f"Non-finite DSL threshold for feature {feature}: {value}")
    lhs = _FIELD_MAP[feature]
    if ratio_to_feature is not None:
        if ratio_to_feature not in _FIELD_MAP:
            raise ValueError(f"Unsupported or non-dimensionless ratio feature: {ratio_to_feature}")
        denom = _FIELD_MAP[ratio_to_feature]
        lhs = f"(({denom} > 1e-9 || {denom} < -1e-9) ? ({lhs} / {denom}) : 0.0)"
    if abs_value:
        lhs = f"MathAbs({lhs})"
    return f"({lhs} {op} {value:.6g})"


def _render_rule_expr(rule: L2DslRule) -> str:
    return _render_condition(
        rule.feature,
        rule.op,
        rule.threshold,
        abs_value=rule.abs_value,
        ratio_to_feature=rule.ratio_to_feature,
    )


def _wrap_direction_clause(expr: str, action: Literal["ALLOW", "BLOCK"], direction: Literal["ALL", "BUY", "SELL"]) -> str:
    cond = expr if action == "BLOCK" else f"!{expr}"
    if direction in ("BUY", "SELL"):
        return f'   if(direction == "{direction}" && ({cond})) return false;'
    return f"   if({cond}) return false;"


def render_l2_entry_filter_mqh(req: L2DslRenderRequest) -> L2DslRenderResponse:
    """Deterministically compile JSON L2 DSL rules into zero-DLL Slots/AlphaEntryFilter.mqh."""
    clauses: list[str] = []

    if req.preserve_base_params:
        clauses.append("   if(InpBlockRolloverSession && f.session_bucket == \"ROLLOVER\") return false;")
        clauses.append("   if(f.atr_pct_rank_60m < InpMinAtrPctRank60m || f.atr_pct_rank_60m > InpMaxAtrPctRank60m) return false;")
        clauses.append("   if((f.spread_atr_ratio * MathMax(1.0, AlphaStressSlippageMult)) > InpMaxSpreadAtrRatio) return false;")
        clauses.append("   if(MathAbs(f.move_5s_atr_ratio) > InpMaxMove5sAtrRatio) return false;")
        clauses.append("   if(MathAbs(f.dist_ema20_atr) > InpMaxDistEma20Atr) return false;")

    if req.blocked_sessions:
        clean_sessions: list[str] = []
        for s in req.blocked_sessions:
            tok = s.strip().upper()
            if not tok:
                continue
            if not _SAFE_ENUM_RE.match(tok):
                raise ValueError(f"Invalid session enum identifier: {s}")
            clean_sessions.append(tok)
        checks = " || ".join(f'f.session_bucket == "{tok}"' for tok in clean_sessions)
        if checks:
            clauses.append(f"   if({checks}) return false;")

    if req.allowed_regimes:
        clean_regimes: list[str] = []
        for r in req.allowed_regimes:
            tok = r.strip().upper()
            if not tok:
                continue
            if not _SAFE_ENUM_RE.match(tok):
                raise ValueError(f"Invalid regime enum identifier: {r}")
            clean_regimes.append(tok)
        checks = " && ".join(f'f.regime_state != "{tok}"' for tok in clean_regimes)
        if checks:
            clauses.append(f"   if({checks}) return false;")

    if req.event_cooldown_before_min is not None and req.event_cooldown_before_min > 0:
        clauses.append(
            f"   if(f.mins_to_high_impact_event >= 0 && f.mins_to_high_impact_event <= {int(req.event_cooldown_before_min)}) return false;"
        )
    if req.event_cooldown_after_min is not None and req.event_cooldown_after_min > 0:
        clauses.append(
            f"   if(f.mins_since_high_impact_event >= 0 && f.mins_since_high_impact_event <= {int(req.event_cooldown_after_min)}) return false;"
        )

    seen_rule_sigs: dict[tuple[str, str, float, str, bool, str | None], str] = {}
    for rule in req.rules:
        sig = (
            rule.feature,
            rule.op,
            round(float(rule.threshold), 6) if math.isfinite(rule.threshold) else float("nan"),
            rule.direction,
            rule.abs_value,
            rule.ratio_to_feature,
        )
        expr = _render_rule_expr(rule)
        if sig in seen_rule_sigs:
            prev_action = seen_rule_sigs[sig]
            if prev_action != rule.action:
                raise ValueError(f"Conflicting L2 DSL rules on {rule.feature} {rule.op} {rule.threshold}: {prev_action} vs {rule.action}")
            raise ValueError(f"Duplicate L2 DSL rule detected on {rule.feature} {rule.op} {rule.threshold}")
        seen_rule_sigs[sig] = rule.action
        clauses.append(_wrap_direction_clause(expr, rule.action, rule.direction))

    for comp in req.composite_rules:
        if not comp.conditions:
            raise ValueError("Composite L2 DSL rule must contain at least one condition")
        joiner = " && " if comp.combinator == "ALL" else " || "
        combined = "(" + joiner.join(_render_rule_expr(c) for c in comp.conditions) + ")"
        clauses.append(_wrap_direction_clause(combined, comp.action, comp.direction))

    body = "\n".join(clauses) if clauses else "   // Pass-through baseline filter"
    params_include = '#include "AlphaParams.mqh"\n' if req.preserve_base_params else ""
    source = (
        "// Auto-generated by AlphaRsiX L2 DSL Mutator (Zero-DLL, Dimensionless Only)\n"
        "#ifndef __ALPHA_RSI_ENTRY_FILTER_MQH__\n"
        "#define __ALPHA_RSI_ENTRY_FILTER_MQH__\n\n"
        '#include "../Core/FeatureExtractor.mqh"\n'
        f"{params_include}\n"
        "bool AlphaAllowEntry(const AlphaMarketFeatures &f, const string direction)\n"
        "{\n"
        f"{body}\n"
        "   return true;\n"
        "}\n\n"
        "#endif\n"
    )

    audit = audit_mql5_slot_source(source)
    sha = hashlib.sha256(source.encode("utf-8")).hexdigest()
    return L2DslRenderResponse(
        slot_file="Slots/AlphaEntryFilter.mqh",
        rendered_source=source,
        artifact_sha256=sha,
        audit_report=audit,
    )


class L2DslMutator:
    level: EvolutionLevel = "L2_DSL"

    def mutate(self, ctx: MutationContext) -> MutationResult:
        req = ctx.l2_dsl or L2DslRenderRequest()
        rendered = render_l2_entry_filter_mqh(req)
        keys: list[str] = []
        mutated_params: dict[str, float] = {}
        for r in req.rules:
            if r.feature not in keys:
                keys.append(r.feature)
            param_tag = f"{r.direction}_{r.feature}" if r.direction != "ALL" else r.feature
            mutated_params[param_tag] = round(float(r.threshold), 6)
        for comp in req.composite_rules:
            for c in comp.conditions:
                if c.feature not in keys:
                    keys.append(c.feature)
                param_tag = f"{comp.direction}_{c.feature}" if comp.direction != "ALL" else c.feature
                mutated_params[param_tag] = round(float(c.threshold), 6)
        total_rules = len(req.rules) + len(req.composite_rules)
        return MutationResult(
            mutation_type="L2_DSL",
            artifact_content=rendered.rendered_source,
            diff_text=rendered.rendered_source,
            artifact_sha256=rendered.artifact_sha256,
            audit_source=rendered.rendered_source,
            mutated_count=max(1, total_rules),
            mutated_keys=keys[:3],
            search_engine="l2-dsl-strategist",
            mutated_params=mutated_params,
        )
