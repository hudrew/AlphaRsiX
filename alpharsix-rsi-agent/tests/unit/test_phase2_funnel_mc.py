from fastapi.testclient import TestClient

from alpharsix_rsi.analytics.optuna_search import suggest_l1_params
from alpharsix_rsi.main import create_app


def test_funnel_stage1_reject_and_stage3_neighbors() -> None:
    client = TestClient(create_app())

    r1 = client.post(
        "/internal/rsi/verification/funnel-decide",
        json={"stage": "STAGE1_SCREEN", "oos_trades": 45, "oos_expectancy": 0.25},
    )
    assert r1.status_code == 200
    assert r1.json()["proceed"] is False
    assert r1.json()["next_stage"] == "REJECTED"

    r2 = client.post(
        "/internal/rsi/verification/funnel-decide",
        json={
            "stage": "STAGE2_WFA_STRESS",
            "candidate_fitness": 1.85,
            "best_fitness_score": 1.60,
            "candidate_set_content": "InpMaxSpread=0.30\nInpAtrMult=1.50\n",
            "mutated_params": {"InpMaxSpread": 0.30, "InpAtrMult": 1.50},
            "param_bounds": {
                "InpMaxSpread": {"min": 0.10, "max": 0.60, "step": 0.05},
                "InpAtrMult": {"min": 0.80, "max": 3.00, "step": 0.10},
            },
            "delta_ratio": 0.10,
            "max_neighbor_points": 6,
        },
    )
    assert r2.status_code == 200
    body = r2.json()
    assert body["proceed"] is True
    assert body["next_stage"] == "STAGE3_PLATEAU"
    assert len(body["neighbor_sets"]) == 6
    for nb in body["neighbor_sets"]:
        assert 0.10 <= nb["param_values"]["InpMaxSpread"] <= 0.60
        assert 0.80 <= nb["param_values"]["InpAtrMult"] <= 3.00


def test_monte_carlo_reproducible_and_dd_ordering() -> None:
    client = TestClient(create_app())
    returns = [0.8, -0.5, 1.1, -0.7, 0.6, -0.4, 0.9, -0.6] * 15
    payload = {
        "oos_trade_returns_pct": returns,
        "iterations": 1000,
        "block_size": 5,
        "missed_fill_prob": 0.05,
        "seed": 123,
    }
    a = client.post("/internal/rsi/verification/monte-carlo", json=payload).json()
    b = client.post("/internal/rsi/verification/monte-carlo", json=payload).json()
    assert a == b
    assert a["sample_trades"] == 120
    assert a["dd50_pct"] <= a["dd95_pct"] <= a["dd99_pct"] <= a["max_dd_pct"]
    assert 0.0 <= a["daily_loss_breach_prob"] <= 1.0
    assert a["recommended_risk_per_trade_pct"] > 0.0


def test_budget_check_and_optuna_suggest() -> None:
    client = TestClient(create_app())
    early = client.post(
        "/internal/rsi/orchestration/budget-check",
        json={"current_generation": 8, "max_generations": 20, "consecutive_no_improve": 5, "early_stop_patience": 5},
    ).json()
    assert early["should_stop"] is True
    assert early["status"] == "EARLY_STOPPED"

    tok = client.post(
        "/internal/rsi/orchestration/budget-check",
        json={"current_generation": 2, "token_usage_total": 250000, "max_total_tokens": 200000},
    ).json()
    assert tok["should_stop"] is True
    assert tok["status"] == "BUDGET_EXCEEDED"

    suggested = suggest_l1_params(
        {"InpA": {"min": 1.0, "max": 5.0, "step": 0.5}, "InpB": {"min": 10, "max": 50, "step": 5}},
        [{"fitness_score": 1.5, "params": {"InpA": 2.5, "InpB": 25}}],
        max_mutated_params=2,
    )
    assert len(suggested) == 2
    assert 1.0 <= suggested["InpA"] <= 5.0
    assert 10.0 <= suggested["InpB"] <= 50.0
