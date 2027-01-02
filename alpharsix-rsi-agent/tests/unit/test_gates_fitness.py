from alpharsix_rsi.harness.verification.gates import (
    compute_deflated_penalty,
    compute_trimmed_expectancy,
    evaluate_four_gates,
)


def test_four_gates_pass_and_deflated_penalty_decreases() -> None:
    verdict = evaluate_four_gates(
        oos_trades=140,
        is_expectancy=0.25,
        oos_expectancy=0.18,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.32,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.65,
        plateau_has_cliff_loss=False,
        oos_calmar=1.8,
        oos_pf=1.6,
        dd_penalty=0.95,
        total_trials_n=5,
    )
    assert verdict.passed is True
    assert verdict.reject_code is None
    assert verdict.fitness_score > 0.0
    assert compute_deflated_penalty(20) < compute_deflated_penalty(1)


def test_four_gates_reject_low_sample_and_cliff() -> None:
    low_sample = evaluate_four_gates(
        oos_trades=45,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.80,
        stress_expectancy=0.12,
        stress_pf=1.40,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.8,
        plateau_has_cliff_loss=False,
        oos_calmar=1.5,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=1,
    )
    assert low_sample.passed is False
    assert low_sample.reject_code == "GATE_MIN_TRADES"
    assert low_sample.fitness_score == 0.0

    cliff = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.80,
        stress_expectancy=0.12,
        stress_pf=1.40,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.8,
        plateau_has_cliff_loss=True,
        oos_calmar=1.5,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=1,
    )
    assert cliff.passed is False
    assert cliff.reject_code == "GATE_PLATEAU"


def test_trimmed_expectancy_rejects_outlier_dependent_strategy() -> None:
    # 97 small losing trades (-0.1R) + 3 huge black-swan winners (+15.0R)
    returns = [-0.1] * 97 + [15.0, 15.0, 15.0]
    assert compute_trimmed_expectancy(returns) < 0.0

    verdict = evaluate_four_gates(
        oos_trades=100,
        is_expectancy=0.40,
        oos_expectancy=0.35,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.20,
        stress_pf=1.50,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.7,
        plateau_has_cliff_loss=False,
        oos_calmar=1.8,
        oos_pf=1.6,
        dd_penalty=0.95,
        total_trials_n=3,
        oos_trade_returns=returns,
    )
    assert verdict.passed is False
    assert verdict.reject_code == "GATE_TRIMMED_EXPECTANCY"
    assert verdict.fitness_score == 0.0


def test_cross_campaign_trials_correlation_and_funnel_skip_plateau() -> None:
    base = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.30,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=0.0,
        plateau_has_cliff_loss=True,
        oos_calmar=1.5,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=2,
        profile_cumulative_trials_n=2,
        max_corr_existing=0.40,
        skip_plateau=True,
    )
    assert base.passed is True

    penalized = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.30,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=0.0,
        plateau_has_cliff_loss=True,
        oos_calmar=1.5,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=2,
        profile_cumulative_trials_n=80,
        max_corr_existing=0.40,
        skip_plateau=True,
    )
    assert penalized.passed is True
    assert penalized.fitness_score < base.fitness_score

    high_corr = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.30,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.8,
        plateau_has_cliff_loss=False,
        oos_calmar=1.5,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=2,
        max_corr_existing=0.85,
    )
    assert high_corr.passed is False
    assert high_corr.reject_code == "GATE_CORRELATION"


def test_oos_t_stat_dsr_and_optional_significance_gate() -> None:
    from alpharsix_rsi.domain.schemas import HarnessPolicy
    from alpharsix_rsi.harness.verification.gates import compute_oos_t_stat_and_dsr

    strong_returns = [0.65, -0.30, 0.70, -0.25, 0.55] * 24  # 120 trades, high t-stat
    t1, dsr_n1 = compute_oos_t_stat_and_dsr(strong_returns, total_trials_n=1)
    t50, dsr_n50 = compute_oos_t_stat_and_dsr(strong_returns, total_trials_n=50)
    assert t1 is not None and t1 > 2.5
    assert t1 == t50
    assert dsr_n1 is not None and dsr_n50 is not None
    assert dsr_n50 < dsr_n1

    noisy_returns = [1.10, -0.95] * 60  # +0.075R mean (trimmed > 0) over high variance -> low t-stat (~0.80)
    verdict = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.05,
        oos_expectancy=0.03,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.02,
        stress_pf=1.20,
        center_fitness=1.2,
        plateau_neighbor_avg_fitness=1.0,
        plateau_has_cliff_loss=False,
        oos_calmar=1.2,
        oos_pf=1.25,
        dd_penalty=1.0,
        total_trials_n=5,
        oos_trade_returns=noisy_returns,
        policy=HarnessPolicy(min_oos_t_stat=1.50),
    )
    assert verdict.passed is False
    assert verdict.reject_code == "GATE_OOS_SIGNIFICANCE"
    assert verdict.oos_t_stat is not None and verdict.oos_t_stat < 1.50
    assert verdict.deflated_sharpe_ratio is not None


def test_raw_fitness_score_decoupled_from_cumulative_trials_penalty() -> None:
    low_n = evaluate_four_gates(
        oos_trades=130,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.30,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.7,
        plateau_has_cliff_loss=False,
        oos_calmar=1.6,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=1,
        profile_cumulative_trials_n=1,
    )
    high_n = evaluate_four_gates(
        oos_trades=130,
        is_expectancy=0.25,
        oos_expectancy=0.20,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.10,
        stress_pf=1.30,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.7,
        plateau_has_cliff_loss=False,
        oos_calmar=1.6,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=50,
        profile_cumulative_trials_n=50,
    )
    assert low_n.passed is True and high_n.passed is True
    assert low_n.raw_fitness_score > 0.0
    assert low_n.raw_fitness_score == high_n.raw_fitness_score
    assert high_n.fitness_score < low_n.fitness_score
    assert high_n.deflated_penalty < low_n.deflated_penalty
