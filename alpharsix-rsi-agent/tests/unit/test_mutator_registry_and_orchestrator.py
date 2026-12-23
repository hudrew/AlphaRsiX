from __future__ import annotations

from fastapi.testclient import TestClient

from alpharsix_rsi.agents.llm_factory import resolve_provider
from alpharsix_rsi.agents.mutators import (
    DEFAULT_MUTATOR_REGISTRY,
    render_l2_entry_filter_mqh,
)
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import L2DslRenderRequest, L2DslRule
from alpharsix_rsi.harness.verification.gates import compute_path_smoothness, evaluate_four_gates
from alpharsix_rsi.main import create_app


def test_mutator_registry_covers_l1_l2_l3() -> None:
    assert DEFAULT_MUTATOR_REGISTRY.get("L1").level == "L1_SET"
    assert DEFAULT_MUTATOR_REGISTRY.get("L2_DSL").level == "L2_DSL"
    assert DEFAULT_MUTATOR_REGISTRY.get("L3").level == "L3_SLOT_CODE"


def test_l2_dsl_can_compose_with_base_alpha_params() -> None:
    resp = render_l2_entry_filter_mqh(
        L2DslRenderRequest(
            blocked_sessions=["ROLLOVER"],
            preserve_base_params=True,
            rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.35, action="BLOCK")],
        )
    )
    assert resp.audit_report.passed is True
    assert '#include "AlphaParams.mqh"' in resp.rendered_source
    assert "InpMinAtrPctRank60m" in resp.rendered_source
    assert "f.spread_atr_ratio > 0.35" in resp.rendered_source


def test_role_model_routing_in_llm_factory() -> None:
    settings = Settings(
        RSI_DEFAULT_PROVIDER="deepseek",
        DEEPSEEK_API_KEY="sk-test-placeholder",
    )
    target = resolve_provider(
        settings,
        role="strategist",
        role_models={"strategist": "deepseek-reasoner"},
    )
    assert target.provider == "deepseek"
    assert target.model == "deepseek-reasoner"
    assert target.is_remote is True


def test_dual_loop_accepts_compile_error_feedback_for_self_heal() -> None:
    client = TestClient(create_app())
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L2_DSL",
            "current_generation": 2,
            "max_generations": 1,
            "compile_error_feedback": "AlphaEntryFilter.mqh(14,5): undeclared identifier",
            "compile_retry_count": 1,
            "l2_dsl_context": {"blocked_sessions": ["ROLLOVER"], "preserve_base_params": True},
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["proposed_mutation_type"] == "L2_DSL"
    assert body["llm_used"] is False
    assert "Self-Heal #2" in body["hypothesis"]["title"]
    assert '#include "AlphaParams.mqh"' in body["proposed_artifact_content"]


def test_gates_auto_computes_path_smoothness_from_trade_returns() -> None:
    smooth_returns = [0.25] * 100
    choppy_returns = [0.6, -0.45, 0.5, -0.35] * 25
    assert compute_path_smoothness(smooth_returns) > compute_path_smoothness(choppy_returns)

    v_smooth = evaluate_four_gates(
        oos_trades=100,
        is_expectancy=0.25,
        oos_expectancy=0.25,
        wfa_profitable_fold_ratio=0.80,
        stress_expectancy=0.15,
        stress_pf=1.40,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.7,
        plateau_has_cliff_loss=False,
        oos_calmar=1.6,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=1,
        oos_trade_returns=smooth_returns,
    )
    v_choppy = evaluate_four_gates(
        oos_trades=100,
        is_expectancy=0.25,
        oos_expectancy=0.25,
        wfa_profitable_fold_ratio=0.80,
        stress_expectancy=0.15,
        stress_pf=1.40,
        center_fitness=2.0,
        plateau_neighbor_avg_fitness=1.7,
        plateau_has_cliff_loss=False,
        oos_calmar=1.6,
        oos_pf=1.5,
        dd_penalty=1.0,
        total_trials_n=1,
        oos_trade_returns=choppy_returns,
    )
    assert v_smooth.passed is True
    assert v_choppy.passed is True
    assert v_smooth.fitness_score >= v_choppy.fitness_score


def test_factor_whitelist_loaded_from_repo_ssot_yaml() -> None:
    from pathlib import Path

    from alpharsix_rsi.domain.policies import ALLOWED_FACTOR_KEYS, load_allowed_factor_keys

    ssot = Path(__file__).resolve().parents[3] / "config" / "alpha-rsi-factors.yaml"
    assert ssot.is_file()
    loaded = load_allowed_factor_keys(ssot)
    assert loaded == ALLOWED_FACTOR_KEYS
    assert {"session_bucket", "atr_pct_rank_60m", "move_5s_atr_ratio", "spread_atr_ratio"} <= loaded

