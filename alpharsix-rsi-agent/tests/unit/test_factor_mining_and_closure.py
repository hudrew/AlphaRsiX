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
