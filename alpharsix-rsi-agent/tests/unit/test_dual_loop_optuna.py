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
