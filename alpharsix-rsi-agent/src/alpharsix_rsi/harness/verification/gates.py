from __future__ import annotations

import math

from alpharsix_rsi.domain.schemas import GateCheckResult, GatesVerdict, HarnessPolicy


def compute_deflated_penalty(total_trials_n: int, alpha: float = 0.15) -> float:
    n = max(1, total_trials_n)
    return round(1.0 / (1.0 + alpha * math.log(n)), 6)


def compute_trimmed_expectancy(
    oos_trade_returns: list[float],
    trim_fraction: float = 0.02,
    min_trim_count: int = 3,
) -> float:
    """Drop the largest positive outlier trades and return mean expectancy of remaining trades."""
    if not oos_trade_returns:
        return 0.0
    trim_k = max(min_trim_count, math.ceil(len(oos_trade_returns) * trim_fraction))
    if trim_k >= len(oos_trade_returns):
        return 0.0
    sorted_asc = sorted(oos_trade_returns)
    trimmed = sorted_asc[:-trim_k]
    return round(sum(trimmed) / len(trimmed), 6)


def compute_path_smoothness(oos_trade_returns: list[float] | None) -> float:
    """Equity curve linearity R^2 clamped to [0.25, 1.0], aligned with Java fallback."""
    if not oos_trade_returns or len(oos_trade_returns) < 4:
        return 1.0
    curve: list[float] = []
    eq = 0.0
    for r in oos_trade_returns:
        if math.isfinite(r):
            eq += r
            curve.append(eq)
    n = len(curve)
    if n < 4:
        return 1.0
    mean_x = (n - 1) / 2.0
    mean_y = sum(curve) / n
    cov = 0.0
    var_x = 0.0
    var_y = 0.0
    for i, y in enumerate(curve):
        dx = i - mean_x
        dy = y - mean_y
        cov += dx * dy
        var_x += dx * dx
        var_y += dy * dy
    if var_x <= 1e-12 or var_y <= 1e-12:
        return 1.0
    r_val = cov / math.sqrt(var_x * var_y)
    return round(max(0.25, min(1.0, r_val * r_val if r_val > 0 else 0.25)), 6)


def compute_correlation_penalty(
    max_corr_existing: float | None,
    max_allowed_corr: float = 0.70,
) -> float:
    if max_corr_existing is None or max_corr_existing <= max_allowed_corr:
        return 1.0
    if max_corr_existing >= 1.0 or max_allowed_corr >= 1.0:
        return 0.0
    return round(max(0.0, 1.0 - (max_corr_existing - max_allowed_corr) / (1.0 - max_allowed_corr)), 6)


def compute_cost_adjusted_stress(
    oos_trade_returns: list[float],
    extra_cost_r_per_trade: float,
) -> tuple[float, float]:
    """Deterministically replay trade-level OOS returns with extra slippage/spread cost in R units."""
    finite = [float(r) - max(0.0, float(extra_cost_r_per_trade)) for r in oos_trade_returns if math.isfinite(float(r))]
    if not finite:
        return 0.0, 0.0
    exp_r = round(sum(finite) / len(finite), 6)
    gross_win = sum(r for r in finite if r > 0.0)
    gross_loss = abs(sum(r for r in finite if r < 0.0))
    pf = round(gross_win / gross_loss, 4) if gross_loss > 1e-9 else (9.99 if gross_win > 0.0 else 0.0)
    return exp_r, pf


def compute_complexity_penalty(rule_complexity_count: int) -> float:
    """Occam penalty gently discouraging overly complex multi-clause slot rules (>3 atoms)."""
    excess = max(0, int(rule_complexity_count) - 3)
    return round(1.0 / (1.0 + 0.05 * excess), 6)


def compute_fitness_score(
    *,
    oos_calmar: float,
    oos_pf: float,
    wfa_stability: float,
    dd_penalty: float,
    total_trials_n: int,
    alpha: float = 0.15,
    path_smoothness: float = 1.0,
    max_corr_existing: float | None = None,
    max_allowed_corr: float = 0.70,
    rule_complexity_count: int = 1,
) -> tuple[float, float]:
    deflated = compute_deflated_penalty(total_trials_n, alpha)
    corr_penalty = compute_correlation_penalty(max_corr_existing, max_allowed_corr)
    comp_penalty = compute_complexity_penalty(rule_complexity_count)
    raw = (
        max(0.0, oos_calmar)
        * min(max(0.0, oos_pf), 3.0)
        * max(0.0, wfa_stability)
        * max(0.0, dd_penalty)
        * max(0.0, path_smoothness)
        * corr_penalty
        * comp_penalty
    )
    return round(raw * deflated, 6), deflated


def evaluate_four_gates(
    *,
    oos_trades: int,
    is_expectancy: float,
    oos_expectancy: float,
    wfa_profitable_fold_ratio: float,
    stress_expectancy: float,
    stress_pf: float,
    center_fitness: float,
    plateau_neighbor_avg_fitness: float,
    plateau_has_cliff_loss: bool,
    oos_calmar: float,
    oos_pf: float,
    dd_penalty: float,
    total_trials_n: int,
    policy: HarnessPolicy | None = None,
    oos_trade_returns: list[float] | None = None,
    profile_cumulative_trials_n: int | None = None,
    max_corr_existing: float | None = None,
    path_smoothness: float | None = None,
    skip_plateau: bool = False,
    extra_cost_r_per_trade: float = 0.0,
    rule_complexity_count: int = 1,
) -> GatesVerdict:
    p = policy or HarnessPolicy()
    checks: list[GateCheckResult] = []
    reject_code: str | None = None
    reject_detail: str | None = None

    # Gate 1: Sample significance
    g1_ok = oos_trades >= p.min_oos_trades
    checks.append(
        GateCheckResult(
            gate="GATE_MIN_TRADES",
            passed=g1_ok,
            actual=float(oos_trades),
            threshold=float(p.min_oos_trades),
            detail=f"OOS trades={oos_trades} (min {p.min_oos_trades})",
        )
    )
    if not g1_ok and reject_code is None:
        reject_code = "GATE_MIN_TRADES"
        reject_detail = f"Insufficient OOS trades: {oos_trades} < {p.min_oos_trades}"

    # Gate 1b: Outlier-trimmed expectancy (when trade-level OOS returns are provided)
    if oos_trade_returns is not None:
        trimmed_exp = compute_trimmed_expectancy(
            oos_trade_returns,
            trim_fraction=p.trim_top_fraction,
            min_trim_count=p.trim_min_count,
        )
        g_trim_ok = trimmed_exp > 0.0
        checks.append(
            GateCheckResult(
                gate="GATE_TRIMMED_EXPECTANCY",
                passed=g_trim_ok,
                actual=trimmed_exp,
                threshold=0.0,
                detail=f"Trimmed OOS expectancy={trimmed_exp:.4f} (must be > 0)",
            )
        )
        if not g_trim_ok and reject_code is None:
            reject_code = "GATE_TRIMMED_EXPECTANCY"
            reject_detail = f"Outlier-dependent OOS returns: trimmed expectancy={trimmed_exp:.4f} <= 0"

    # Gate 2: WFA decay
    decay_ratio = (oos_expectancy / is_expectancy) if is_expectancy > 1e-9 else 0.0
    g2_ok = (
        wfa_profitable_fold_ratio >= p.min_wfa_profitable_fold_ratio
        and decay_ratio >= p.min_oos_is_expectancy_ratio
    )
    checks.append(
        GateCheckResult(
            gate="GATE_WFA_DECAY",
            passed=g2_ok,
            actual=round(decay_ratio, 4),
            threshold=p.min_oos_is_expectancy_ratio,
            detail=f"WFA profitable folds={wfa_profitable_fold_ratio:.2%}, OOS/IS={decay_ratio:.2f}",
        )
    )
    if not g2_ok and reject_code is None:
        reject_code = "GATE_WFA_DECAY"
        reject_detail = (
            f"WFA decay failed (folds={wfa_profitable_fold_ratio:.2%}, OOS/IS={decay_ratio:.2f})"
        )

    # Gate 3: Slippage & spread stress test (combines MT5 execution stress + deterministic cost replay when available)
    eff_stress_exp = stress_expectancy
    eff_stress_pf = stress_pf
    stress_note = f"Stress expectancy={stress_expectancy:.4f}, PF={stress_pf:.2f}"
    if extra_cost_r_per_trade > 1e-6 and oos_trade_returns:
        cost_exp, cost_pf = compute_cost_adjusted_stress(oos_trade_returns, extra_cost_r_per_trade)
        eff_stress_exp = min(eff_stress_exp, cost_exp)
        eff_stress_pf = min(eff_stress_pf, cost_pf)
        stress_note = (
            f"MT5 stress(exp={stress_expectancy:.4f}, PF={stress_pf:.2f}) / "
            f"Cost replay -{extra_cost_r_per_trade:.3f}R(exp={cost_exp:.4f}, PF={cost_pf:.2f})"
        )
    g3_ok = eff_stress_exp > 0.0 and eff_stress_pf >= p.min_stress_pf
    checks.append(
        GateCheckResult(
            gate="GATE_STRESS_COST",
            passed=g3_ok,
            actual=round(eff_stress_pf, 4),
            threshold=p.min_stress_pf,
            detail=stress_note,
        )
    )
    if not g3_ok and reject_code is None:
        reject_code = "GATE_STRESS_COST"
        reject_detail = f"Stress test failed ({stress_note})"

    # Gate 4: Parameter plateau (can be deferred in Stage 0/1 of cascaded funnel)
    if not skip_plateau:
        retention = (plateau_neighbor_avg_fitness / center_fitness) if center_fitness > 1e-9 else 0.0
        g4_ok = (not plateau_has_cliff_loss) and retention >= p.min_plateau_retention
        checks.append(
            GateCheckResult(
                gate="GATE_PLATEAU",
                passed=g4_ok,
                actual=round(retention, 4),
                threshold=p.min_plateau_retention,
                detail=f"Plateau retention={retention:.2%}, cliff_loss={plateau_has_cliff_loss}",
            )
        )
        if not g4_ok and reject_code is None:
            reject_code = "GATE_PLATEAU"
            reject_detail = (
                f"Parameter cliff/peak detected (retention={retention:.2%}, cliff={plateau_has_cliff_loss})"
            )

    # Gate 5: Correlation with existing live/active strategies (optional)
    if max_corr_existing is not None:
        g5_ok = max_corr_existing <= p.max_correlation_existing
        checks.append(
            GateCheckResult(
                gate="GATE_CORRELATION",
                passed=g5_ok,
                actual=round(max_corr_existing, 4),
                threshold=p.max_correlation_existing,
                detail=f"Max corr vs existing={max_corr_existing:.2f} (max {p.max_correlation_existing:.2f})",
            )
        )
        if not g5_ok and reject_code is None:
            reject_code = "GATE_CORRELATION"
            reject_detail = (
                f"Excessive correlation with active strategies: "
                f"{max_corr_existing:.2f} > {p.max_correlation_existing:.2f}"
            )

    effective_trials_n = max(total_trials_n, profile_cumulative_trials_n or 0)
    resolved_smoothness = (
        path_smoothness
        if path_smoothness is not None
        else compute_path_smoothness(oos_trade_returns)
    )
    fitness, deflated = compute_fitness_score(
        oos_calmar=oos_calmar,
        oos_pf=oos_pf,
        wfa_stability=wfa_profitable_fold_ratio,
        dd_penalty=dd_penalty,
        total_trials_n=effective_trials_n,
        alpha=p.deflated_trial_alpha,
        path_smoothness=resolved_smoothness,
        max_corr_existing=max_corr_existing,
        max_allowed_corr=p.max_correlation_existing,
        rule_complexity_count=rule_complexity_count,
    )

    return GatesVerdict(
        passed=(reject_code is None),
        reject_code=reject_code,
        reject_detail=reject_detail,
        checks=checks,
        fitness_score=fitness if reject_code is None else 0.0,
        deflated_penalty=deflated,
    )
