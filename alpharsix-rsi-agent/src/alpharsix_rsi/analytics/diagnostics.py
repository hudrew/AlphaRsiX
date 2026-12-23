from __future__ import annotations

import math
from collections.abc import Sequence

from alpharsix_rsi.domain.policies import LOW_SAMPLE_CELL_THRESHOLD
from alpharsix_rsi.domain.schemas import (
    EventWindowStats,
    ExitDiagnosticsResponse,
    FeatureSnapshot,
    FilterValueAddStats,
    MfeMaePoint,
    MfeMaeStats,
    PercentileSummary,
    ReconcileMatch,
    ReconcileResponse,
)
from alpharsix_rsi.harness.context.holdout_guard import assert_no_holdout


def _quantile(sorted_vals: Sequence[float], q: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return round(sorted_vals[0], 4)
    pos = q * (len(sorted_vals) - 1)
    lo = math.floor(pos)
    hi = math.ceil(pos)
    if lo == hi:
        return round(sorted_vals[lo], 4)
    frac = pos - lo
    return round(sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac, 4)


def _summarize_percentiles(values: Sequence[float]) -> PercentileSummary:
    finite = sorted(float(v) for v in values if v is not None and math.isfinite(float(v)))
    if not finite:
        return PercentileSummary(count=0, mean=0.0, p25=0.0, p50=0.0, p75=0.0, p90=0.0)
    return PercentileSummary(
        count=len(finite),
        mean=round(sum(finite) / len(finite), 4),
        p25=_quantile(finite, 0.25),
        p50=_quantile(finite, 0.50),
        p75=_quantile(finite, 0.75),
        p90=_quantile(finite, 0.90),
    )


def _classify_event_window(snap: FeatureSnapshot) -> str:
    mins_to = snap.mins_to_high_impact_event
    mins_since = snap.mins_since_high_impact_event
    if mins_to is None and mins_since is None:
        return "UNKNOWN"
    if mins_to is not None and 0 <= mins_to <= 30:
        return "PRE_EVENT_30M"
    if mins_since is not None and 0 <= mins_since <= 30:
        return "POST_EVENT_30M"
    if mins_since is not None and 30 < mins_since <= 120:
        return "COOLDOWN_30_120M"
    if mins_to is not None and 30 < mins_to <= 120:
        return "APPROACH_30_120M"
    return "OUTSIDE_120M"


EVENT_WINDOW_ORDER = [
    ("PRE_EVENT_30M", "事件前 [-30m, 0m]"),
    ("POST_EVENT_30M", "事件后 [0m, +30m]"),
    ("COOLDOWN_30_120M", "冷却窗 (+30m, +120m]"),
    ("APPROACH_30_120M", "临近窗 [-120m, -30m)"),
    ("OUTSIDE_120M", "常规时段 (>120m)"),
    ("UNKNOWN", "未关联日历"),
]


def _group_metrics(items: list[FeatureSnapshot]) -> tuple[float, float, float]:
    n = len(items)
    if n == 0:
        return 0.0, 0.0, 0.0
    profits = [float(s.net_profit_usd or 0.0) for s in items]
    rs = [float(s.r_multiple) for s in items if s.r_multiple is not None and math.isfinite(float(s.r_multiple))]
    wins = [p for p in profits if p > 0]
    losses = [p for p in profits if p < 0]
    gross_win = sum(wins)
    gross_loss = abs(sum(losses))
    pf = round(gross_win / gross_loss, 4) if gross_loss > 1e-9 else (9.99 if gross_win > 0 else 0.0)
    win_rate = round(len(wins) / n, 4)
    exp_r = round(sum(rs) / len(rs), 4) if rs else 0.0
    return exp_r, pf, win_rate


def compute_exit_diagnostics(snapshots: list[FeatureSnapshot]) -> ExitDiagnosticsResponse:
    assert_no_holdout(snapshots)

    executed = [s for s in snapshots if s.signal_action == "EXECUTED"]
    filtered = [s for s in snapshots if s.signal_action == "FILTERED_BY_SLOT"]

    all_mfe = [s.mfe_atr for s in executed if s.mfe_atr is not None]
    all_mae = [s.mae_atr for s in executed if s.mae_atr is not None]
    win_mfe = [s.mfe_atr for s in executed if (s.net_profit_usd or 0.0) > 0 and s.mfe_atr is not None]
    win_mae = [s.mae_atr for s in executed if (s.net_profit_usd or 0.0) > 0 and s.mae_atr is not None]
    loss_mfe = [s.mfe_atr for s in executed if (s.net_profit_usd or 0.0) < 0 and s.mfe_atr is not None]
    loss_mae = [s.mae_atr for s in executed if (s.net_profit_usd or 0.0) < 0 and s.mae_atr is not None]

    capture_ratios: list[float] = []
    capture_unit: str = "UNAVAILABLE"
    for s in executed:
        if s.r_multiple is None or not math.isfinite(float(s.r_multiple)):
            continue
        extra = s.extra_features_json or {}
        raw_sl_atr = extra.get("sl_atr")
        raw_mfe_r = extra.get("mfe_r")
        sl_atr = float(raw_sl_atr) if isinstance(raw_sl_atr, (int, float)) and math.isfinite(float(raw_sl_atr)) else None
        mfe_r = float(raw_mfe_r) if isinstance(raw_mfe_r, (int, float)) and math.isfinite(float(raw_mfe_r)) else None

        if sl_atr is not None and sl_atr > 1e-6 and s.mfe_atr is not None and s.mfe_atr > 1e-6:
            realized_atr = float(s.r_multiple) * sl_atr
            ratio = max(-1.0, min(1.0, realized_atr / float(s.mfe_atr)))
            capture_ratios.append(ratio)
            capture_unit = "ATR_NORMALIZED"
        elif mfe_r is not None and mfe_r > 1e-6:
            ratio = max(-1.0, min(1.0, float(s.r_multiple) / mfe_r))
            capture_ratios.append(ratio)
            if capture_unit == "UNAVAILABLE":
                capture_unit = "R_NORMALIZED"

    avg_capture = round(sum(capture_ratios) / len(capture_ratios), 4) if capture_ratios else None
    resolved_unit: str = capture_unit if capture_ratios else "UNAVAILABLE"

    mfe_mae = MfeMaeStats(
        all_mfe_atr=_summarize_percentiles(all_mfe),
        all_mae_atr=_summarize_percentiles(all_mae),
        win_mfe_atr=_summarize_percentiles(win_mfe),
        win_mae_atr=_summarize_percentiles(win_mae),
        loss_mfe_atr=_summarize_percentiles(loss_mfe),
        loss_mae_atr=_summarize_percentiles(loss_mae),
        avg_mfe_capture_ratio=avg_capture,
        mfe_capture_unit=resolved_unit,  # type: ignore[arg-type]
    )

    shadow_rs = [s.shadow_r_multiple for s in filtered if s.shadow_r_multiple is not None]
    shadow_mfes = [s.shadow_mfe_atr for s in filtered if s.shadow_mfe_atr is not None]
    shadow_maes = [s.shadow_mae_atr for s in filtered if s.shadow_mae_atr is not None]
    avoided_losses = sum(1 for r in shadow_rs if r < 0)
    missed_wins = sum(1 for r in shadow_rs if r > 0)
    net_value_add_r = round(-sum(shadow_rs), 4) if shadow_rs else 0.0

    filter_value_add = FilterValueAddStats(
        filtered_count=len(filtered),
        shadow_populated_count=len(shadow_rs),
        avoided_loss_count=avoided_losses,
        missed_win_count=missed_wins,
        avg_shadow_r=round(sum(shadow_rs) / len(shadow_rs), 4) if shadow_rs else None,
        net_value_add_r=net_value_add_r,
        avg_shadow_mfe_atr=round(sum(shadow_mfes) / len(shadow_mfes), 4) if shadow_mfes else None,
        avg_shadow_mae_atr=round(sum(shadow_maes) / len(shadow_maes), 4) if shadow_maes else None,
    )

    buckets: dict[str, list[FeatureSnapshot]] = {code: [] for code, _ in EVENT_WINDOW_ORDER}
    for s in executed:
        buckets[_classify_event_window(s)].append(s)

    event_windows: list[EventWindowStats] = []
    for code, label in EVENT_WINDOW_ORDER:
        items = buckets[code]
        if not items and code == "UNKNOWN":
            continue
        exp_r, pf, win_rate = _group_metrics(items)
        event_windows.append(
            EventWindowStats(
                window_code=code,
                label=label,
                count=len(items),
                low_sample=len(items) < LOW_SAMPLE_CELL_THRESHOLD,
                expectancy_r=exp_r,
                profit_factor=pf,
                win_rate=win_rate,
            )
        )

    scatter_points = [
        MfeMaePoint(
            signal_uid=s.signal_uid,
            mae_atr=round(float(s.mae_atr), 4),
            mfe_atr=round(float(s.mfe_atr), 4),
            r_multiple=round(float(s.r_multiple or 0.0), 4),
            net_profit_usd=round(float(s.net_profit_usd or 0.0), 2),
            is_win=(s.net_profit_usd or 0.0) > 0,
        )
        for s in executed
        if s.mfe_atr is not None and s.mae_atr is not None
    ][:300]

    return ExitDiagnosticsResponse(
        sample_count=len(snapshots),
        executed_count=len(executed),
        filtered_count=len(filtered),
        mfe_mae=mfe_mae,
        filter_value_add=filter_value_add,
        event_windows=event_windows,
        scatter_points=scatter_points,
    )


def compute_reconcile(
    live_snapshots: list[FeatureSnapshot],
    backtest_snapshots: list[FeatureSnapshot],
    tolerance_sec: int = 5,
) -> ReconcileResponse:
    assert_no_holdout(live_snapshots)
    assert_no_holdout(backtest_snapshots)

    tol_ms = max(1, tolerance_sec) * 1000
    live_exec = sorted(
        [s for s in live_snapshots if s.signal_action == "EXECUTED"],
        key=lambda s: s.open_time_utc_ms,
    )
    bt_exec = sorted(
        [s for s in backtest_snapshots if s.signal_action == "EXECUTED"],
        key=lambda s: s.open_time_utc_ms,
    )

    used_bt: set[int] = set()
    matches: list[ReconcileMatch] = []
    unmatched_live: list[str] = []
    bt_left = 0
    bt_len = len(bt_exec)

    for lv in live_exec:
        lv_ts = lv.open_time_utc_ms
        while bt_left < bt_len and bt_exec[bt_left].open_time_utc_ms < lv_ts - tol_ms:
            bt_left += 1
        best_idx: int | None = None
        best_abs_diff = tol_ms + 1
        idx = bt_left
        while idx < bt_len and bt_exec[idx].open_time_utc_ms <= lv_ts + tol_ms:
            if idx not in used_bt:
                bt = bt_exec[idx]
                if bt.symbol.upper() == lv.symbol.upper() and bt.direction == lv.direction:
                    diff = abs(lv_ts - bt.open_time_utc_ms)
                    if diff < best_abs_diff:
                        best_abs_diff = diff
                        best_idx = idx
            idx += 1
        if best_idx is not None:
            used_bt.add(best_idx)
            bt = bt_exec[best_idx]
            slip_delta = (
                round(lv.expected_slippage_pips - bt.expected_slippage_pips, 4)
                if lv.expected_slippage_pips is not None and bt.expected_slippage_pips is not None
                else None
            )
            pnl_delta = (
                round((lv.net_profit_usd or 0.0) - (bt.net_profit_usd or 0.0), 2)
                if lv.net_profit_usd is not None and bt.net_profit_usd is not None
                else None
            )
            r_delta = (
                round((lv.r_multiple or 0.0) - (bt.r_multiple or 0.0), 4)
                if lv.r_multiple is not None and bt.r_multiple is not None
                else None
            )
            matches.append(
                ReconcileMatch(
                    symbol=lv.symbol,
                    direction=lv.direction,
                    live_signal_uid=lv.signal_uid,
                    backtest_signal_uid=bt.signal_uid,
                    live_open_time_utc_ms=lv.open_time_utc_ms,
                    backtest_open_time_utc_ms=bt.open_time_utc_ms,
                    time_delta_ms=lv.open_time_utc_ms - bt.open_time_utc_ms,
                    slippage_delta_pips=slip_delta,
                    pnl_delta_usd=pnl_delta,
                    r_delta=r_delta,
                )
            )
        else:
            unmatched_live.append(lv.signal_uid)

    unmatched_bt = [bt.signal_uid for idx, bt in enumerate(bt_exec) if idx not in used_bt]
    denom = max(len(live_exec), len(bt_exec))
    alignment_rate = round(len(matches) / denom, 4) if denom > 0 else 0.0

    slip_deltas = sorted(m.slippage_delta_pips for m in matches if m.slippage_delta_pips is not None)
    pnl_deltas = [m.pnl_delta_usd for m in matches if m.pnl_delta_usd is not None]
    r_deltas = [m.r_delta for m in matches if m.r_delta is not None]

    return ReconcileResponse(
        tolerance_sec=max(1, tolerance_sec),
        live_count=len(live_exec),
        backtest_count=len(bt_exec),
        matched_count=len(matches),
        live_only_count=len(unmatched_live),
        backtest_only_count=len(unmatched_bt),
        signal_alignment_rate=alignment_rate,
        avg_slippage_delta_pips=round(sum(slip_deltas) / len(slip_deltas), 4) if slip_deltas else None,
        p50_slippage_delta_pips=_quantile(slip_deltas, 0.50) if slip_deltas else None,
        p95_slippage_delta_pips=_quantile(slip_deltas, 0.95) if slip_deltas else None,
        avg_pnl_delta_usd=round(sum(pnl_deltas) / len(pnl_deltas), 2) if pnl_deltas else None,
        avg_r_delta=round(sum(r_deltas) / len(r_deltas), 4) if r_deltas else None,
        matched_pairs=matches[:100],
        unmatched_live_uids=unmatched_live[:50],
        unmatched_backtest_uids=unmatched_bt[:50],
    )
