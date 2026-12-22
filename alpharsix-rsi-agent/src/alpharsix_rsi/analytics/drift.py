from __future__ import annotations

import math
from typing import Literal

from alpharsix_rsi.domain.schemas import DriftEvaluateRequest, DriftEvaluateResponse


def compute_psi(expected: list[float], actual: list[float], bins: int = 10) -> float:
    """Population Stability Index (PSI) between OOS baseline feature distribution and live/demo window."""
    exp = [float(v) for v in expected if math.isfinite(float(v))]
    act = [float(v) for v in actual if math.isfinite(float(v))]
    if len(exp) < 5 or len(act) < 5:
        return 0.0

    lo = min(min(exp), min(act))
    hi = max(max(exp), max(act))
    if abs(hi - lo) < 1e-9:
        return 0.0

    distinct_exp = len(set(exp))
    k = max(2, min(bins, 20, max(2, distinct_exp // 2)))
    step = (hi - lo) / k
    exp_counts = [0] * k
    act_counts = [0] * k
    for v in exp:
        idx = min(k - 1, max(0, int((v - lo) / step)))
        exp_counts[idx] += 1
    for v in act:
        idx = min(k - 1, max(0, int((v - lo) / step)))
        act_counts[idx] += 1

    eps = 1e-6
    psi = 0.0
    n_exp = len(exp)
    n_act = len(act)
    for e_cnt, a_cnt in zip(exp_counts, act_counts):
        p = max(eps, e_cnt / n_exp)
        q = max(eps, a_cnt / n_act)
        psi += (q - p) * math.log(q / p)
    return round(max(0.0, psi), 4)


def compute_cusum_decay(live_r_series: list[float], oos_baseline_r: float, slack_k: float = 0.10) -> float:
    """One-sided downward CUSUM statistic tracking cumulative expectancy decay below OOS baseline."""
    s = 0.0
    max_s = 0.0
    for raw in live_r_series:
        if not math.isfinite(float(raw)):
            continue
        shortfall = (oos_baseline_r - float(raw)) - slack_k
        s = max(0.0, s + shortfall)
        max_s = max(max_s, s)
    return round(max_s, 4)


def evaluate_drift_radar(req: DriftEvaluateRequest) -> DriftEvaluateResponse:
    """Evaluate online Demo/Live drift (PSI + CUSUM + slippage overrun); never mutates live EA."""
    live_rs = [float(r) for r in req.live_r_multiples if math.isfinite(float(r))]
    n = len(live_rs)
    live_exp = round(sum(live_rs) / n, 4) if n > 0 else 0.0
    psi = compute_psi(req.baseline_feature_values, req.live_feature_values)
    cusum = compute_cusum_decay(live_rs, req.oos_baseline_expectancy_r)

    if req.expected_slippage_pips > 1e-6 and req.live_avg_slippage_pips is not None:
        slip_ratio = round(max(0.0, req.live_avg_slippage_pips / req.expected_slippage_pips), 4)
    else:
        slip_ratio = 1.0

    reasons: list[str] = []
    state: Literal["HEALTHY", "WARN", "RETIRE_SUGGESTED"] = "HEALTHY"

    if psi >= 0.25:
        state = "RETIRE_SUGGESTED"
        reasons.append(f"特征分布严重偏移 PSI={psi:.3f} >= 0.25")
    elif psi >= 0.10:
        state = "WARN"
        reasons.append(f"特征分布轻度偏移 PSI={psi:.3f} >= 0.10")

    if cusum >= 4.0:
        state = "RETIRE_SUGGESTED"
        reasons.append(f"CUSUM 期望衰退触发红线 ({cusum:.2f} >= 4.0)")
    elif cusum >= 2.0 and state == "HEALTHY":
        state = "WARN"
        reasons.append(f"CUSUM 期望衰退预警 ({cusum:.2f} >= 2.0)")

    if slip_ratio >= 1.8:
        state = "RETIRE_SUGGESTED"
        reasons.append(f"实盘滑点超限率 {slip_ratio:.2f}x >= 1.80x")
    elif slip_ratio >= 1.3 and state == "HEALTHY":
        state = "WARN"
        reasons.append(f"实盘滑点偏高 {slip_ratio:.2f}x >= 1.30x")

    if n >= 30 and req.oos_baseline_expectancy_r > 0 and live_exp < 0:
        state = "RETIRE_SUGGESTED"
        reasons.append(f"近 {n} 笔实盘期望转负 ({live_exp:+.3f}R vs OOS 基准 {req.oos_baseline_expectancy_r:+.3f}R)")

    if state == "RETIRE_SUGGESTED":
        action = "建议人工暂停/退役并排队离线再进化（红线：严禁自动热改实盘）。"
    elif state == "WARN":
        action = "建议密切观察后续 15–20 笔成交与券商点差滑点，暂不自动调整。"
    else:
        action = "实盘/模拟表现与 OOS 基准一致，继续只读观察。"

    return DriftEvaluateResponse(
        window_trades=n,
        psi_score=psi,
        cusum_stat=cusum,
        live_expectancy_r=live_exp,
        oos_baseline_expectancy_r=req.oos_baseline_expectancy_r,
        slippage_overrun_ratio=slip_ratio,
        drift_state=state,
        reasons=reasons,
        recommended_action=action,
        auto_live_change_allowed=False,
    )
