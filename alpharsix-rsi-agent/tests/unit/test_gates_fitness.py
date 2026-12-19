from alpharsix_rsi.harness.verification.gates import compute_deflated_penalty, evaluate_four_gates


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
