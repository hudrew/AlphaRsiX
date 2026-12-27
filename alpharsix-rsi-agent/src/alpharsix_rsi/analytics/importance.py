"""Deterministic multi-factor alpha & interaction rule miner (zero-LLM, Fail-Closed HOLDOUT guard)."""
from __future__ import annotations

import math
import re
from collections import defaultdict
from typing import Literal

from alpharsix_rsi.domain.policies import ALLOWED_FACTOR_KEYS
from alpharsix_rsi.domain.schemas import (
    FactorMiningRequest,
    FactorMiningResponse,
    FactorScoreItem,
    FeatureSnapshot,
    L2CompositeRule,
    L2DslRenderRequest,
    L2DslRule,
    MinedRuleCandidate,
    MinedRuleCondition,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_no_holdout

_CATEGORICAL_FACTORS: frozenset[str] = frozenset({"session_bucket", "regime_state"})
_L2_NATIVE_NUMERIC_FACTORS: frozenset[str] = frozenset(
    {
        "atr_pct_rank_60m",
        "atr_m1_pips",
        "atr_m5_pips",
        "move_5s_atr_ratio",
        "move_30s_atr_ratio",
        "spread_atr_ratio",
        "spread_pips",
        "dist_ema20_atr",
        "tick_rate_zscore_30s",
        "hour_utc",
        "weekday_utc",
        "mins_to_high_impact_event",
        "mins_since_high_impact_event",
    }
)
_SYMMETRIC_SIGNED_FACTORS: frozenset[str] = frozenset(
    {"move_5s_atr_ratio", "move_30s_atr_ratio", "dist_ema20_atr"}
)
_SAFE_EXTRA_KEY_RE = re.compile(r"^[a-z][a-z0-9_]{1,48}$")
_FORBIDDEN_PRICE_TOKENS: tuple[str, ...] = (
    "price",
    "bid",
    "ask",
    "level",
    "open_px",
    "close_px",
    "entry_px",
    "sl_px",
    "tp_px",
)


def _is_safe_extra_factor(key: str) -> bool:
    if not _SAFE_EXTRA_KEY_RE.match(key):
        return False
    low = key.lower()
    return not any(tok in low for tok in _FORBIDDEN_PRICE_TOKENS)


def _average_ranks(values: list[float]) -> list[float]:
    n = len(values)
    indexed = sorted(range(n), key=lambda i: values[i])
    ranks = [0.0] * n
    i = 0
    while i < n:
        j = i
        while j + 1 < n and values[indexed[j + 1]] == values[indexed[i]]:
            j += 1
        avg_rank = 0.5 * (i + j) + 1.0
        for k in range(i, j + 1):
            ranks[indexed[k]] = avg_rank
        i = j + 1
    return ranks


def _pearson(xs: list[float], ys: list[float]) -> float:
    n = len(xs)
    if n < 3:
        return 0.0
    mx = sum(xs) / n
    my = sum(ys) / n
    cov = 0.0
    vx = 0.0
    vy = 0.0
    for x, y in zip(xs, ys):
        dx = x - mx
        dy = y - my
        cov += dx * dy
        vx += dx * dx
        vy += dy * dy
    if vx <= 1e-12 or vy <= 1e-12:
        return 0.0
    return max(-1.0, min(1.0, cov / math.sqrt(vx * vy)))


def _spearman_ic_and_pvalue(xs: list[float], ys: list[float]) -> tuple[float, float, float]:
    n = len(xs)
    if n < 6:
        return 0.0, 0.0, 1.0
    ic = _pearson(_average_ranks(xs), _average_ranks(ys))
    denom = max(1e-9, 1.0 - ic * ic)
    t_stat = ic * math.sqrt(max(1.0, n - 2.0) / denom)
    # Normal two-sided tail approximation (conservative for n >= 15)
    p_val = max(1e-12, min(1.0, math.erfc(abs(t_stat) / math.sqrt(2.0))))
    return round(ic, 4), round(t_stat, 4), round(p_val, 6)


def _welch_pvalue(a: list[float], b: list[float]) -> float:
    na, nb = len(a), len(b)
    if na < 3 or nb < 3:
        return 1.0
    ma = sum(a) / na
    mb = sum(b) / nb
    va = sum((x - ma) ** 2 for x in a) / max(1, na - 1)
    vb = sum((x - mb) ** 2 for x in b) / max(1, nb - 1)
    se = math.sqrt(va / na + vb / nb)
    if se <= 1e-12:
        return 1.0
    z = abs(ma - mb) / se
    return round(max(1e-12, min(1.0, math.erfc(z / math.sqrt(2.0)))), 6)


def _quantile_edges(sorted_vals: list[float], q_bins: int) -> list[float]:
    n = len(sorted_vals)
    if n < 2:
        return []
    edges: list[float] = []
    for i in range(1, q_bins):
        pos = round(i * (n - 1) / q_bins)
        val = sorted_vals[max(0, min(n - 1, pos))]
        if not edges or val > edges[-1] + 1e-12:
            edges.append(val)
    return edges


def _extract_numeric_factor(snap: FeatureSnapshot, factor: str) -> float | None:
    if factor in ALLOWED_FACTOR_KEYS and factor not in _CATEGORICAL_FACTORS:
        v = getattr(snap, factor, None)
        if isinstance(v, (int, float)) and math.isfinite(float(v)):
            return float(v)
        return None
    extra = snap.extra_features_json or {}
    v = extra.get(factor)
    if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(float(v)):
        return float(v)
    return None


def _apply_bh_fdr(items: list[FactorScoreItem], alpha: float) -> list[FactorScoreItem]:
    m = len(items)
    if m == 0:
        return []
    order = sorted(range(m), key=lambda idx: items[idx].p_value)
    q_vals = [1.0] * m
    running_min = 1.0
    for rank_rev in range(m - 1, -1, -1):
        idx = order[rank_rev]
        rank = rank_rev + 1
        raw_q = (m * items[idx].p_value) / rank
        running_min = min(running_min, min(1.0, raw_q))
        q_vals[idx] = round(running_min, 6)

    updated: list[FactorScoreItem] = []
    for idx, it in enumerate(items):
        qv = q_vals[idx]
        updated.append(
            it.model_copy(
                update={
                    "q_value": qv,
                    "fdr_significant": qv <= alpha,
                }
            )
        )
    updated.sort(
        key=lambda x: (
            0 if x.fdr_significant else 1,
            x.q_value,
            -x.effective_abs_ic,
            -abs(x.top_bottom_spread_r),
        )
    )
    return updated


def _eval_rule_subset(
    rows: list[tuple[FeatureSnapshot, float]],
    mask: list[bool],
    *,
    min_bucket: int,
    min_keep: int,
) -> tuple[int, float, float, float, float] | None:
    blocked_rs = [r for (_, r), m in zip(rows, mask) if m]
    kept_rs = [r for (_, r), m in zip(rows, mask) if not m]
    if len(blocked_rs) < min_bucket or len(kept_rs) < min_keep:
        return None
    all_mean = sum(r for _, r in rows) / len(rows)
    blk_mean = sum(blocked_rs) / len(blocked_rs)
    keep_mean = sum(kept_rs) / len(kept_rs)
    if blk_mean >= -0.02 or keep_mean <= all_mean + 0.01:
        return None
    p_val = _welch_pvalue(blocked_rs, kept_rs)
    net_va = -sum(blocked_rs)
    return len(blocked_rs), round(blk_mean, 4), round(keep_mean - all_mean, 4), round(net_va, 4), p_val


def run_factor_mining(req: FactorMiningRequest) -> FactorMiningResponse:
    """Scan all dimensionless + extra factors with quantile binning, directional IC, BH-FDR, and 1D/2D rule mining."""
    assert_no_holdout(req.snapshots)

    min_bucket = max(5, req.min_bucket_samples)
    q_bins = max(3, min(10, req.quantile_bins))
    fdr_alpha = req.fdr_alpha

    executed_rows: list[tuple[FeatureSnapshot, float]] = [
        (s, float(s.r_multiple))
        for s in req.snapshots
        if s.signal_action == "EXECUTED"
        and s.r_multiple is not None
        and math.isfinite(float(s.r_multiple))
    ]
    n_exec = len(executed_rows)
    baseline_exp = round(sum(r for _, r in executed_rows) / n_exec, 4) if n_exec > 0 else 0.0

    # Discover candidate numeric factors (builtin whitelist + safe extra_features_json keys)
    extra_keys: set[str] = set()
    for snap, _ in executed_rows:
        for k, v in (snap.extra_features_json or {}).items():
            if (
                isinstance(k, str)
                and _is_safe_extra_factor(k)
                and k not in ALLOWED_FACTOR_KEYS
                and isinstance(v, (int, float))
                and not isinstance(v, bool)
                and math.isfinite(float(v))
            ):
                extra_keys.add(k)

    numeric_factors = sorted(f for f in ALLOWED_FACTOR_KEYS if f not in _CATEGORICAL_FACTORS) + sorted(extra_keys)
    raw_scores: list[FactorScoreItem] = []

    # 1. Scan numeric factors (all + BUY/SELL directional IC + equal-frequency quantile spread & monotonicity)
    for factor in numeric_factors:
        pairs = [
            (val, r, snap.direction)
            for snap, r in executed_rows
            if (val := _extract_numeric_factor(snap, factor)) is not None
        ]
        if len(pairs) < max(12, min_bucket):
            continue
        xs_all = [p[0] for p in pairs]
        ys_all = [p[1] for p in pairs]
        ic_all, t_all, p_all = _spearman_ic_and_pvalue(xs_all, ys_all)

        buy_pairs = [(x, y) for x, y, d in pairs if d == "BUY"]
        sell_pairs = [(x, y) for x, y, d in pairs if d == "SELL"]
        ic_buy, _, p_buy = (
            _spearman_ic_and_pvalue([p[0] for p in buy_pairs], [p[1] for p in buy_pairs])
            if len(buy_pairs) >= max(8, min_bucket // 2)
            else (None, 0.0, 1.0)
        )
        ic_sell, _, p_sell = (
            _spearman_ic_and_pvalue([p[0] for p in sell_pairs], [p[1] for p in sell_pairs])
            if len(sell_pairs) >= max(8, min_bucket // 2)
            else (None, 0.0, 1.0)
        )

        # Effective p-value accounts for directional asymmetry (Bonferroni-adjusted for 3 views)
        best_dir_p = min(p_all, p_buy, p_sell)
        eff_p = min(1.0, best_dir_p * (3.0 if (ic_buy is not None and ic_sell is not None) else 1.0))
        eff_abs_ic = max(
            abs(ic_all),
            abs(ic_buy) if ic_buy is not None else 0.0,
            abs(ic_sell) if ic_sell is not None else 0.0,
        )
        dir_asym = (
            ic_buy is not None
            and ic_sell is not None
            and ((ic_buy > 0.08 and ic_sell < -0.08) or (ic_buy < -0.08 and ic_sell > 0.08))
        )

        # Equal-frequency quantile bucketing
        sorted_xs = sorted(xs_all)
        edges = _quantile_edges(sorted_xs, q_bins)
        buckets: list[list[float]] = [[] for _ in range(len(edges) + 1)]
        for x, y in zip(xs_all, ys_all):
            b_idx = 0
            while b_idx < len(edges) and x > edges[b_idx]:
                b_idx += 1
            buckets[b_idx].append(y)

        valid_means = [sum(b) / len(b) for b in buckets if len(b) >= max(5, min_bucket // 2)]
        spread_r = round(max(valid_means) - min(valid_means), 4) if len(valid_means) >= 2 else 0.0
        if len(valid_means) >= 2:
            diffs = [valid_means[i + 1] - valid_means[i] for i in range(len(valid_means) - 1)]
            mono = round(sum(1 if d > 0 else (-1 if d < 0 else 0) for d in diffs) / len(diffs), 4)
        else:
            mono = 0.0

        source_kind: Literal["BUILTIN", "EXTRA_JSON"] = "BUILTIN" if factor in ALLOWED_FACTOR_KEYS else "EXTRA_JSON"
        raw_scores.append(
            FactorScoreItem(
                factor=factor,
                source=source_kind,
                kind="numeric",
                sample_count=len(pairs),
                rank_ic=ic_all,
                buy_rank_ic=ic_buy,
                sell_rank_ic=ic_sell,
                effective_abs_ic=round(eff_abs_ic, 4),
                directional_asymmetry=dir_asym,
                t_stat=t_all,
                p_value=round(eff_p, 6),
                q_value=1.0,
                fdr_significant=False,
                top_bottom_spread_r=spread_r,
                monotonicity_score=mono,
                best_bucket_label=f"Q{valid_means.index(max(valid_means)) + 1}" if valid_means else "",
                worst_bucket_label=f"Q{valid_means.index(min(valid_means)) + 1}" if valid_means else "",
            )
        )

    # 2. Scan categorical factors (session_bucket, regime_state)
    for cat_factor in sorted(_CATEGORICAL_FACTORS):
        groups: dict[str, list[float]] = defaultdict(list)
        for snap, r in executed_rows:
            lbl = str(getattr(snap, cat_factor, "") or "UNKNOWN")
            groups[lbl].append(r)
        valid_groups = [(k, vals) for k, vals in groups.items() if len(vals) >= min_bucket]
        if len(valid_groups) < 2:
            continue
        valid_groups.sort(key=lambda kv: sum(kv[1]) / len(kv[1]))
        worst_lbl, worst_vals = valid_groups[0]
        best_lbl, best_vals = valid_groups[-1]
        spread_r = round((sum(best_vals) / len(best_vals)) - (sum(worst_vals) / len(worst_vals)), 4)
        p_val = _welch_pvalue(best_vals, worst_vals)
        raw_scores.append(
            FactorScoreItem(
                factor=cat_factor,
                source="BUILTIN",
                kind="categorical",
                sample_count=sum(len(v) for _, v in valid_groups),
                rank_ic=0.0,
                effective_abs_ic=round(min(1.0, abs(spread_r) / 2.0), 4),
                directional_asymmetry=False,
                t_stat=0.0,
                p_value=p_val,
                q_value=1.0,
                fdr_significant=False,
                top_bottom_spread_r=spread_r,
                monotonicity_score=0.0,
                best_bucket_label=best_lbl,
                worst_bucket_label=worst_lbl,
            )
        )

    ranked_factors = _apply_bh_fdr(raw_scores, fdr_alpha)

    # 3. Mine 1D & 2D shallow interaction rules (distinguishing ALL / BUY / SELL and |x| thresholds)
    min_keep = max(min_bucket, int(n_exec * 0.45))
    mined_rules: list[MinedRuleCandidate] = []
    seen_rule_keys: set[str] = set()

    # 3a. 1D rules across native L2 numeric factors
    top_native_numeric = [
        f.factor for f in ranked_factors if f.factor in _L2_NATIVE_NUMERIC_FACTORS
    ][:10]
    for factor in top_native_numeric:
        vals = sorted(
            v for snap, _ in executed_rows if (v := _extract_numeric_factor(snap, factor)) is not None
        )
        if len(vals) < min_bucket * 2:
            continue
        cut_qs = [0.15, 0.25, 0.35, 0.50, 0.65, 0.75, 0.85]
        thresholds = sorted({round(vals[int(q * (len(vals) - 1))], 4) for q in cut_qs})

        for direction in ("ALL", "BUY", "SELL"):
            dir_rows = [
                (s, r) for s, r in executed_rows if direction == "ALL" or s.direction == direction
            ]
            if len(dir_rows) < min_bucket * 2:
                continue
            dir_min_keep = max(min_bucket, int(len(dir_rows) * 0.45))
            best_cand: MinedRuleCandidate | None = None
            for thr in thresholds:
                for op in (">", "<"):
                    mask = [
                        ((v := _extract_numeric_factor(s, factor)) is not None)
                        and ((v > thr) if op == ">" else (v < thr))
                        for s, _ in dir_rows
                    ]
                    ev = _eval_rule_subset(dir_rows, mask, min_bucket=min_bucket, min_keep=dir_min_keep)
                    if ev is None:
                        continue
                    cnt, blk_r, gain_r, net_va, pv = ev
                    if pv > 0.20:
                        continue
                    cand = MinedRuleCandidate(
                        rule_id=f"r1d_{direction.lower()}_{factor}_{'gt' if op == '>' else 'lt'}",
                        action="BLOCK",
                        direction=direction,
                        conditions=[
                            MinedRuleCondition(
                                feature=factor,
                                op=op,
                                threshold=thr,
                                abs_value=False,
                            )
                        ],
                        matched_count=cnt,
                        matched_expectancy_r=blk_r,
                        expectancy_gain_r=gain_r,
                        net_value_add_r=net_va,
                        p_value=pv,
                        l2_compilable=True,
                        rationale=(
                            f"1D 止血规则 ({direction}): {factor} {op} {thr:.4g} 区间期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，"
                            f"过滤后净增 {net_va:+.2f}R。"
                        ),
                    )
                    if best_cand is None or cand.net_value_add_r > best_cand.net_value_add_r:
                        best_cand = cand
            if best_cand is not None and best_cand.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_cand.rule_id)
                mined_rules.append(best_cand)

        # Symmetric |x| > thr scan for signed features (move_5s_atr_ratio, move_30s_atr_ratio, dist_ema20_atr)
        if factor in _SYMMETRIC_SIGNED_FACTORS:
            abs_vals = sorted(
                abs(v) for snap, _ in executed_rows if (v := _extract_numeric_factor(snap, factor)) is not None
            )
            abs_thrs = sorted({round(abs_vals[int(q * (len(abs_vals) - 1))], 4) for q in (0.65, 0.75, 0.85)})
            best_abs: MinedRuleCandidate | None = None
            for thr in abs_thrs:
                mask = [
                    ((v := _extract_numeric_factor(s, factor)) is not None) and abs(v) > thr
                    for s, _ in executed_rows
                ]
                ev = _eval_rule_subset(executed_rows, mask, min_bucket=min_bucket, min_keep=min_keep)
                if ev is None:
                    continue
                cnt, blk_r, gain_r, net_va, pv = ev
                if pv > 0.20:
                    continue
                cand = MinedRuleCandidate(
                    rule_id=f"r1d_abs_{factor}_gt",
                    action="BLOCK",
                    direction="ALL",
                    conditions=[
                        MinedRuleCondition(
                            feature=factor,
                            op=">",
                            threshold=thr,
                            abs_value=True,
                        )
                    ],
                    matched_count=cnt,
                    matched_expectancy_r=blk_r,
                    expectancy_gain_r=gain_r,
                    net_value_add_r=net_va,
                    p_value=pv,
                    l2_compilable=True,
                    rationale=(
                        f"对称波动止血: |{factor}| > {thr:.4g} 期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，"
                        f"净救回 {net_va:+.2f}R。"
                    ),
                )
                if best_abs is None or cand.net_value_add_r > best_abs.net_value_add_r:
                    best_abs = cand
            if best_abs is not None and best_abs.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_abs.rule_id)
                mined_rules.append(best_abs)

    # 3b. 2D interaction rules (shallow depth-2 AND conjunctions across top 5 native factors)
    top5 = top_native_numeric[:5]
    for i in range(len(top5)):
        for j in range(i + 1, len(top5)):
            fa, fb = top5[i], top5[j]
            va = sorted(v for s, _ in executed_rows if (v := _extract_numeric_factor(s, fa)) is not None)
            vb = sorted(v for s, _ in executed_rows if (v := _extract_numeric_factor(s, fb)) is not None)
            if len(va) < min_bucket * 2 or len(vb) < min_bucket * 2:
                continue
            ta_lo, ta_hi = round(va[int(0.30 * (len(va) - 1))], 4), round(va[int(0.70 * (len(va) - 1))], 4)
            tb_lo, tb_hi = round(vb[int(0.30 * (len(vb) - 1))], 4), round(vb[int(0.70 * (len(vb) - 1))], 4)
            combos: list[tuple[Literal["<", ">"], float, Literal["<", ">"], float]] = [
                (">", ta_hi, ">", tb_hi),
                (">", ta_hi, "<", tb_lo),
                ("<", ta_lo, ">", tb_hi),
                ("<", ta_lo, "<", tb_lo),
            ]
            best_2d: MinedRuleCandidate | None = None
            for opa, ta, opb, tb in combos:
                mask = []
                for s, _ in executed_rows:
                    xa = _extract_numeric_factor(s, fa)
                    xb = _extract_numeric_factor(s, fb)
                    if xa is None or xb is None:
                        mask.append(False)
                    else:
                        ca = (xa > ta) if opa == ">" else (xa < ta)
                        cb = (xb > tb) if opb == ">" else (xb < tb)
                        mask.append(ca and cb)
                ev = _eval_rule_subset(executed_rows, mask, min_bucket=min_bucket, min_keep=min_keep)
                if ev is None:
                    continue
                cnt, blk_r, gain_r, net_va, pv = ev
                if pv > 0.15:
                    continue
                cand = MinedRuleCandidate(
                    rule_id=f"r2d_{fa}_{fb}",
                    action="BLOCK",
                    direction="ALL",
                    conditions=[
                        MinedRuleCondition(feature=fa, op=opa, threshold=ta, abs_value=False),
                        MinedRuleCondition(feature=fb, op=opb, threshold=tb, abs_value=False),
                    ],
                    matched_count=cnt,
                    matched_expectancy_r=blk_r,
                    expectancy_gain_r=gain_r,
                    net_value_add_r=net_va,
                    p_value=pv,
                    l2_compilable=True,
                    rationale=(
                        f"双因子交互止血: ({fa} {opa} {ta:.4g} AND {fb} {opb} {tb:.4g}) "
                        f"期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，净救回 {net_va:+.2f}R。"
                    ),
                )
                if best_2d is None or cand.net_value_add_r > best_2d.net_value_add_r:
                    best_2d = cand
            if best_2d is not None and best_2d.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_2d.rule_id)
                mined_rules.append(best_2d)

    mined_rules.sort(key=lambda r: (r.p_value, -r.net_value_add_r))
    top_rules = mined_rules[: max(1, req.max_rules)]

    # 4. Build directly compilable L2DslRenderRequest from top mined rules (capped at max_mutated_params=3)
    l2_simple: list[L2DslRule] = []
    l2_composite: list[L2CompositeRule] = []
    for rule_cand in top_rules[:3]:
        if not rule_cand.l2_compilable or not rule_cand.conditions:
            continue
        if len(rule_cand.conditions) == 1:
            c = rule_cand.conditions[0]
            l2_simple.append(
                L2DslRule(
                    feature=c.feature,
                    op=c.op,
                    threshold=c.threshold,
                    action=rule_cand.action,
                    direction=rule_cand.direction,
                    abs_value=c.abs_value,
                )
            )
        else:
            l2_composite.append(
                L2CompositeRule(
                    combinator="ALL",
                    action=rule_cand.action,
                    direction=rule_cand.direction,
                    conditions=[
                        L2DslRule(
                            feature=c.feature,
                            op=c.op,
                            threshold=c.threshold,
                            action=rule_cand.action,
                            direction=rule_cand.direction,
                            abs_value=c.abs_value,
                        )
                        for c in rule_cand.conditions
                    ],
                )
            )

    blocked_sessions = ["ROLLOVER"]
    for f in ranked_factors:
        if (
            f.factor == "session_bucket"
            and f.fdr_significant
            and f.worst_bucket_label
            and f.worst_bucket_label not in blocked_sessions
        ):
            blocked_sessions.append(f.worst_bucket_label)

    recommended_l2 = (
        L2DslRenderRequest(
            blocked_sessions=blocked_sessions,
            rules=l2_simple,
            composite_rules=l2_composite,
            preserve_base_params=True,
        )
        if (l2_simple or l2_composite or len(blocked_sessions) > 1)
        else None
    )

    # 5. Shadow filter audit summary
    shadow_rs = [
        float(s.shadow_r_multiple)
        for s in req.snapshots
        if s.signal_action == "FILTERED_BY_SLOT"
        and s.shadow_r_multiple is not None
        and math.isfinite(float(s.shadow_r_multiple))
    ]
    shadow_net_va = round(-sum(shadow_rs), 4) if shadow_rs else None

    sig_count = sum(1 for f in ranked_factors if f.fdr_significant)
    extra_scanned = sum(1 for f in ranked_factors if f.source == "EXTRA_JSON")
    return FactorMiningResponse(
        symbol=req.symbol,
        sample_count=len(req.snapshots),
        executed_count=n_exec,
        baseline_expectancy_r=baseline_exp,
        factors_scanned=len(ranked_factors),
        extra_factors_scanned=extra_scanned,
        fdr_significant_count=sig_count,
        fdr_alpha=fdr_alpha,
        min_bucket_samples=min_bucket,
        shadow_filter_net_value_add_r=shadow_net_va,
        ranked_factors=ranked_factors,
        mined_rules=top_rules,
        recommended_l2_dsl=recommended_l2,
    )
