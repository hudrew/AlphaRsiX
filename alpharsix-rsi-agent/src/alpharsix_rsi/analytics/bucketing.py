from __future__ import annotations

import math
import statistics
from collections import defaultdict
from typing import Literal

from alpharsix_rsi.domain.exceptions import UnsupportedFactorError
from alpharsix_rsi.domain.policies import ALLOWED_FACTOR_KEYS, LOW_SAMPLE_CELL_THRESHOLD
from alpharsix_rsi.domain.schemas import (
    AttributionSummary,
    BucketStats,
    FeatureSnapshot,
    HeatmapCell,
    HeatmapResponse,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_no_holdout

SESSION_ORDER = ["ASIA", "LONDON_OPEN", "LONDON_CORE", "NY_OVERLAP", "NY_LATE", "ROLLOVER"]


def compute_summary(snapshots: list[FeatureSnapshot]) -> AttributionSummary:
    assert_no_holdout(snapshots)
    executed = [s for s in snapshots if s.signal_action == "EXECUTED"]
    filtered = [s for s in snapshots if s.signal_action != "EXECUTED"]

    profits = [float(s.net_profit_usd or 0.0) for s in executed]
    rs = [float(s.r_multiple) for s in executed if s.r_multiple is not None and math.isfinite(float(s.r_multiple))]
    n = len(executed)
    wins = [p for p in profits if p > 0]
    losses = [p for p in profits if p < 0]

    gross_win = sum(wins)
    gross_loss = abs(sum(losses))
    pf = round(gross_win / gross_loss, 4) if gross_loss > 1e-9 else (9.99 if gross_win > 0 else 0.0)
    win_rate = round(len(wins) / n, 4) if n > 0 else 0.0
    net_profit = round(sum(profits), 2)
    exp_usd = round(net_profit / n, 2) if n > 0 else 0.0
    exp_r = round(sum(rs) / len(rs), 4) if rs else 0.0
    avg_win = round(gross_win / len(wins), 2) if wins else 0.0
    avg_loss = round(gross_loss / len(losses), 2) if losses else 0.0
    payoff = round(avg_win / avg_loss, 4) if avg_loss > 1e-9 else 0.0

    # Max drawdown in chronological order
    eq = 0.0
    peak = 0.0
    max_dd = 0.0
    for s in sorted(executed, key=lambda item: item.open_time_utc_ms):
        eq += float(s.net_profit_usd or 0.0)
        peak = max(peak, eq)
        dd = peak - eq
        max_dd = max(max_dd, dd)

    slips = [s.expected_slippage_pips for s in executed if s.expected_slippage_pips is not None]
    avg_slip = round(sum(slips) / len(slips), 4) if slips else None

    live_slips = [
        s.expected_slippage_pips
        for s in executed
        if s.run_mode == "LIVE" and s.expected_slippage_pips is not None
    ]
    bt_slips = [
        s.expected_slippage_pips
        for s in executed
        if s.run_mode == "BACKTEST" and s.expected_slippage_pips is not None
    ]
    drift_delta = (
        round((sum(live_slips) / len(live_slips)) - (sum(bt_slips) / len(bt_slips)), 4)
        if live_slips and bt_slips
        else None
    )

    return AttributionSummary(
        sample_count=len(snapshots),
        executed_count=n,
        filtered_count=len(filtered),
        win_rate=win_rate,
        profit_factor=pf,
        net_profit_usd=net_profit,
        expectancy_usd=exp_usd,
        expectancy_r=exp_r,
        max_drawdown_usd=round(max_dd, 2),
        avg_win_usd=avg_win,
        avg_loss_usd=avg_loss,
        payoff_ratio=payoff,
        avg_slippage_pips=avg_slip,
        live_vs_backtest_slippage_delta_pips=drift_delta,
    )


def _extract_factor(snap: FeatureSnapshot, factor: str) -> str | float | None:
    if factor not in ALLOWED_FACTOR_KEYS:
        raise UnsupportedFactorError(f"Factor '{factor}' is not in the dimensionless whitelist.")
    val = getattr(snap, factor, None)
    if val is None and snap.extra_features_json:
        extra_v = snap.extra_features_json.get(factor)
        if isinstance(extra_v, (int, float)) and not isinstance(extra_v, bool):
            return float(extra_v)
        if isinstance(extra_v, str):
            return extra_v
    return val


def _assign_buckets(
    snapshots: list[FeatureSnapshot], factor: str, bins: int
) -> tuple[list[str], list[int]]:
    if factor == "session_bucket":
        labels = [s for s in SESSION_ORDER if any(snap.session_bucket == s for snap in snapshots)]
        extra = sorted({snap.session_bucket for snap in snapshots if snap.session_bucket not in SESSION_ORDER})
        labels.extend(extra)
        if not labels:
            labels = list(SESSION_ORDER)
        idx_map = {lbl: i for i, lbl in enumerate(labels)}
        return labels, [idx_map.get(snap.session_bucket, 0) for snap in snapshots]

    if factor == "hour_utc":
        labels = [f"{h:02d}:00" for h in range(0, 24, max(1, 24 // min(bins, 12)))]
        hour_step = max(1, 24 // len(labels))
        hour_indices = [min(snap.hour_utc // hour_step, len(labels) - 1) for snap in snapshots]
        return labels, hour_indices

    if factor == "weekday_utc":
        names = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"]
        present = sorted({snap.weekday_utc for snap in snapshots}) or [1, 2, 3, 4, 5]
        labels = [names[d - 1] for d in present if 1 <= d <= 7]
        day_idx_map = {d: i for i, d in enumerate(present)}
        return labels, [day_idx_map.get(snap.weekday_utc, 0) for snap in snapshots]

    if factor == "regime_state":
        labels = sorted({snap.regime_state or "UNKNOWN" for snap in snapshots}) or ["UNKNOWN"]
        idx_map = {lbl: i for i, lbl in enumerate(labels)}
        return labels, [idx_map.get(snap.regime_state or "UNKNOWN", 0) for snap in snapshots]

    # Numeric quantile / equal-width bucketing with isolated trailing "N/A" bucket for missing values
    raw_vals: list[float | None] = []
    numeric_vals: list[float] = []
    has_missing = False
    for snap in snapshots:
        v = _extract_factor(snap, factor)
        if isinstance(v, (int, float)) and math.isfinite(float(v)):
            fv = float(v)
            raw_vals.append(fv)
            numeric_vals.append(fv)
        else:
            raw_vals.append(None)
            has_missing = True

    if not numeric_vals:
        return ["N/A"], [0 for _ in snapshots]

    lo = min(numeric_vals)
    hi = max(numeric_vals)
    if abs(hi - lo) < 1e-9:
        labels = [f"{lo:.2f}"]
        if has_missing:
            labels.append("N/A")
        na_idx = len(labels) - 1
        return labels, [na_idx if v is None else 0 for v in raw_vals]

    bin_step = (hi - lo) / bins
    edges = [lo + i * bin_step for i in range(bins + 1)]
    labels = [f"[{edges[i]:.2f}, {edges[i + 1]:.2f}]" for i in range(bins)]
    na_idx = -1
    if has_missing:
        na_idx = len(labels)
        labels.append("N/A")
    num_indices: list[int] = []
    for opt_fv in raw_vals:
        if opt_fv is None:
            num_indices.append(na_idx)
        else:
            idx = int((opt_fv - lo) / bin_step)
            num_indices.append(min(max(idx, 0), bins - 1))
    return labels, num_indices


def _calc_group_stats(
    items: list[FeatureSnapshot], *, use_shadow: bool = False
) -> tuple[float, float, float, float, float, float, float]:
    n = len(items)
    if n == 0:
        return 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0
    if use_shadow:
        rs = [
            float(s.shadow_r_multiple)
            for s in items
            if s.shadow_r_multiple is not None and math.isfinite(float(s.shadow_r_multiple))
        ]
        profits = [r * 100.0 for r in rs]
    else:
        profits = [float(s.net_profit_usd or 0.0) for s in items]
        rs = [
            float(s.r_multiple)
            for s in items
            if s.r_multiple is not None and math.isfinite(float(s.r_multiple))
        ]
    wins = [p for p in profits if p > 0]
    losses = [p for p in profits if p < 0]
    gross_win = sum(wins)
    gross_loss = abs(sum(losses))
    pf = round(gross_win / gross_loss, 4) if gross_loss > 1e-9 else (9.99 if gross_win > 0 else 0.0)
    win_denom = len(profits) if use_shadow else n
    win_rate = round(len(wins) / win_denom, 4) if win_denom > 0 else 0.0
    exp_usd = round(sum(profits) / win_denom, 2) if win_denom > 0 else 0.0
    r_cnt = len(rs)
    exp_r = round(sum(rs) / r_cnt, 4) if r_cnt > 0 else 0.0
    median_r = round(statistics.median(rs), 4) if r_cnt > 0 else 0.0
    if r_cnt > 1:
        se = statistics.stdev(rs) / math.sqrt(r_cnt)
        ci_low = round(exp_r - 1.96 * se, 4)
        ci_high = round(exp_r + 1.96 * se, 4)
    else:
        ci_low = exp_r
        ci_high = exp_r
    return exp_r, exp_usd, pf, win_rate, median_r, ci_low, ci_high


def compute_heatmap(
    snapshots: list[FeatureSnapshot],
    x_factor: str,
    y_factor: str,
    bins: int = 5,
    metric: Literal["expectancy_r", "expectancy_usd", "profit_factor", "win_rate", "count"] = "expectancy_r",
) -> HeatmapResponse:
    assert_no_holdout(snapshots)
    if x_factor not in ALLOWED_FACTOR_KEYS:
        raise UnsupportedFactorError(f"Unsupported x_factor: {x_factor}")
    if y_factor not in ALLOWED_FACTOR_KEYS:
        raise UnsupportedFactorError(f"Unsupported y_factor: {y_factor}")

    executed = [s for s in snapshots if s.signal_action == "EXECUTED"]
    use_shadow = False
    target = executed
    if not executed and snapshots and all(s.signal_action == "FILTERED_BY_SLOT" for s in snapshots):
        target = [s for s in snapshots if s.signal_action == "FILTERED_BY_SLOT"]
        use_shadow = True

    x_labels, x_indices = _assign_buckets(target, x_factor, bins)
    y_labels, y_indices = _assign_buckets(target, y_factor, bins)

    grid: dict[tuple[int, int], list[FeatureSnapshot]] = defaultdict(list)
    x_groups: dict[int, list[FeatureSnapshot]] = defaultdict(list)
    for snap, xi, yi in zip(target, x_indices, y_indices):
        grid[(xi, yi)].append(snap)
        x_groups[xi].append(snap)

    cells: list[HeatmapCell] = []
    for xi, xl in enumerate(x_labels):
        for yi, yl in enumerate(y_labels):
            bucket = grid.get((xi, yi), [])
            cnt = len(bucket)
            exp_r, exp_usd, pf, win_rate, median_r, ci_low, ci_high = _calc_group_stats(
                bucket, use_shadow=use_shadow
            )
            metric_map = {
                "expectancy_r": exp_r,
                "expectancy_usd": exp_usd,
                "profit_factor": pf,
                "win_rate": round(win_rate * 100.0, 2),
                "count": float(cnt),
            }
            cells.append(
                HeatmapCell(
                    x_index=xi,
                    y_index=yi,
                    x_label=xl,
                    y_label=yl,
                    count=cnt,
                    low_sample=cnt < LOW_SAMPLE_CELL_THRESHOLD,
                    metric_value=metric_map[metric],
                    expectancy_r=exp_r,
                    expectancy_usd=exp_usd,
                    profit_factor=pf,
                    win_rate=win_rate,
                    median_r=median_r,
                    ci95_low_r=ci_low,
                    ci95_high_r=ci_high,
                )
            )

    x_series: list[BucketStats] = []
    for xi, xl in enumerate(x_labels):
        bucket = x_groups.get(xi, [])
        cnt = len(bucket)
        exp_r, exp_usd, pf, win_rate, _, _, _ = _calc_group_stats(bucket, use_shadow=use_shadow)
        slips = [s.expected_slippage_pips for s in bucket if s.expected_slippage_pips is not None]
        avg_slip = round(sum(slips) / len(slips), 4) if slips else None
        x_series.append(
            BucketStats(
                label=xl,
                count=cnt,
                low_sample=cnt < LOW_SAMPLE_CELL_THRESHOLD,
                expectancy_r=exp_r,
                expectancy_usd=exp_usd,
                profit_factor=pf,
                win_rate=win_rate,
                avg_slippage_pips=avg_slip,
            )
        )

    return HeatmapResponse(
        x_factor=x_factor,
        y_factor=y_factor,
        metric=metric,
        low_sample_threshold=LOW_SAMPLE_CELL_THRESHOLD,
        x_labels=x_labels,
        y_labels=y_labels,
        cells=cells,
        x_series=x_series,
        value_source="SHADOW" if use_shadow else "EXECUTED",
    )
