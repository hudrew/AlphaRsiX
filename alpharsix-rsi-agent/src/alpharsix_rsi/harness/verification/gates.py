from __future__ import annotations

import math

from alpharsix_rsi.domain.schemas import GateCheckResult, GatesVerdict, HarnessPolicy


def compute_deflated_penalty(total_trials_n: int, alpha: float = 0.15) -> float:
    n = max(1, total_trials_n)
    return round(1.0 / (1.0 + alpha * math.log(n)), 6)


def compute_fitness_score(
    *,
    oos_calmar: float,
    oos_pf: float,
    wfa_stability: float,
    dd_penalty: float,
    total_trials_n: int,
    alpha: float = 0.15,
) -> tuple[float, float]:
    deflated = compute_deflated_penalty(total_trials_n, alpha)
    raw = max(0.0, oos_calmar) * min(max(0.0, oos_pf), 3.0) * max(0.0, wfa_stability) * max(0.0, dd_penalty)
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

    # Gate 3: Slippage & spread stress test
    g3_ok = stress_expectancy > 0.0 and stress_pf >= p.min_stress_pf
    checks.append(
        GateCheckResult(
            gate="GATE_STRESS_COST",
            passed=g3_ok,
            actual=round(stress_pf, 4),
            threshold=p.min_stress_pf,
            detail=f"Stress expectancy={stress_expectancy:.4f}, PF={stress_pf:.2f}",
        )
    )
    if not g3_ok and reject_code is None:
        reject_code = "GATE_STRESS_COST"
        reject_detail = f"Stress test failed (expectancy={stress_expectancy:.4f}, PF={stress_pf:.2f})"

    # Gate 4: Parameter plateau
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
        reject_detail = f"Parameter cliff/peak detected (retention={retention:.2%}, cliff={plateau_has_cliff_loss})"

    fitness, deflated = compute_fitness_score(
        oos_calmar=oos_calmar,
        oos_pf=oos_pf,
        wfa_stability=wfa_profitable_fold_ratio,
        dd_penalty=dd_penalty,
        total_trials_n=total_trials_n,
        alpha=p.deflated_trial_alpha,
    )

    return GatesVerdict(
        passed=(reject_code is None),
        reject_code=reject_code,
        reject_detail=reject_detail,
        checks=checks,
        fitness_score=fitness if reject_code is None else 0.0,
        deflated_penalty=deflated,
    )
