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
        "ema_slope_m5_atr",
        "rsi14_m5_norm",
        "ret_5bar_m5_atr",
        "atr_m1_m5_ratio",
        "bar_body_ratio_m1",
        "wick_rejection_m1",
        "tick_vol_ratio_60",
    }
)
_SYMMETRIC_SIGNED_FACTORS: frozenset[str] = frozenset(
    {
        "move_5s_atr_ratio",
        "move_30s_atr_ratio",
        "dist_ema20_atr",
        "ema_slope_m5_atr",
        "ret_5bar_m5_atr",
        "bar_body_ratio_m1",
        "wick_rejection_m1",
    }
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
        return 1e-12 if abs(ma - mb) > 1e-9 else 1.0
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
    if factor not in _CATEGORICAL_FACTORS:
        v = getattr(snap, factor, None)
        if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(float(v)):
            return float(v)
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


def _apply_orthogonal_dedup(
    ranked: list[FactorScoreItem],
    executed_rows: list[tuple[FeatureSnapshot, float]],
    *,
    corr_threshold: float = 0.70,
) -> list[FactorScoreItem]:
    """Greedy orthogonal selection: flag lower-ranked numeric factors whose |Spearman corr| > threshold with a kept factor."""
    kept_vectors: list[tuple[str, list[float | None]]] = []
    out: list[FactorScoreItem] = []

    for item in ranked:
        if item.kind != "numeric":
            out.append(item)
            continue
        vec = [_extract_numeric_factor(snap, item.factor) for snap, _ in executed_rows]
        redundant_parent: str | None = None
        for parent_name, parent_vec in kept_vectors:
            xs: list[float] = []
            ys: list[float] = []
            for a, b in zip(vec, parent_vec):
                if a is not None and b is not None:
                    xs.append(a)
                    ys.append(b)
            if len(xs) >= 12:
                corr = abs(_pearson(_average_ranks(xs), _average_ranks(ys)))
                if corr > corr_threshold:
                    redundant_parent = parent_name
                    break
        if redundant_parent is None:
            kept_vectors.append((item.factor, vec))
            out.append(item.model_copy(update={"orthogonal_selected": True, "redundant_with": None}))
        else:
            out.append(
                item.model_copy(update={"orthogonal_selected": False, "redundant_with": redundant_parent})
            )
    return out


def _apply_rule_bh_fdr(rules: list[MinedRuleCandidate], alpha: float) -> list[MinedRuleCandidate]:
    m = len(rules)
    if m == 0:
        return []
    order = sorted(range(m), key=lambda idx: rules[idx].p_value)
    q_vals = [1.0] * m
    running_min = 1.0
    for rank_rev in range(m - 1, -1, -1):
        idx = order[rank_rev]
        rank = rank_rev + 1
        raw_q = (m * rules[idx].p_value) / rank
        running_min = min(running_min, min(1.0, raw_q))
        q_vals[idx] = round(running_min, 6)

    updated = [
        r.model_copy(update={"q_value": q_vals[i], "fdr_significant": q_vals[i] <= alpha})
        for i, r in enumerate(rules)
    ]
    updated.sort(
        key=lambda r: (
            0 if r.confirm_passed else 1,
            0 if r.fdr_significant else 1,
            r.q_value,
            -r.net_value_add_r,
        )
    )
    return updated


def _eval_confirm_fold(
    confirm_rows: list[tuple[FeatureSnapshot, float]],
    mask: list[bool],
) -> tuple[int, float | None, bool]:
    """Verify a rule discovered on the early 65% slice also adds value (or stays non-destructive) on the late 35% Confirm slice."""
    if len(confirm_rows) < 8:
        return 0, None, True
    blocked = [r for (_, r), m in zip(confirm_rows, mask) if m]
    if not blocked:
        return 0, 0.0, False
    va = round(-sum(blocked), 4)
    return len(blocked), va, (va > 0.0)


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

    executed_rows: list[tuple[FeatureSnapshot, float]] = sorted(
        [
            (s, float(s.r_multiple))
            for s in req.snapshots
            if s.signal_action == "EXECUTED"
            and s.r_multiple is not None
            and math.isfinite(float(s.r_multiple))
        ],
        key=lambda pair: pair[0].open_time_utc_ms,
    )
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

        # Equal-frequency quantile bucketing
        sorted_xs = sorted(xs_all)
        edges = _quantile_edges(sorted_xs, q_bins)
        buckets: list[list[float]] = [[] for _ in range(len(edges) + 1)]
        for x, y in zip(xs_all, ys_all):
            b_idx = 0
            while b_idx < len(edges) and x > edges[b_idx]:
                b_idx += 1
            buckets[b_idx].append(y)

        valid_buckets = [b for b in buckets if len(b) >= max(5, min_bucket // 2)]
        valid_means = [sum(b) / len(b) for b in valid_buckets]
        spread_r = round(max(valid_means) - min(valid_means), 4) if len(valid_means) >= 2 else 0.0
        p_quantile = 1.0
        if len(valid_buckets) >= 2:
            best_b = valid_buckets[valid_means.index(max(valid_means))]
            worst_b = valid_buckets[valid_means.index(min(valid_means))]
            p_quantile = _welch_pvalue(best_b, worst_b)
        if len(valid_means) >= 2:
            diffs = [valid_means[i + 1] - valid_means[i] for i in range(len(valid_means) - 1)]
            mono = round(sum(1 if d > 0 else (-1 if d < 0 else 0) for d in diffs) / len(diffs), 4)
        else:
            mono = 0.0

        # Effective p-value captures monotonic directional IC AND non-monotonic U-shape/band quantile spread (Bonferroni adjusted)
        view_ps = [p_all, p_quantile]
        if ic_buy is not None:
            view_ps.append(p_buy)
        if ic_sell is not None:
            view_ps.append(p_sell)
        eff_p = min(1.0, min(view_ps) * float(len(view_ps)))
        eff_abs_ic = max(
            abs(ic_all),
            abs(ic_buy) if ic_buy is not None else 0.0,
            abs(ic_sell) if ic_sell is not None else 0.0,
            min(1.0, abs(spread_r) / 2.5) if p_quantile < 0.05 else 0.0,
        )
        dir_asym = (
            ic_buy is not None
            and ic_sell is not None
            and ((ic_buy > 0.08 and ic_sell < -0.08) or (ic_buy < -0.08 and ic_sell > 0.08))
        )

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

    ranked_factors = _apply_orthogonal_dedup(
        _apply_bh_fdr(raw_scores, fdr_alpha),
        executed_rows,
        corr_threshold=0.70,
    )

    # 3. Mine 1D & 2D shallow interaction rules with chronological Discovery (65%) / Confirm (35%) + Purge/Embargo
    split_idx = max(12, int(n_exec * 0.65)) if n_exec >= 30 else n_exec
    raw_disc_rows = executed_rows[:split_idx]
    raw_conf_rows = executed_rows[split_idx:]
    purged_overlap_count = 0
    if raw_disc_rows and raw_conf_rows and req.embargo_sec > 0:
        boundary_ts = raw_disc_rows[-1][0].open_time_utc_ms
        embargo_ms = req.embargo_sec * 1000
        purged_conf = [
            row for row in raw_conf_rows if row[0].open_time_utc_ms >= boundary_ts + embargo_ms
        ]
        if len(purged_conf) >= 8:
            purged_overlap_count += len(raw_conf_rows) - len(purged_conf)
            conf_rows = purged_conf
        else:
            conf_rows = raw_conf_rows
        purged_disc = [
            row
            for row in raw_disc_rows
            if row[0].close_time_utc_ms is None
            or not conf_rows
            or row[0].close_time_utc_ms <= conf_rows[0][0].open_time_utc_ms
        ]
        if len(purged_disc) >= 12:
            purged_overlap_count += len(raw_disc_rows) - len(purged_disc)
            disc_rows = purged_disc
        else:
            disc_rows = raw_disc_rows
    else:
        disc_rows = raw_disc_rows
        conf_rows = raw_conf_rows
    disc_min_bucket = max(5, min(min_bucket, max(5, int(len(disc_rows) * 0.12))))
    disc_min_keep = max(disc_min_bucket, int(len(disc_rows) * 0.45))

    mined_rules: list[MinedRuleCandidate] = []
    seen_rule_keys: set[str] = set()

    # 3a. 1D rules prioritizing orthogonal native L2 numeric factors to avoid collinear waste
    top_native_numeric = [
        f.factor
        for f in ranked_factors
        if f.factor in _L2_NATIVE_NUMERIC_FACTORS and f.orthogonal_selected
    ][:10]
    if len(top_native_numeric) < 5:
        for f in ranked_factors:
            if f.factor in _L2_NATIVE_NUMERIC_FACTORS and f.factor not in top_native_numeric:
                top_native_numeric.append(f.factor)
            if len(top_native_numeric) >= 10:
                break

    for factor in top_native_numeric:
        vals = sorted(
            v for snap, _ in disc_rows if (v := _extract_numeric_factor(snap, factor)) is not None
        )
        if len(vals) < disc_min_bucket * 2:
            continue
        cut_qs = [0.15, 0.25, 0.35, 0.50, 0.65, 0.75, 0.85]
        thresholds = sorted({round(vals[int(q * (len(vals) - 1))], 4) for q in cut_qs})

        for direction in ("ALL", "BUY", "SELL"):
            dir_disc = [
                (s, r) for s, r in disc_rows if direction == "ALL" or s.direction == direction
            ]
            dir_conf = [
                (s, r) for s, r in conf_rows if direction == "ALL" or s.direction == direction
            ]
            if len(dir_disc) < disc_min_bucket * 2:
                continue
            dir_min_keep = max(disc_min_bucket, int(len(dir_disc) * 0.45))
            best_cand: MinedRuleCandidate | None = None
            for thr in thresholds:
                for op in (">", "<"):
                    mask_disc = [
                        ((v := _extract_numeric_factor(s, factor)) is not None)
                        and ((v > thr) if op == ">" else (v < thr))
                        for s, _ in dir_disc
                    ]
                    ev = _eval_rule_subset(dir_disc, mask_disc, min_bucket=disc_min_bucket, min_keep=dir_min_keep)
                    if ev is None:
                        continue
                    cnt, blk_r, gain_r, net_va, pv = ev
                    if pv > 0.20:
                        continue
                    mask_conf = [
                        ((v := _extract_numeric_factor(s, factor)) is not None)
                        and ((v > thr) if op == ">" else (v < thr))
                        for s, _ in dir_conf
                    ]
                    conf_cnt, conf_va, conf_ok = _eval_confirm_fold(dir_conf, mask_conf)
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
                        confirm_matched_count=conf_cnt,
                        confirm_value_add_r=conf_va,
                        confirm_passed=conf_ok,
                        l2_compilable=True,
                        rationale=(
                            f"1D 止血规则 ({direction}): {factor} {op} {thr:.4g} 区间期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，"
                            f"过滤后净增 {net_va:+.2f}R"
                            + (f"，Confirm 折净增 {conf_va:+.2f}R ({'通过' if conf_ok else '衰减'})。" if conf_va is not None else "。")
                        ),
                    )
                    if best_cand is None or (
                        (cand.confirm_passed and not best_cand.confirm_passed)
                        or (cand.confirm_passed == best_cand.confirm_passed and cand.net_value_add_r > best_cand.net_value_add_r)
                    ):
                        best_cand = cand
            if best_cand is not None and best_cand.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_cand.rule_id)
                mined_rules.append(best_cand)

        # Symmetric |x| > thr scan for signed features
        if factor in _SYMMETRIC_SIGNED_FACTORS:
            abs_vals = sorted(
                abs(v) for snap, _ in disc_rows if (v := _extract_numeric_factor(snap, factor)) is not None
            )
            abs_thrs = sorted({round(abs_vals[int(q * (len(abs_vals) - 1))], 4) for q in (0.65, 0.75, 0.85)})
            best_abs: MinedRuleCandidate | None = None
            for thr in abs_thrs:
                mask_disc = [
                    ((v := _extract_numeric_factor(s, factor)) is not None) and abs(v) > thr
                    for s, _ in disc_rows
                ]
                ev = _eval_rule_subset(disc_rows, mask_disc, min_bucket=disc_min_bucket, min_keep=disc_min_keep)
                if ev is None:
                    continue
                cnt, blk_r, gain_r, net_va, pv = ev
                if pv > 0.20:
                    continue
                mask_conf = [
                    ((v := _extract_numeric_factor(s, factor)) is not None) and abs(v) > thr
                    for s, _ in conf_rows
                ]
                conf_cnt, conf_va, conf_ok = _eval_confirm_fold(conf_rows, mask_conf)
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
                    rule_kind="1D_ABS",
                    confirm_matched_count=conf_cnt,
                    confirm_value_add_r=conf_va,
                    confirm_passed=conf_ok,
                    l2_compilable=True,
                    rationale=(
                        f"对称波动止血: |{factor}| > {thr:.4g} 期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，"
                        f"净救回 {net_va:+.2f}R。"
                    ),
                )
                if best_abs is None or (
                    (cand.confirm_passed and not best_abs.confirm_passed)
                    or (cand.confirm_passed == best_abs.confirm_passed and cand.net_value_add_r > best_abs.net_value_add_r)
                ):
                    best_abs = cand
            if best_abs is not None and best_abs.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_abs.rule_id)
                mined_rules.append(best_abs)

        # Non-monotonic 1D middle-band toxicity scan (lo <= x <= hi) for dead-zone / U-shaped bleeders
        band_pairs = ((0.20, 0.55), (0.30, 0.70), (0.45, 0.80))
        best_band: MinedRuleCandidate | None = None
        for q_lo, q_hi in band_pairs:
            lo_thr = round(vals[int(q_lo * (len(vals) - 1))], 4)
            hi_thr = round(vals[int(q_hi * (len(vals) - 1))], 4)
            if hi_thr <= lo_thr + 1e-6:
                continue
            mask_disc = [
                ((v := _extract_numeric_factor(s, factor)) is not None) and (lo_thr <= v <= hi_thr)
                for s, _ in disc_rows
            ]
            ev = _eval_rule_subset(disc_rows, mask_disc, min_bucket=disc_min_bucket, min_keep=disc_min_keep)
            if ev is None:
                continue
            cnt, blk_r, gain_r, net_va, pv = ev
            if pv > 0.15:
                continue
            mask_conf = [
                ((v := _extract_numeric_factor(s, factor)) is not None) and (lo_thr <= v <= hi_thr)
                for s, _ in conf_rows
            ]
            conf_cnt, conf_va, conf_ok = _eval_confirm_fold(conf_rows, mask_conf)
            cand = MinedRuleCandidate(
                rule_id=f"r1d_band_{factor}",
                action="BLOCK",
                direction="ALL",
                conditions=[
                    MinedRuleCondition(feature=factor, op=">=", threshold=lo_thr, abs_value=False),
                    MinedRuleCondition(feature=factor, op="<=", threshold=hi_thr, abs_value=False),
                ],
                matched_count=cnt,
                matched_expectancy_r=blk_r,
                expectancy_gain_r=gain_r,
                net_value_add_r=net_va,
                p_value=pv,
                rule_kind="1D_BAND",
                confirm_matched_count=conf_cnt,
                confirm_value_add_r=conf_va,
                confirm_passed=conf_ok,
                l2_compilable=True,
                rationale=(
                    f"非单调区间止血: {lo_thr:.4g} <= {factor} <= {hi_thr:.4g} 死水区间期望 {blk_r:+.3f}R "
                    f"(n={cnt}, p={pv:.3f})，净救回 {net_va:+.2f}R。"
                ),
            )
            if best_band is None or (
                (cand.confirm_passed and not best_band.confirm_passed)
                or (cand.confirm_passed == best_band.confirm_passed and cand.net_value_add_r > best_band.net_value_add_r)
            ):
                best_band = cand
        if best_band is not None and best_band.rule_id not in seen_rule_keys:
            seen_rule_keys.add(best_band.rule_id)
            mined_rules.append(best_band)

    # 3b. 2D interaction rules (shallow depth-2 AND conjunctions across top 5 orthogonal native factors)
    top5 = top_native_numeric[:5]
    for i in range(len(top5)):
        for j in range(i + 1, len(top5)):
            fa, fb = top5[i], top5[j]
            va = sorted(v for s, _ in disc_rows if (v := _extract_numeric_factor(s, fa)) is not None)
            vb = sorted(v for s, _ in disc_rows if (v := _extract_numeric_factor(s, fb)) is not None)
            if len(va) < disc_min_bucket * 2 or len(vb) < disc_min_bucket * 2:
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
                def _mask_2d(rows_slice: list[tuple[FeatureSnapshot, float]], _fa: str = fa, _fb: str = fb, _opa: str = opa, _ta: float = ta, _opb: str = opb, _tb: float = tb) -> list[bool]:
                    m_out: list[bool] = []
                    for s, _ in rows_slice:
                        xa = _extract_numeric_factor(s, _fa)
                        xb = _extract_numeric_factor(s, _fb)
                        if xa is None or xb is None:
                            m_out.append(False)
                        else:
                            ca = (xa > _ta) if _opa == ">" else (xa < _ta)
                            cb = (xb > _tb) if _opb == ">" else (xb < _tb)
                            m_out.append(ca and cb)
                    return m_out

                ev = _eval_rule_subset(disc_rows, _mask_2d(disc_rows), min_bucket=disc_min_bucket, min_keep=disc_min_keep)
                if ev is None:
                    continue
                cnt, blk_r, gain_r, net_va, pv = ev
                if pv > 0.15:
                    continue
                conf_cnt, conf_va, conf_ok = _eval_confirm_fold(conf_rows, _mask_2d(conf_rows))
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
                    rule_kind="2D_INTERACTION",
                    confirm_matched_count=conf_cnt,
                    confirm_value_add_r=conf_va,
                    confirm_passed=conf_ok,
                    l2_compilable=True,
                    rationale=(
                        f"双因子交互止血: ({fa} {opa} {ta:.4g} AND {fb} {opb} {tb:.4g}) "
                        f"期望 {blk_r:+.3f}R (n={cnt}, p={pv:.3f})，净救回 {net_va:+.2f}R。"
                    ),
                )
                if best_2d is None or (
                    (cand.confirm_passed and not best_2d.confirm_passed)
                    or (cand.confirm_passed == best_2d.confirm_passed and cand.net_value_add_r > best_2d.net_value_add_r)
                ):
                    best_2d = cand
            if best_2d is not None and best_2d.rule_id not in seen_rule_keys:
                seen_rule_keys.add(best_2d.rule_id)
                mined_rules.append(best_2d)

    mined_rules = _apply_rule_bh_fdr(mined_rules, fdr_alpha)
    top_rules = mined_rules[: max(1, req.max_rules)]

    # 4. Build directly compilable L2DslRenderRequest prioritizing confirm-passed & FDR-significant orthogonal rules (<= 3)
    l2_simple: list[L2DslRule] = []
    l2_composite: list[L2CompositeRule] = []
    used_features: set[str] = set()
    preferred_rules = (
        [r for r in top_rules if r.confirm_passed and r.fdr_significant]
        or [r for r in top_rules if r.confirm_passed]
        or top_rules
    )
    for rule_cand in preferred_rules:
        if (len(l2_simple) + len(l2_composite)) >= 3:
            break
        if not rule_cand.l2_compilable or not rule_cand.conditions:
            continue
        cond_feats = {c.feature for c in rule_cand.conditions}
        if cond_feats & used_features:
            continue
        used_features.update(cond_feats)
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
        purged_overlap_count=purged_overlap_count,
        shadow_filter_net_value_add_r=shadow_net_va,
        ranked_factors=ranked_factors,
        mined_rules=top_rules,
        recommended_l2_dsl=recommended_l2,
    )
