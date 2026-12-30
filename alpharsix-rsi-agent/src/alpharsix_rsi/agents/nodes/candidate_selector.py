"""Deterministic L2/L3 candidate pool selection, deduplication, and Stage-0 ranking (Doc 24 P1-A)."""
from __future__ import annotations

import json
import logging
from typing import Any

from pydantic import ValidationError

from alpharsix_rsi.domain.schemas import (
    FeatureSnapshot,
    L2CompositeRule,
    L2DslRenderRequest,
    L2DslRule,
    L2PrescreenRequest,
    L3ExitCondition,
    L3ExitRule,
    L3PrescreenRequest,
    L3SlotRenderRequest,
)
from alpharsix_rsi.harness.verification.prescreen import prescreen_l2_dsl, prescreen_l3_exit

logger = logging.getLogger(__name__)


def past_param_fingerprints(past_trials: list[dict[str, Any]] | None) -> set[str]:
    fps: set[str] = set()
    for tr in past_trials or []:
        params = tr.get("params")
        if not isinstance(params, dict) or not params:
            continue
        norm = {
            str(k): round(float(v), 3)
            for k, v in sorted(params.items())
            if isinstance(v, (int, float)) and not isinstance(v, bool)
        }
        if norm:
            fps.add(json.dumps(norm, sort_keys=True))
    return fps


def l2_fingerprint(req: L2DslRenderRequest) -> str:
    params: dict[str, float] = {}
    for r in req.rules:
        tag = f"{r.direction}_{r.feature}" if r.direction != "ALL" else r.feature
        params[tag] = round(float(r.threshold), 3)
    for comp in req.composite_rules:
        for c in comp.conditions:
            tag = f"{comp.direction}_{c.feature}" if comp.direction != "ALL" else c.feature
            params[tag] = round(float(c.threshold), 3)
    return json.dumps(params, sort_keys=True)


def l3_fingerprint(req: L3SlotRenderRequest) -> str:
    params: dict[str, float] = {}
    for idx, r in enumerate(req.rules, start=1):
        for c in r.conditions:
            params[f"r{idx}_{c.feature}"] = round(float(c.threshold), 3)
    return json.dumps(params, sort_keys=True)


def select_best_l2_candidate(
    *,
    generation: int,
    ctx: dict[str, Any],
    seed_diagnosis: dict[str, Any] | None,
    past_trials: list[dict[str, Any]] | None,
    prescreen_snapshots: list[FeatureSnapshot] | None,
) -> L2DslRenderRequest:
    allowed_regimes = [str(r) for r in (ctx.get("allowed_regimes") or [])]
    blocked_sessions = [str(s) for s in (ctx.get("blocked_sessions") or ["ROLLOVER"])]
    cd_before = int(ctx.get("event_cooldown_before_min", 15))
    cd_after = int(ctx.get("event_cooldown_after_min", 15))
    preserve_base = bool(ctx.get("preserve_base_params", True))

    fm = (seed_diagnosis or {}).get("factor_mining") if isinstance(seed_diagnosis, dict) else None
    candidates: list[L2DslRenderRequest] = []

    raw_rec_l2 = fm.get("recommended_l2_dsl") if isinstance(fm, dict) else None
    if isinstance(raw_rec_l2, dict) and (raw_rec_l2.get("rules") or raw_rec_l2.get("composite_rules")):
        try:
            rec = L2DslRenderRequest.model_validate(raw_rec_l2)
            base_rec = rec.model_copy(
                update={
                    "allowed_regimes": allowed_regimes or rec.allowed_regimes,
                    "event_cooldown_before_min": cd_before,
                    "event_cooldown_after_min": cd_after,
                }
            )
            for scale in (1.0, 0.92, 1.08, 0.85, 1.15):
                varied_rules = [
                    r.model_copy(update={"threshold": round(r.threshold * scale, 4)})
                    for r in base_rec.rules[:3]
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
                    for comp in base_rec.composite_rules[:2]
                ]
                candidates.append(base_rec.model_copy(update={"rules": varied_rules, "composite_rules": varied_comp}))
        except (ValidationError, ValueError, KeyError) as exc:
            logger.debug("Skipping invalid recommended_l2_dsl candidate: %s", exc)

    raw_mined_rules = fm.get("mined_rules") if isinstance(fm, dict) else None
    if isinstance(raw_mined_rules, list):
        for raw_r in raw_mined_rules[:6]:
            if not isinstance(raw_r, dict) or not raw_r.get("l2_compilable", True):
                continue
            conds = raw_r.get("conditions")
            if not isinstance(conds, list) or not conds:
                continue
            try:
                action = str(raw_r.get("action") or "BLOCK")
                direction = str(raw_r.get("direction") or "ALL")
                if len(conds) == 1:
                    c0 = conds[0]
                    rule_obj = L2DslRule(
                        feature=str(c0["feature"]),
                        op=c0["op"],
                        threshold=float(c0["threshold"]),
                        action="ALLOW" if action == "ALLOW" else "BLOCK",
                        direction="BUY" if direction == "BUY" else ("SELL" if direction == "SELL" else "ALL"),
                        abs_value=bool(c0.get("abs_value", False)),
                    )
                    candidates.append(
                        L2DslRenderRequest(
                            blocked_sessions=blocked_sessions,
                            allowed_regimes=allowed_regimes,
                            event_cooldown_before_min=cd_before,
                            event_cooldown_after_min=cd_after,
                            preserve_base_params=preserve_base,
                            rules=[rule_obj],
                        )
                    )
                else:
                    comp_obj = L2CompositeRule(
                        combinator="ALL",
                        action="ALLOW" if action == "ALLOW" else "BLOCK",
                        direction="BUY" if direction == "BUY" else ("SELL" if direction == "SELL" else "ALL"),
                        conditions=[
                            L2DslRule(
                                feature=str(c["feature"]),
                                op=c["op"],
                                threshold=float(c["threshold"]),
                                action="ALLOW" if action == "ALLOW" else "BLOCK",
                                direction="BUY" if direction == "BUY" else ("SELL" if direction == "SELL" else "ALL"),
                                abs_value=bool(c.get("abs_value", False)),
                            )
                            for c in conds
                        ],
                    )
                    candidates.append(
                        L2DslRenderRequest(
                            blocked_sessions=blocked_sessions,
                            allowed_regimes=allowed_regimes,
                            event_cooldown_before_min=cd_before,
                            event_cooldown_after_min=cd_after,
                            preserve_base_params=preserve_base,
                            composite_rules=[comp_obj],
                        )
                    )
            except (ValidationError, ValueError, KeyError) as exc:
                logger.debug("Skipping uncompilable mined rule candidate: %s", exc)
                continue

    if not candidates:
        for delta in (0.0, -0.03, -0.06, -0.09, 0.03):
            spread_thr = round(max(0.10, 0.32 + delta), 3)
            candidates.append(
                L2DslRenderRequest(
                    blocked_sessions=blocked_sessions,
                    allowed_regimes=allowed_regimes,
                    event_cooldown_before_min=cd_before,
                    event_cooldown_after_min=cd_after,
                    preserve_base_params=bool(ctx.get("preserve_base_params", False)),
                    rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=spread_thr, action="BLOCK")],
                )
            )

    tried = past_param_fingerprints(past_trials)
    untried = [c for c in candidates if l2_fingerprint(c) not in tried] or candidates

    if prescreen_snapshots and len(prescreen_snapshots) >= 10:
        best_cand = untried[0]
        best_key: tuple[int, float] = (-1, -1e9)
        for cand in untried[:10]:
            try:
                ps = prescreen_l2_dsl(L2PrescreenRequest(snapshots=prescreen_snapshots, l2_dsl=cand))
                score = ps.filter_value_add_r * ps.complexity_penalty
                key = (1 if ps.passed else 0, score)
                if key > best_key:
                    best_key = key
                    best_cand = cand
            except (ValidationError, ValueError) as exc:
                logger.debug("Stage-0 L2 prescreen skipped for candidate: %s", exc)
                continue
        return best_cand

    return untried[(max(1, generation) - 1) % len(untried)]


def select_best_l3_candidate(
    *,
    generation: int,
    ctx: dict[str, Any],
    seed_diagnosis: dict[str, Any] | None,
    past_trials: list[dict[str, Any]] | None,
    prescreen_snapshots: list[FeatureSnapshot] | None,
) -> L3SlotRenderRequest:
    raw_pp = ctx.get("parent_params")
    parent_params: dict[str, Any] = raw_pp if isinstance(raw_pp, dict) else {}
    exit_diag = (seed_diagnosis or {}).get("exit_diagnostics") if isinstance(seed_diagnosis, dict) else None

    base_trail = 1.10
    if isinstance(parent_params.get("r1_unrealized_r"), (int, float)):
        base_trail = max(0.60, min(2.80, float(parent_params["r1_unrealized_r"])))
    elif isinstance(exit_diag, dict):
        loss_mfe = exit_diag.get("loss_mfe_p75_atr")
        if isinstance(loss_mfe, (int, float)) and 0.6 <= float(loss_mfe) <= 3.0:
            base_trail = max(0.80, round(float(loss_mfe) * 0.75, 2))

    base_hold = int(parent_params.get("r2_hold_duration_sec", ctx.get("max_hold_duration_sec", 2400)))
    base_hold = max(600, min(7200, base_hold))

    trail_grid = [round(max(0.65, base_trail + d), 2) for d in (0.0, -0.20, 0.20, -0.35, 0.35)]
    hold_grid = [max(600, base_hold + dh) for dh in (0, -600, 600)]
    stale_caps = (0.25, 0.40)

    candidates: list[L3SlotRenderRequest] = []
    for tr_r in trail_grid:
        for mh in hold_grid:
            for sc in stale_caps:
                candidates.append(
                    L3SlotRenderRequest(
                        rules=[
                            L3ExitRule(
                                combinator="ALL",
                                conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=tr_r)],
                                action="ALPHA_EXIT_TRAIL_BE",
                                comment=f"Gen {generation} dimensionless trail-to-BE >= {tr_r}R",
                            ),
                            L3ExitRule(
                                combinator="ALL",
                                conditions=[
                                    L3ExitCondition(feature="hold_duration_sec", op=">=", threshold=float(mh)),
                                    L3ExitCondition(feature="unrealized_r", op="<", threshold=sc),
                                ],
                                action="ALPHA_EXIT_CLOSE_NOW",
                                comment=f"Gen {generation} stale position exit >= {mh}s",
                            ),
                        ]
                    )
                )

    tried = past_param_fingerprints(past_trials)
    untried = [c for c in candidates if l3_fingerprint(c) not in tried] or candidates

    if prescreen_snapshots and len(prescreen_snapshots) >= 10:
        best_cand = untried[0]
        best_key: tuple[int, float] = (-1, -1e9)
        for cand in untried[:12]:
            try:
                ps = prescreen_l3_exit(L3PrescreenRequest(snapshots=prescreen_snapshots, l3_exit=cand))
                score = ps.expectancy_delta_r * ps.complexity_penalty
                key = (1 if ps.passed else 0, score)
                if key > best_key:
                    best_key = key
                    best_cand = cand
            except (ValidationError, ValueError) as exc:
                logger.debug("Stage-0 L3 prescreen skipped for candidate: %s", exc)
                continue
        return best_cand

    return untried[(max(1, generation) - 1) % len(untried)]
