from __future__ import annotations

from fastapi.testclient import TestClient

from alpharsix_rsi.main import create_app


def test_evaluate_gates_endpoint_pass_and_reject() -> None:
    client = TestClient(create_app())

    pass_payload = {
        "oos_trades": 140,
        "is_expectancy": 0.40,
        "oos_expectancy": 0.30,
        "wfa_profitable_fold_ratio": 0.75,
        "stress_expectancy": 0.18,
        "stress_pf": 1.32,
        "center_fitness": 1.20,
        "plateau_neighbor_avg_fitness": 0.96,
        "plateau_has_cliff_loss": False,
        "oos_calmar": 2.1,
        "oos_pf": 1.55,
        "dd_penalty": 0.90,
        "total_trials_n": 10,
        "oos_trade_returns": [0.3] * 135 + [2.5] * 5,
    }
    resp = client.post("/internal/rsi/verification/evaluate-gates", json=pass_payload)
    assert resp.status_code == 200
    body = resp.json()
    assert body["passed"] is True
    assert body["reject_code"] is None
    assert body["fitness_score"] > 0.0
    assert 0.0 < body["deflated_penalty"] < 1.0

    fail_payload = dict(pass_payload, oos_trades=45)
    resp_fail = client.post("/internal/rsi/verification/evaluate-gates", json=fail_payload)
    assert resp_fail.status_code == 200
    body_fail = resp_fail.json()
    assert body_fail["passed"] is False
    assert body_fail["reject_code"] == "GATE_MIN_TRADES"
    assert body_fail["fitness_score"] == 0.0


def test_propose_l1_endpoint_bounds_and_holdout_firewall() -> None:
    client = TestClient(create_app())

    req = {
        "symbol": "XAUUSD",
        "dataset_role": "TRAIN_VALID",
        "generation": 1,
        "base_set_content": "InpMaxSpreadAtrRatio=0.35\nInpMinAtrPips=8.0\nInpBreakoutBars=12\n",
        "param_bounds": {
            "InpMaxSpreadAtrRatio": {"min": 0.15, "max": 0.50, "step": 0.05},
            "InpMinAtrPips": {"min": 4.0, "max": 20.0, "step": 1.0},
            "InpBreakoutBars": {"min": 6, "max": 24, "step": 2, "integer": True},
        },
        "max_mutated_params": 2,
    }
    resp = client.post("/internal/rsi/evolution/propose-l1", json=req)
    assert resp.status_code == 200
    body = resp.json()
    assert body["mutation_type"] == "L1_SET"
    assert 1 <= len(body["mutated_params"]) <= 2
    assert len(body["artifact_sha256"]) == 64
    assert "--- base.set" in body["mutation_diff_text"]
    for ch in body["mutated_params"]:
        val = float(ch["new_value"])
        assert ch["min_bound"] <= val <= ch["max_bound"]

    # HOLDOUT must be physically rejected with HTTP 403
    blocked = dict(req, dataset_role="HOLDOUT")
    resp_blocked = client.post("/internal/rsi/evolution/propose-l1", json=blocked)
    assert resp_blocked.status_code == 403
