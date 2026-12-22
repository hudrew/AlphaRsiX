from __future__ import annotations

import math
import random

from alpharsix_rsi.domain.schemas import MonteCarloRequest, MonteCarloResponse


def _quantile(sorted_vals: list[float], q: float) -> float:
    if not sorted_vals:
        return 0.0
    if len(sorted_vals) == 1:
        return round(sorted_vals[0], 4)
    pos = q * (len(sorted_vals) - 1)
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return round(sorted_vals[lo], 4)
    frac = pos - lo
    return round(sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac, 4)


def run_monte_carlo_bootstrap(req: MonteCarloRequest) -> MonteCarloResponse:
    """1,000x block bootstrap path resampling + random missed-fill injection."""
    returns = [float(r) for r in req.oos_trade_returns_pct if math.isfinite(float(r))]
    n = len(returns)
    if n == 0:
        return MonteCarloResponse(
            iterations=req.iterations,
            sample_trades=0,
            block_size=req.block_size,
            missed_fill_prob=req.missed_fill_prob,
            dd50_pct=0.0,
            dd95_pct=0.0,
            dd99_pct=0.0,
            max_dd_pct=0.0,
            daily_loss_breach_prob=0.0,
            prob_profitable=0.0,
            recommended_risk_per_trade_pct=0.0,
        )

    rng = random.Random(req.seed)
    block = max(1, min(req.block_size, n))
    num_blocks = max(1, math.ceil(n / block))
    trades_per_day = max(1, req.approx_trades_per_day)

    max_dds: list[float] = []
    breach_runs = 0
    profitable_runs = 0

    for _ in range(req.iterations):
        sampled: list[float] = []
        for _b in range(num_blocks):
            start = rng.randrange(0, n)
            for offset in range(block):
                if len(sampled) >= n:
                    break
                if req.missed_fill_prob > 0.0 and rng.random() < req.missed_fill_prob:
                    continue
                sampled.append(returns[(start + offset) % n])

        equity = 0.0
        peak = 0.0
        max_dd = 0.0
        daily_pnl = 0.0
        day_breached = False

        for idx, r in enumerate(sampled):
            equity += r
            if equity > peak:
                peak = equity
            dd = peak - equity
            if dd > max_dd:
                max_dd = dd

            daily_pnl += r
            if daily_pnl <= -abs(req.daily_loss_limit_pct):
                day_breached = True
            if (idx + 1) % trades_per_day == 0:
                daily_pnl = 0.0

        max_dds.append(max_dd)
        if day_breached:
            breach_runs += 1
        if equity > 0.0:
            profitable_runs += 1

    max_dds.sort()
    dd50 = _quantile(max_dds, 0.50)
    dd95 = _quantile(max_dds, 0.95)
    dd99 = _quantile(max_dds, 0.99)
    worst_dd = round(max_dds[-1], 4)

    # Scale recommended per-trade risk so DD99 stays within target_dd99_pct
    if dd99 > 1e-6:
        rec_risk = round(min(2.0, max(0.10, req.base_risk_per_trade_pct * (req.target_dd99_pct / dd99))), 4)
    else:
        rec_risk = round(req.base_risk_per_trade_pct, 4)

    return MonteCarloResponse(
        iterations=req.iterations,
        sample_trades=n,
        block_size=block,
        missed_fill_prob=req.missed_fill_prob,
        dd50_pct=dd50,
        dd95_pct=dd95,
        dd99_pct=dd99,
        max_dd_pct=worst_dd,
        daily_loss_breach_prob=round(breach_runs / req.iterations, 4),
        prob_profitable=round(profitable_runs / req.iterations, 4),
        recommended_risk_per_trade_pct=rec_risk,
    )
