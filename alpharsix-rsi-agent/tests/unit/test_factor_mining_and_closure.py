from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from alpharsix_rsi.agents.mutators.l1_set_mutator import propose_l1_set_mutation
from alpharsix_rsi.agents.mutators.l2_dsl_mutator import render_l2_entry_filter_mqh
from alpharsix_rsi.agents.orchestrator import execute_dual_loop_request
from alpharsix_rsi.analytics.importance import run_factor_mining
from alpharsix_rsi.analytics.optuna_search import _extract_trial_params, suggest_l1_params_with_engine
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.schemas import (
    DualLoopRunRequest,
    FactorMiningRequest,
    FeatureSnapshot,
    L1MutationProposalRequest,
    L2CompositeRule,
    L2DslRenderRequest,
    L2DslRule,
)
from alpharsix_rsi.main import app


def _make_alpha_snapshots(n: int = 120, dataset_role: str = "TRAIN_VALID") -> list[FeatureSnapshot]:
    snaps: list[FeatureSnapshot] = []
    for i in range(n):
        direction = "BUY" if i % 2 == 0 else "SELL"
        # Signed momentum factor: BUY wins when positive, SELL wins when negative (overall IC ~ 0, directional IC strong!)
        move_5s = ((i % 10) - 4.5) * 0.4
        # High spread bleed regime
        spread_ratio = 0.55 if (i % 5 == 0) else 0.18
        atr_pct = round((i % 10) / 10.0, 2)
        dir_sign = 1.0 if direction == "BUY" else -1.0
        r_val = dir_sign * move_5s * 0.6
        if spread_ratio > 0.40:
            r_val = -1.2
        snaps.append(
            FeatureSnapshot(
                run_mode="BACKTEST",
                dataset_role=dataset_role,
                source_ref_id="bt_miner_test",
                signal_uid=f"sig_{i}",
                deal_ticket=1000 + i,
                magic_number=9001,
                symbol="XAUUSD",
                direction=direction,
                signal_action="EXECUTED",
                open_time_utc_ms=1_750_000_000_000 + i * 60_000,
                session_bucket="ROLLOVER" if i % 6 == 0 else "NY_OVERLAP",
                hour_utc=21 if i % 6 == 0 else 14,
                weekday_utc=(i % 5) + 1,
                atr_m1_pips=12.0 + (i % 4),
                atr_m5_pips=24.0 + (i % 5),
                atr_pct_rank_60m=atr_pct,
                move_5s_atr_ratio=round(move_5s, 4),
                move_30s_atr_ratio=round(move_5s * 1.4, 4),
                spread_atr_ratio=spread_ratio,
                spread_pips=spread_ratio * 12.0,
                dist_ema20_atr=round(((i % 7) - 3) * 0.5, 4),
                tick_rate_zscore_30s=round(((i % 5) - 2) * 0.8, 4),
                regime_state="TREND_UP" if direction == "BUY" else "TREND_DOWN",
                net_profit_usd=round(r_val * 100.0, 2),
                r_multiple=round(r_val, 4),
                mfe_atr=1.6,
                mae_atr=0.7,
                hold_duration_sec=300,
                extra_features_json={
                    "vol_skew_ratio": round(r_val * 0.8, 4),
                    "entry_price": 3620.5 + i,  # forbidden absolute price keyword -> must be ignored
                },
            )
        )
    return snaps


def test_factor_mining_blocks_holdout_fail_closed() -> None:
    snaps = _make_alpha_snapshots(40, dataset_role="HOLDOUT")
    with pytest.raises(HoldoutAccessDenied):
        run_factor_mining(FactorMiningRequest(symbol="XAUUSD", snapshots=snaps))


def test_factor_mining_detects_directional_alpha_extra_factor_and_compilable_l2() -> None:
    snaps = _make_alpha_snapshots(120)
    res = run_factor_mining(FactorMiningRequest(symbol="XAUUSD", snapshots=snaps, min_bucket_samples=10))
    assert res.executed_count == 120
    assert res.extra_factors_scanned == 1
    scanned_names = {f.factor for f in res.ranked_factors}
    assert "vol_skew_ratio" in scanned_names
    assert "entry_price" not in scanned_names  # absolute price extra key rejected

    move_item = next(f for f in res.ranked_factors if f.factor == "move_5s_atr_ratio")
    assert move_item.directional_asymmetry is True
    assert move_item.fdr_significant is True
    assert move_item.buy_rank_ic is not None and move_item.buy_rank_ic > 0.3
    assert move_item.sell_rank_ic is not None and move_item.sell_rank_ic < -0.3

    assert res.mined_rules
    assert res.recommended_l2_dsl is not None
    rendered = render_l2_entry_filter_mqh(res.recommended_l2_dsl)
    assert rendered.audit_report.passed is True


def test_l2_dsl_supports_direction_abs_ratio_and_composite_rules() -> None:
    req = L2DslRenderRequest(
        blocked_sessions=["ROLLOVER"],
        rules=[
            L2DslRule(
                feature="move_5s_atr_ratio",
                op=">",
                threshold=2.0,
                action="BLOCK",
                direction="ALL",
                abs_value=True,
            ),
            L2DslRule(
                feature="atr_m1_pips",
                op=">",
                threshold=0.85,
                action="BLOCK",
                direction="BUY",
                ratio_to_feature="atr_m5_pips",
            ),
        ],
        composite_rules=[
            L2CompositeRule(
                combinator="ALL",
                action="BLOCK",
                direction="SELL",
                conditions=[
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.35),
                    L2DslRule(feature="atr_pct_rank_60m", op=">", threshold=0.80),
                ],
            )
        ],
        preserve_base_params=True,
    )
    rendered = render_l2_entry_filter_mqh(req)
    assert rendered.audit_report.passed is True
    assert "MathAbs(f.move_5s_atr_ratio)" in rendered.rendered_source
    assert 'direction == "BUY"' in rendered.rendered_source
    assert 'direction == "SELL"' in rendered.rendered_source
    assert "f.atr_m1_pips / f.atr_m5_pips" in rendered.rendered_source
    assert "&&" in rendered.rendered_source


def test_optuna_parses_diff_and_l1_respects_hypothesis_priority_and_returns_params() -> None:
    past = [
        {
            "fitness_score": 1.85,
            "mutation_diff_text": "--- base.set\n+++ gen_1.set\n-InpMaxSpreadAtrRatio=0.35\n+InpMaxSpreadAtrRatio=0.25\n",
        }
    ]
    extracted = _extract_trial_params(past[0])
    assert extracted["InpMaxSpreadAtrRatio"] == pytest.approx(0.25)

    bounds = {
        "InpMinAtrPctRank60m": {"min": 0.05, "max": 0.40, "step": 0.05},
        "InpMaxSpreadAtrRatio": {"min": 0.15, "max": 0.50, "step": 0.05},
        "InpMaxDistEma20Atr": {"min": 1.0, "max": 4.0, "step": 0.25},
    }
    suggested, _ = suggest_l1_params_with_engine(bounds, past, max_mutated_params=2, seed=42)
    assert suggested

    prop = propose_l1_set_mutation(
        L1MutationProposalRequest(
            symbol="XAUUSD",
            generation=1,
            base_set_content="InpMinAtrPctRank60m=0.15\nInpMaxSpreadAtrRatio=0.35\nInpMaxDistEma20Atr=2.5\n",
            param_bounds=bounds,
            max_mutated_params=1,
            hypothesis={
                "title": "Tighten DistEma20",
                "proposed_change": "Adjust InpMaxDistEma20Atr based on bleed zone",
            },
        )
    )
    assert len(prop.mutated_params) == 1
    assert prop.mutated_params[0].param == "InpMaxDistEma20Atr"

    resp = execute_dual_loop_request(
        DualLoopRunRequest(
            symbol="XAUUSD",
            evolution_level="L1_SET",
            base_set_content="InpMinAtrPctRank60m=0.15\nInpMaxSpreadAtrRatio=0.35\nInpMaxDistEma20Atr=2.5\n",
            param_bounds=bounds,
            max_mutated_params=2,
            past_trials=past,
        )
    )
    assert resp.mutated_params
    assert set(resp.mutated_params.keys()) == set(resp.mutated_param_keys)


def test_factor_mining_and_reflect_api_endpoints() -> None:
    client = TestClient(app)
    snaps = [s.model_dump() for s in _make_alpha_snapshots(60)]
    r1 = client.post(
        "/internal/rsi/attribution/factor-mining",
        json={"symbol": "XAUUSD", "snapshots": snaps, "min_bucket_samples": 10},
    )
    assert r1.status_code == 200
    body = r1.json()
    assert body["factors_scanned"] > 0
    assert body["extra_factors_scanned"] == 1

    r2 = client.post(
        "/internal/rsi/agents/reflect",
        json={
            "target_slot": "L2_DSL",
            "final_verdict": "REJECTED_GATES",
            "reject_code": "GATE_STRESS_COST",
            "reject_detail": "Stress PF 1.05 < 1.15",
            "proposed_change": "Filter spread_atr_ratio > 0.35",
            "mutated_params": {"spread_atr_ratio": 0.35},
        },
    )
    assert r2.status_code == 200
    refl = r2.json()
    assert refl["lesson_type"] == "FRICTION_FAILURE"
    assert "actionable_rule" in refl


def test_stage0_prescreen_filters_bad_l2_rules_and_cost_stress_gate() -> None:
    from alpharsix_rsi.domain.schemas import L2PrescreenRequest
    from alpharsix_rsi.harness.verification.gates import evaluate_four_gates
    from alpharsix_rsi.harness.verification.prescreen import prescreen_l2_dsl

    snaps = _make_alpha_snapshots(120)

    # 1. Good bleed-blocking rule passes Stage 0 with positive value-add
    good_dsl = L2DslRenderRequest(
        rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.40, action="BLOCK")]
    )
    ok_res = prescreen_l2_dsl(L2PrescreenRequest(snapshots=snaps, l2_dsl=good_dsl))
    assert ok_res.passed is True
    assert ok_res.filter_value_add_r > 0.0
    assert ok_res.blocked_count > 0

    # 2. Over-filtering rule (blocks almost everything) rejected in milliseconds
    over_dsl = L2DslRenderRequest(
        rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.01, action="BLOCK")]
    )
    over_res = prescreen_l2_dsl(L2PrescreenRequest(snapshots=snaps, l2_dsl=over_dsl))
    assert over_res.passed is False
    assert over_res.reject_code == "PRESCREEN_OVER_FILTER"

    # 3. HOLDOUT snapshots strictly blocked Fail-Closed
    with pytest.raises(HoldoutAccessDenied):
        prescreen_l2_dsl(
            L2PrescreenRequest(snapshots=_make_alpha_snapshots(30, dataset_role="HOLDOUT"), l2_dsl=good_dsl)
        )

    # 4. Deterministic cost-adjusted stress replay catches fragile returns even if MT5 stress looks rosy
    fragile_returns = [0.22, -0.18] * 60
    verdict = evaluate_four_gates(
        oos_trades=120,
        is_expectancy=0.05,
        oos_expectancy=0.04,
        wfa_profitable_fold_ratio=0.75,
        stress_expectancy=0.03,
        stress_pf=1.25,
        center_fitness=1.2,
        plateau_neighbor_avg_fitness=1.0,
        plateau_has_cliff_loss=False,
        oos_calmar=1.5,
        oos_pf=1.25,
        dd_penalty=1.0,
        total_trials_n=1,
        oos_trade_returns=fragile_returns,
        extra_cost_r_per_trade=0.08,
    )
    assert verdict.passed is False
    assert verdict.reject_code == "GATE_STRESS_COST"

    # 5. Orchestrator Stage-0 gate blocks destructive L2 rule before dispatching MT5 job
    orch_bad = execute_dual_loop_request(
        DualLoopRunRequest(
            symbol="XAUUSD",
            evolution_level="L2_DSL",
            l2_dsl=over_dsl,
            prescreen_snapshots=snaps,
        )
    )
    assert orch_bad.awaiting_mt5_harness is False
    assert orch_bad.prescreen_report is not None
    assert orch_bad.prescreen_report["reject_code"] == "PRESCREEN_OVER_FILTER"


def test_extended_directional_factors_orthogonal_dedup_confirm_fold_and_l3_prescreen() -> None:
    from alpharsix_rsi.domain.schemas import (
        L3ExitCondition,
        L3ExitRule,
        L3PrescreenRequest,
        L3SlotRenderRequest,
    )
    from alpharsix_rsi.harness.verification.prescreen import prescreen_l3_exit

    snaps = _make_alpha_snapshots(120)
    # 1. Inject new MQL5 directional/microstructure factors into extra_features_json + collinear duplicate
    for idx, s in enumerate(snaps):
        s.extra_features_json["ema_slope_m5_atr"] = round(float(s.move_5s_atr_ratio or 0.0) * 1.1, 4)
        s.extra_features_json["wick_rejection_m1"] = round(((idx % 9) - 4) * 0.2, 4)

    res = run_factor_mining(FactorMiningRequest(symbol="XAUUSD", snapshots=snaps, min_bucket_samples=10))
    # Collinear factors (move_5s_atr_ratio, move_30s_atr_ratio, ema_slope_m5_atr) must be orthogonally deduplicated
    redundant_items = [f for f in res.ranked_factors if not f.orthogonal_selected]
    assert len(redundant_items) >= 1
    assert all(f.redundant_with is not None for f in redundant_items)

    # Confirm-fold validation populates confirm_value_add_r on mined rules
    assert any(r.confirm_value_add_r is not None for r in res.mined_rules)

    # 2. Newly promoted 7 directional/microstructure factors compile natively into L2 AlphaEntryFilter.mqh
    ext_l2 = L2DslRenderRequest(
        rules=[
            L2DslRule(feature="ema_slope_m5_atr", op="<", threshold=-0.8, action="BLOCK", direction="BUY"),
            L2DslRule(feature="wick_rejection_m1", op=">", threshold=0.65, action="BLOCK", direction="BUY"),
            L2DslRule(feature="tick_vol_ratio_60", op="<", threshold=0.40, action="BLOCK", direction="ALL"),
        ]
    )
    rendered = render_l2_entry_filter_mqh(ext_l2)
    assert rendered.audit_report.passed is True
    assert "f.ema_slope_m5_atr" in rendered.rendered_source
    assert "f.wick_rejection_m1" in rendered.rendered_source
    assert "f.tick_vol_ratio_60" in rendered.rendered_source

    # 3. L3 Stage-0 counterfactual prescreen passes profit-protecting BE rule and rejects no-op rule
    be_l3 = L3SlotRenderRequest(
        rules=[
            L3ExitRule(
                combinator="ALL",
                conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=1.2)],
                action="ALPHA_EXIT_TRAIL_BE",
            )
        ]
    )
    l3_ok = prescreen_l3_exit(L3PrescreenRequest(snapshots=snaps, l3_exit=be_l3))
    assert l3_ok.passed is True
    assert l3_ok.triggered_count > 0

    noop_l3 = L3SlotRenderRequest(
        rules=[
            L3ExitRule(
                combinator="ALL",
                conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=99.0)],
                action="ALPHA_EXIT_CLOSE_NOW",
            )
        ]
    )
    l3_noop = prescreen_l3_exit(L3PrescreenRequest(snapshots=snaps, l3_exit=noop_l3))
    assert l3_noop.passed is False
    assert l3_noop.reject_code == "PRESCREEN_L3_NO_OP"


def test_non_monotonic_band_mining_embargo_rule_fdr_and_strategist_dedup() -> None:
    from alpharsix_rsi.agents.nodes.strategist import propose_strategy_hypothesis

    # Construct 120 snapshots with U-shaped profitability on rsi14_m5_norm:
    # middle dead-zone (0.35..0.65) bleeds -0.8R, extreme tails (<0.30 or >0.70) earn +0.75R.
    snaps: list[FeatureSnapshot] = []
    base_ms = 1_760_000_000_000
    for i in range(120):
        slot = i % 10
        if slot in (0, 1, 2):
            rsi_norm = 0.15 + slot * 0.04
            r_val = 0.75
        elif slot in (7, 8, 9):
            rsi_norm = 0.75 + (slot - 7) * 0.06
            r_val = 0.75
        else:
            rsi_norm = 0.40 + (slot - 3) * 0.05
            r_val = -0.85
        open_ms = base_ms + i * 3_600_000  # 1 hour apart
        snaps.append(
            FeatureSnapshot(
                run_mode="BACKTEST",
                dataset_role="TRAIN",
                source_ref_id="band_ref",
                signal_uid=f"band_{i}",
                symbol="XAUUSD",
                direction="BUY" if i % 2 == 0 else "SELL",
                signal_action="EXECUTED",
                open_time_utc_ms=open_ms,
                close_time_utc_ms=open_ms + 5_400_000,  # 1.5h hold overlapping next bar
                session_bucket="LONDON",
                hour_utc=10,
                weekday_utc=3,
                atr_m1_pips=4.5,
                atr_m5_pips=9.0,
                atr_pct_rank_60m=0.5,
                spread_atr_ratio=0.12,
                r_multiple=r_val,
                mfe_atr=1.6 if r_val < 0 else 2.2,
                mae_atr=1.1,
                hold_duration_sec=2700,
                extra_features_json={"rsi14_m5_norm": round(rsi_norm, 4)},
            )
        )

    res = run_factor_mining(
        FactorMiningRequest(
            symbol="XAUUSD",
            snapshots=snaps,
            min_bucket_samples=8,
            embargo_sec=7200,
            max_rules=10,
        )
    )
    assert res.purged_overlap_count >= 1
    band_rules = [r for r in res.mined_rules if r.rule_kind == "1D_BAND"]
    assert len(band_rules) >= 1
    assert any(r.fdr_significant and r.q_value <= 0.10 for r in res.mined_rules)

    # Strategist L2 dedup avoids repeating an already-tried parameter set and calibrates via prescreen_snapshots
    first_out = propose_strategy_hypothesis(
        symbol="XAUUSD",
        evolution_level="L2_DSL",
        generation=1,
        seed_diagnosis={"factor_mining": res.model_dump()},
        prescreen_snapshots=snaps,
    )
    assert first_out.l2_dsl is not None
    first_params: dict[str, float] = {}
    for r in first_out.l2_dsl.rules:
        first_params[f"{r.direction}_{r.feature}" if r.direction != "ALL" else r.feature] = r.threshold
    for comp in first_out.l2_dsl.composite_rules:
        for c in comp.conditions:
            first_params[f"{comp.direction}_{c.feature}" if comp.direction != "ALL" else c.feature] = c.threshold

    second_out = propose_strategy_hypothesis(
        symbol="XAUUSD",
        evolution_level="L2_DSL",
        generation=2,
        seed_diagnosis={"factor_mining": res.model_dump()},
        past_trials=[{"trial_id": "t1", "params": first_params}],
        prescreen_snapshots=snaps,
    )
    assert second_out.l2_dsl is not None
    assert second_out.l2_dsl.model_dump() != first_out.l2_dsl.model_dump()

    # Strategist L3 calibrates over prescreen_snapshots and deduplicates past_trials
    l3_first = propose_strategy_hypothesis(
        symbol="XAUUSD",
        evolution_level="L3_SLOT_CODE",
        generation=1,
        prescreen_snapshots=snaps,
    )
    assert l3_first.l3_exit is not None
    l3_p = {
        f"r{idx}_{c.feature}": c.threshold
        for idx, r in enumerate(l3_first.l3_exit.rules, start=1)
        for c in r.conditions
    }
    l3_second = propose_strategy_hypothesis(
        symbol="XAUUSD",
        evolution_level="L3_SLOT_CODE",
        generation=2,
        past_trials=[{"trial_id": "t_l3_1", "params": l3_p}],
        prescreen_snapshots=snaps,
    )
    assert l3_second.l3_exit is not None
    assert l3_second.l3_exit.model_dump() != l3_first.l3_exit.model_dump()


def test_rejection_aware_pareto_optuna_and_redteam_critic_hardening() -> None:
    from alpharsix_rsi.agents.nodes.critic import evaluate_hypothesis_critic
    from alpharsix_rsi.analytics.optuna_search import (
        compute_pareto_front_indices,
        suggest_l1_params_with_engine,
    )
    from alpharsix_rsi.domain.schemas import CriticReviewRequest, HypothesisSpec

    # 1. 3D non-dominated Pareto front separates trade-off elites from dominated trials
    trials = [
        {"final_verdict": "PASSED", "fitness_score": 2.0, "oos_metrics": {"wfa_profitable_fold_ratio": 0.70}, "stress_metrics": {"pf": 1.25}, "params": {"p_hot": 0.2, "p_cold": 5.0}},
        {"final_verdict": "PASSED", "fitness_score": 1.6, "oos_metrics": {"wfa_profitable_fold_ratio": 0.90}, "stress_metrics": {"pf": 1.45}, "params": {"p_hot": 0.3, "p_cold": 5.0}},
        {"final_verdict": "PASSED", "fitness_score": 1.4, "oos_metrics": {"wfa_profitable_fold_ratio": 0.65}, "stress_metrics": {"pf": 1.20}, "params": {"p_hot": 0.25, "p_cold": 5.0}},  # dominated by #0
        {"final_verdict": "REJECTED_GATES", "reject_code": "GATE_PLATEAU", "fitness_score": 0.0, "params": {"p_hot": 0.9, "p_cold": 5.0}},
    ]
    front = compute_pareto_front_indices(trials)
    assert front == [0, 1]

    bounds = {
        "p_hot": {"min": 0.1, "max": 1.0, "step": 0.05},
        "p_cold": {"min": 1.0, "max": 10.0, "step": 0.5},
        "p_unused": {"min": 1.0, "max": 5.0, "step": 0.5},
    }
    suggested, engine = suggest_l1_params_with_engine(bounds, trials, max_mutated_params=2, seed=7)
    assert len(suggested) == 2
    assert engine in {"optuna-tpe", "deterministic-local-fallback"}
    for k, v in suggested.items():
        assert bounds[k]["min"] <= v <= bounds[k]["max"]

    # 2. Red-team Critic rejects HOLDOUT-peeking, single-date overfit, and $price hardcoding
    holdout_hyp = HypothesisSpec(
        title="Tune threshold using HOLDOUT window",
        target_slot="L2_DSL",
        rationale="Use holdout to optimize spread cutoff",
        evidence_summary="Observed 100 trades on XAUUSD",
        proposed_change="Calibrate spread_atr_ratio on holdout set",
        falsification_criteria="OOS expectancy > 0.15R and stress PF >= 1.20",
    )
    res_ho = evaluate_hypothesis_critic(CriticReviewRequest(hypothesis=holdout_hyp, mutated_param_count=1))
    assert res_ho.verdict == "REJECTED"
    assert any("HOLDOUT" in r for r in res_ho.reasons)

    date_hyp = HypothesisSpec(
        title="Skip bad historical day",
        target_slot="L2_DSL",
        rationale="Exclude outlier drawdown day",
        evidence_summary="Observed 120 trades with drawdown on one date",
        proposed_change="exclude 2026-03-12 from entry filter",
        falsification_criteria="WFA OOS expectancy > 0.10R across >= 60% folds",
    )
    res_dt = evaluate_hypothesis_critic(CriticReviewRequest(hypothesis=date_hyp, mutated_param_count=1))
    assert res_dt.verdict == "REJECTED"
    assert any("单一历史日期" in r for r in res_dt.reasons)

    dollar_hyp = HypothesisSpec(
        title="Gold level cap",
        target_slot="L2_DSL",
        rationale="Avoid entries above $2850",
        evidence_summary="Observed 120 trades on XAUUSD",
        proposed_change="Block buys when price exceeds $2850",
        falsification_criteria="WFA OOS expectancy > 0.10R across >= 60% folds",
    )
    res_px = evaluate_hypothesis_critic(CriticReviewRequest(hypothesis=dollar_hyp, mutated_param_count=1))
    assert res_px.verdict == "REJECTED"
    assert any("绝对价位" in r for r in res_px.reasons)

    # 3. Rejection-aware objective must penalize rejected trials even when they have positive fitness_score
    from alpharsix_rsi.analytics.optuna_search import _effective_trial_objective

    rejected_pos = {
        "final_verdict": "REJECTED_GATES",
        "reject_code": "GATE_PLATEAU",
        "fitness_score": 2.4,
    }
    assert _effective_trial_objective(rejected_pos) == -0.25

    # 4. Missing verdict and NaN metrics must NOT pollute Pareto front
    dirty_trials = [
        {"fitness_score": 3.0, "oos_metrics": {"wfa_profitable_fold_ratio": 0.95}, "stress_metrics": {"pf": 1.8}},
        {
            "final_verdict": "PASSED",
            "fitness_score": 1.8,
            "oos_metrics": {"wfa_profitable_fold_ratio": float("nan")},
            "stress_metrics": {"pf": 1.2},
        },
        {
            "final_verdict": "PASSED",
            "fitness_score": 2.0,
            "oos_metrics": {"wfa_profitable_fold_ratio": 0.75},
            "stress_metrics": {"pf": 1.3},
        },
    ]
    assert compute_pareto_front_indices(dirty_trials) == [2]

    # 5. Critic should NOT false-positive on risk money amounts or cross-sentence holdout isolation
    safe_hyp = HypothesisSpec(
        title="Tighten ATR spread gate with risk budget",
        target_slot="L2_DSL",
        rationale="Keep max loss $500 per day and strictly isolate holdout. Tune spread_atr_ratio on train only.",
        evidence_summary="Observed 120 trades on XAUUSD with high spread drawdown",
        proposed_change="Block entries when spread_atr_ratio > 0.25",
        falsification_criteria="WFA OOS expectancy > 0.12R across >= 60% folds",
    )
    res_safe = evaluate_hypothesis_critic(CriticReviewRequest(hypothesis=safe_hyp, mutated_param_count=1))
    assert res_safe.verdict == "APPROVED", f"Unexpected rejection: {res_safe.reasons}"
