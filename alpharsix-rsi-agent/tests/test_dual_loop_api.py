from fastapi.testclient import TestClient

from alpharsix_rsi.main import create_app


def _client() -> TestClient:
    return TestClient(create_app())


def test_run_dual_loop_rejects_holdout() -> None:
    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "HOLDOUT",
            "evolution_level": "L1",
            "base_set_content": "StopLoss=200||100||10||500||N\n",
        },
    )
    assert resp.status_code == 403


def test_run_dual_loop_l1_returns_audited_candidate_awaiting_tester() -> None:
    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L1",
            "current_generation": 0,
            "max_generations": 1,
            "base_set_content": "StopLoss=200||100||10||500||Y\nTakeProfit=400||100||20||1000||Y\n",
            "param_bounds": {
                "StopLoss": {"min": 100, "max": 500, "step": 10},
                "TakeProfit": {"min": 100, "max": 1000, "step": 20},
            },
            "max_mutated_params": 2,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["proposed_mutation_type"] == "L1_SET"
    assert body["awaiting_mt5_harness"] is True
    assert body["final_status"] == "AWAITING_MT5_HARNESS"
    assert body["best_fitness_score"] == 0.0
    assert len(body["artifact_sha256"]) == 64
    assert len(body["steps"]) == 1
