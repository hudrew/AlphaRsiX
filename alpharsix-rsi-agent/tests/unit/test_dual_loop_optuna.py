from __future__ import annotations

from fastapi.testclient import TestClient

from alpharsix_rsi.analytics.optuna_search import suggest_l1_params_with_engine
from alpharsix_rsi.domain.schemas import BudgetCheckRequest
from alpharsix_rsi.harness.orchestration.budget import check_campaign_budget
from alpharsix_rsi.main import app


def test_suggest_l1_params_respects_bounds_and_max_mutated_params() -> None:
    bounds = {
        "InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05},
        "InpAtrPctMax": {"min": 0.60, "max": 0.95, "step": 0.05},
        "InpMaxHoldBars": {"min": 10, "max": 60, "step": 5, "integer": True},
        "InpMinRsiGap": {"min": 5, "max": 25, "step": 1, "integer": True},
    }
    past = [
        {"fitness_score": 0.25, "params": {"InpMaxSpreadAtrRatio": 0.25, "InpAtrPctMax": 0.80, "InpMaxHoldBars": 30}},
        {"fitness_score": 0.42, "params": {"InpMaxSpreadAtrRatio": 0.20, "InpAtrPctMax": 0.85, "InpMaxHoldBars": 25}},
    ]
    params, engine = suggest_l1_params_with_engine(bounds, past, max_mutated_params=2, seed=101)
    assert engine in {"optuna-tpe", "deterministic-local-fallback"}
    assert 1 <= len(params) <= 2
    for key, val in params.items():
        spec = bounds[key]
        assert float(spec["min"]) <= val <= float(spec["max"])


def test_budget_circuit_breakers_cover_tokens_wall_time_patience_and_completion() -> None:
    tok = check_campaign_budget(
        BudgetCheckRequest(
            current_generation=3,
            max_generations=20,
            token_usage_total=250_000,
            max_total_tokens=200_000,
            consecutive_no_improve=0,
            early_stop_patience=5,
            elapsed_min=10.0,
            max_wall_time_min=120,
        )
    )
    assert tok.should_stop is True
    assert tok.status == "BUDGET_EXCEEDED"

    wall = check_campaign_budget(
        BudgetCheckRequest(
            current_generation=3,
            max_generations=20,
            token_usage_total=10_000,
            max_total_tokens=200_000,
            consecutive_no_improve=0,
            early_stop_patience=5,
            elapsed_min=125.0,
            max_wall_time_min=120,
        )
    )
    assert wall.should_stop is True
    assert wall.status == "BUDGET_EXCEEDED"

    early = check_campaign_budget(
        BudgetCheckRequest(
            current_generation=6,
            max_generations=20,
            token_usage_total=10_000,
            max_total_tokens=200_000,
            consecutive_no_improve=5,
            early_stop_patience=5,
            elapsed_min=15.0,
            max_wall_time_min=120,
        )
    )
    assert early.should_stop is True
    assert early.status == "EARLY_STOPPED"

    done = check_campaign_budget(
        BudgetCheckRequest(
            current_generation=20,
            max_generations=20,
            token_usage_total=50_000,
            max_total_tokens=200_000,
            consecutive_no_improve=0,
            early_stop_patience=5,
            elapsed_min=30.0,
            max_wall_time_min=120,
        )
    )
    assert done.should_stop is True
    assert done.status == "COMPLETED"


def test_run_dual_loop_endpoint_returns_trace_mutated_keys_and_search_engine() -> None:
    client = TestClient(app)
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "campaign_id": "camp_optuna_test",
            "symbol": "XAUUSD",
            "generation": 2,
            "evolution_level": "L1_SET",
            "base_set_content": "InpMaxSpreadAtrRatio=0.35\nInpAtrPctMax=0.90\n",
            "param_bounds": {
                "InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05},
                "InpAtrPctMax": {"min": 0.60, "max": 0.95, "step": 0.05},
            },
            "past_trials": [
                {"generation": 1, "final_verdict": "PASSED", "fitness_score": 0.31, "params": {"InpMaxSpreadAtrRatio": 0.30}}
            ],
            "max_mutated_params": 2,
            "max_retries": 2,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["final_status"] == "AWAITING_MT5_HARNESS"
    assert body["awaiting_mt5_harness"] is True
    assert body["search_engine"] in {"optuna-tpe", "deterministic-local-fallback"}
    assert len(body["mutated_param_keys"]) >= 1
    assert len(body["llm_trace_sha256"]) == 64
    assert isinstance(body["hypothesis"], dict)
    assert body["hypothesis"].get("title")


def test_continuous_rejection_objective_ranks_near_pass_above_bad_trials() -> None:
    from alpharsix_rsi.analytics.optuna_search import _effective_trial_objective

    near_pass = {
        "final_verdict": "REJECTED_GATES",
        "reject_code": "GATE_MIN_TRADES",
        "oos_metrics": {"pf": 1.40, "calmar": 1.10, "wfa_profitable_fold_ratio": 0.75},
    }
    poor_rejected = {
        "final_verdict": "REJECTED_GATES",
        "reject_code": "GATE_MIN_TRADES",
        "oos_metrics": {"pf": 0.40, "calmar": -1.50, "wfa_profitable_fold_ratio": 0.10},
    }
    compile_fail = {"final_verdict": "FAILED_COMPILE", "reject_code": "MT5_COMPILE_ERROR"}
    late_pass = {
        "final_verdict": "PASSED",
        "fitness_score": 0.85,
        "gates_verdict": {"raw_fitness_score": 1.95},
    }

    obj_near = _effective_trial_objective(near_pass)
    obj_poor = _effective_trial_objective(poor_rejected)
    obj_compile = _effective_trial_objective(compile_fail)
    obj_pass = _effective_trial_objective(late_pass)

    assert obj_near is not None and obj_poor is not None and obj_compile is not None and obj_pass is not None
    assert obj_pass == 1.95
    assert obj_compile < obj_poor < obj_near < 0.0 < obj_pass


def test_l2_preserve_base_params_wires_stress_slippage_multiplier_and_audits_clean() -> None:
    from alpharsix_rsi.agents.mutators.l2_dsl_mutator import render_l2_entry_filter_mqh
    from alpharsix_rsi.domain.schemas import L2DslRenderRequest

    res = render_l2_entry_filter_mqh(L2DslRenderRequest(preserve_base_params=True))
    assert "AlphaStressSlippageMult" in res.rendered_source
    assert "MathMax(1.0, AlphaStressSlippageMult)" in res.rendered_source
    assert res.audit_report.passed is True


def test_l1_mutator_honors_bounded_llm_param_targets_and_blocks_out_of_subset_keys() -> None:
    from alpharsix_rsi.agents.mutators.l1_set_mutator import propose_l1_set_mutation
    from alpharsix_rsi.domain.schemas import L1MutationProposalRequest

    res = propose_l1_set_mutation(
        L1MutationProposalRequest(
            symbol="XAUUSD",
            generation=1,
            base_set_content="InpFast=10\nInpSlow=30\nInpRisk=1.0\n",
            param_bounds={
                "InpFast": {"min": 4, "max": 20, "step": 2, "integer": True},
                "InpSlow": {"min": 20, "max": 60, "step": 5, "integer": True},
                "InpRisk": {"min": 0.5, "max": 2.0, "step": 0.5},
            },
            target_param_keys=["InpFast", "InpSlow"],
            max_mutated_params=2,
            l1_param_targets={"InpFast": 99.0, "InpRisk": 2.0},  # InpFast clamped to 20; InpRisk ignored
        )
    )
    by_param = {ch.param: ch.new_value for ch in res.mutated_params}
    assert by_param["InpFast"] == "20"
    assert "InpRisk" not in by_param


def test_structured_strategist_llm_parses_l1_param_targets(monkeypatch) -> None:
    from alpharsix_rsi.agents.llm_factory import LlmJsonResult, ProviderTarget
    from alpharsix_rsi.agents.nodes import strategist_llm
    from alpharsix_rsi.config import Settings

    monkeypatch.setattr(
        strategist_llm,
        "resolve_provider",
        lambda *a, **kw: ProviderTarget("openai", "gpt-4o-mini", "https://api.example/v1", "sk-test"),
    )
    monkeypatch.setattr(
        strategist_llm,
        "invoke_json_chat_sync",
        lambda **kw: LlmJsonResult(
            parsed={
                "hypothesis": {
                    "title": "Tighten fast MA",
                    "target_slot": "L1_SET",
                    "rationale": "Reduce lag in M15 momentum",
                    "evidence_summary": "Past 5 trials improved PF with lower InpFast",
                    "proposed_change": "Set InpFast=8",
                    "falsification_criteria": "OOS expectancy > baseline and PF >= 1.15",
                },
                "l1_param_targets": {"InpFast": 8, "BadBool": True, "BadNaN": float("nan")},
            },
            token_usage=123,
            provider="openai",
            model="gpt-4o-mini",
        ),
    )

    out = strategist_llm.invoke_structured_strategist_llm(
        settings=Settings(),
        override_provider="openai",
        role_models=None,
        system_prompt="sys",
        user_payload={},
        evolution_level="L1_SET",
    )
    assert out.hypothesis is not None
    assert out.l1_param_targets == {"InpFast": 8.0}
