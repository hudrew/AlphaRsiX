"""Stage 0 millisecond-level counterfactual prescreen for L2 DSL candidates (zero-MT5 cost filter)."""
from __future__ import annotations

import math

from alpharsix_rsi.domain.schemas import (
    FeatureSnapshot,
    L2DslRenderRequest,
    L2DslRule,
    L2PrescreenRequest,
    L2PrescreenResponse,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_no_holdout
from alpharsix_rsi.harness.verification.gates import compute_trimmed_expectancy


def _eval_numeric_op(lhs: float, op: str, thr: float) -> bool:
    if op == "<":
        return lhs < thr
    if op == "<=":
        return lhs <= thr
    if op == ">":
        return lhs > thr
    if op == ">=":
        return lhs >= thr
    if op == "==":
        return abs(lhs - thr) <= 1e-9
    if op == "!=":
        return abs(lhs - thr) > 1e-9
    return False


def _eval_single_rule(snap: FeatureSnapshot, rule: L2DslRule) -> bool | None:
    raw = getattr(snap, rule.feature, None)
    if not isinstance(raw, (int, float)) or not math.isfinite(float(raw)):
        return None
    lhs = float(raw)
    if rule.ratio_to_feature:
        denom_raw = getattr(snap, rule.ratio_to_feature, None)
        if not isinstance(denom_raw, (int, float)) or not math.isfinite(float(denom_raw)):
            return None
        denom = float(denom_raw)
        lhs = (lhs / denom) if abs(denom) > 1e-9 else 0.0
    if rule.abs_value:
        lhs = abs(lhs)
    return _eval_numeric_op(lhs, rule.op, rule.threshold)


def is_snapshot_blocked_by_l2(snap: FeatureSnapshot, dsl: L2DslRenderRequest) -> bool:
    """Deterministically simulate Slots/AlphaEntryFilter.mqh L2 DSL decision on a single FeatureSnapshot."""
    if dsl.blocked_sessions:
        blocked_set = {s.strip().upper() for s in dsl.blocked_sessions if s.strip()}
        if (snap.session_bucket or "").strip().upper() in blocked_set:
            return True

    if dsl.allowed_regimes:
        allowed_set = {r.strip().upper() for r in dsl.allowed_regimes if r.strip()}
        if (snap.regime_state or "UNKNOWN").strip().upper() not in allowed_set:
            return True

    if (
        dsl.event_cooldown_before_min is not None
        and dsl.event_cooldown_before_min > 0
        and snap.mins_to_high_impact_event is not None
        and 0 <= snap.mins_to_high_impact_event <= dsl.event_cooldown_before_min
    ):
        return True

    if (
        dsl.event_cooldown_after_min is not None
        and dsl.event_cooldown_after_min > 0
        and snap.mins_since_high_impact_event is not None
        and 0 <= snap.mins_since_high_impact_event <= dsl.event_cooldown_after_min
    ):
        return True

    snap_dir = (snap.direction or "").upper()
    for rule in dsl.rules:
        if rule.direction in ("BUY", "SELL") and snap_dir != rule.direction:
            continue
        matched = _eval_single_rule(snap, rule)
        if matched is None:
            continue
        if rule.action == "BLOCK" and matched:
            return True
        if rule.action == "ALLOW" and not matched:
            return True

    for comp in dsl.composite_rules:
        if comp.direction in ("BUY", "SELL") and snap_dir != comp.direction:
            continue
        evals = [_eval_single_rule(snap, c) for c in comp.conditions]
        if any(e is None for e in evals):
            continue
        bools = [bool(e) for e in evals]
        combined = all(bools) if comp.combinator == "ALL" else any(bools)
        if comp.action == "BLOCK" and combined:
            return True
        if comp.action == "ALLOW" and not combined:
            return True

    return False


def count_l2_rule_atoms(dsl: L2DslRenderRequest) -> int:
    atoms = len(dsl.rules)
    for comp in dsl.composite_rules:
        atoms += len(comp.conditions)
    if dsl.blocked_sessions:
        atoms += 1
    if dsl.allowed_regimes:
        atoms += 1
    if dsl.event_cooldown_before_min and dsl.event_cooldown_before_min > 0:
        atoms += 1
    if dsl.event_cooldown_after_min and dsl.event_cooldown_after_min > 0:
        atoms += 1
    return max(1, atoms)


def prescreen_l2_dsl(req: L2PrescreenRequest) -> L2PrescreenResponse:
    """Fast Stage-0 counterfactual screen eliminating destructive/over-filtering L2 rules before MT5 Model=4."""
    assert_no_holdout(req.snapshots)

    executed = sorted(
        [
            s
            for s in req.snapshots
            if s.signal_action == "EXECUTED"
            and s.r_multiple is not None
            and math.isfinite(float(s.r_multiple))
        ],
        key=lambda s: s.open_time_utc_ms,
    )
    n_total = len(executed)
    atoms = count_l2_rule_atoms(req.l2_dsl)
    complexity_penalty = round(1.0 / (1.0 + 0.05 * max(0, atoms - 3)), 4)

    if n_total < 10:
        return L2PrescreenResponse(
            passed=True,
            reject_code=None,
            reason="历史快照样本不足 10 笔，放行至 MT5 隔离回测验证。",
            total_executed=n_total,
            kept_count=n_total,
            blocked_count=0,
            kept_ratio=1.0,
            baseline_expectancy_r=0.0,
            kept_expectancy_r=0.0,
            blocked_expectancy_r=0.0,
            filter_value_add_r=0.0,
            trimmed_kept_expectancy_r=0.0,
            pseudo_oos_profitable_fold_ratio=1.0,
            rule_atoms=atoms,
            complexity_penalty=complexity_penalty,
        )

    all_rs = [float(s.r_multiple or 0.0) for s in executed]
    kept_rs: list[float] = []
    blocked_rs: list[float] = []
    blocked_flags: list[bool] = []
    for snap in executed:
        blk = is_snapshot_blocked_by_l2(snap, req.l2_dsl)
        blocked_flags.append(blk)
        r_val = float(snap.r_multiple or 0.0)
        if blk:
            blocked_rs.append(r_val)
        else:
            kept_rs.append(r_val)

    n_kept = len(kept_rs)
    n_blk = len(blocked_rs)
    kept_ratio = round(n_kept / n_total, 4)
    base_exp = round(sum(all_rs) / n_total, 4)
    kept_exp = round(sum(kept_rs) / n_kept, 4) if n_kept > 0 else -9.99
    blk_exp = round(sum(blocked_rs) / n_blk, 4) if n_blk > 0 else 0.0
    value_add_r = round(-sum(blocked_rs), 4) if blocked_rs else 0.0
    trimmed_kept = round(compute_trimmed_expectancy(kept_rs, trim_fraction=0.02, min_trim_count=2), 4) if n_kept >= 4 else kept_exp

    # Chronological 3-fold pseudo-OOS check: candidate must improve or stay positive across folds
    folds = 3
    fold_size = max(1, n_total // folds)
    good_folds = 0
    eval_folds = 0
    for fi in range(folds):
        lo = fi * fold_size
        hi = n_total if fi == folds - 1 else (fi + 1) * fold_size
        f_kept = [all_rs[i] for i in range(lo, hi) if not blocked_flags[i]]
        f_all = all_rs[lo:hi]
        if not f_all:
            continue
        eval_folds += 1
        if f_kept:
            f_kept_m = sum(f_kept) / len(f_kept)
            f_all_m = sum(f_all) / len(f_all)
            if f_kept_m > 0.0 or f_kept_m >= f_all_m:
                good_folds += 1
    fold_ratio = round(good_folds / eval_folds, 4) if eval_folds > 0 else 0.0

    min_keep_abs = min(req.min_kept_trades, max(5, int(n_total * req.min_kept_ratio)))
    reject_code: str | None = None
    reason = "Stage 0 反事实预筛通过：保留样本充足且过滤规则贡献正期望增益。"

    if n_blk == 0 and req.require_non_trivial_filter:
        reject_code = "PRESCREEN_NO_OP"
        reason = "Stage 0 拦截：该 L2 规则未过滤任何历史样本（无效空规则），跳过 MT5 算力浪费。"
    elif n_kept < min_keep_abs or kept_ratio < req.min_kept_ratio:
        reject_code = "PRESCREEN_OVER_FILTER"
        reason = f"Stage 0 拦截：过度过滤导致保留样本骤降至 {n_kept}/{n_total} ({kept_ratio:.1%})。"
    elif value_add_r <= 0.0 and kept_exp <= base_exp:
        reject_code = "PRESCREEN_NEGATIVE_VALUE_ADD"
        reason = (
            f"Stage 0 拦截：规则错杀盈利单（被拦截均值 {blk_exp:+.3f}R，净救回 {value_add_r:+.2f}R，"
            f"保留均值 {kept_exp:+.3f}R <= 基线 {base_exp:+.3f}R）。"
        )
    elif fold_ratio < 0.50:
        reject_code = "PRESCREEN_UNSTABLE_FOLDS"
        reason = f"Stage 0 拦截：跨时间折稳定性不足（有效折占比 {fold_ratio:.1%} < 50%）。"

    return L2PrescreenResponse(
        passed=reject_code is None,
        reject_code=reject_code,
        reason=reason,
        total_executed=n_total,
        kept_count=n_kept,
        blocked_count=n_blk,
        kept_ratio=kept_ratio,
        baseline_expectancy_r=base_exp,
        kept_expectancy_r=kept_exp,
        blocked_expectancy_r=blk_exp,
        filter_value_add_r=value_add_r,
        trimmed_kept_expectancy_r=trimmed_kept,
        pseudo_oos_profitable_fold_ratio=fold_ratio,
        rule_atoms=atoms,
        complexity_penalty=complexity_penalty,
    )
