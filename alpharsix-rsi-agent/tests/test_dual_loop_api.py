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


def test_run_dual_loop_blocks_duplicate_failed_lesson() -> None:
    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L1_SET",
            "current_generation": 0,
            "max_generations": 1,
            "base_set_content": "StopLoss=200||100||10||500||Y\n",
            "param_bounds": {"StopLoss": {"min": 100, "max": 500, "step": 10}},
            "hypothesis": {
                "title": "Tighten spread threshold during Asia session",
                "target_slot": "L1_SET",
                "rationale": "High spread ratio in Asia degrades expectancy.",
                "evidence_summary": "n=45, expectancy_r=-0.25, PF=0.72",
                "proposed_change": "Reduce InpMaxSpreadAtrRatio from 0.35 to 0.25",
                "falsification_criteria": "OOS PF improves >= 0.08 with >= 100 trades",
            },
            "failed_lessons": [
                {
                    "target_slot": "L1_SET",
                    "summary_text": "Tighten spread threshold during Asia session",
                    "actionable_rule": "Reduce InpMaxSpreadAtrRatio from 0.35 to 0.25",
                }
            ],
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["awaiting_mt5_harness"] is False
    assert body["steps"][0]["critic_verdict"] == "REJECTED"
    assert body["steps"][0]["final_status"] == "REJECTED_CRITIC"


def test_run_dual_loop_l3_exit_and_graph_early_stop() -> None:
    from alpharsix_rsi.agents.graph import run_dual_loop_evolution
    from alpharsix_rsi.domain.schemas import HypothesisSpec

    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L3_SLOT_CODE",
            "max_generations": 1,
            "l3_exit": {
                "rules": [
                    {
                        "combinator": "ALL",
                        "conditions": [
                            {"feature": "unrealized_r", "op": ">=", "threshold": 1.2},
                            {"feature": "spread_atr_ratio", "op": ">", "threshold": 0.45},
                        ],
                        "action": "ALPHA_EXIT_TRAIL_BE",
                        "comment": "Protect profit on spread spike",
                    }
                ]
            },
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["proposed_mutation_type"] == "L3_SLOT_CODE"
    assert body["awaiting_mt5_harness"] is True
    assert "AlphaEvalExit" in body["proposed_artifact_content"]

    # Non-best PASSED trial must still record PASSED (not REJECTED_GATES) and consecutive failures must early-stop
    def _propose(gen: int, _retry: int, _fb: str | None) -> tuple[HypothesisSpec, str]:
        return (
            HypothesisSpec(
                title=f"Gen {gen} distinct ATR filter experiment",
                target_slot="L1_SET",
                rationale="Test distinct ATR range.",
                evidence_summary="n=120, expectancy_r=0.22",
                proposed_change=f"Adjust bound #{gen} within plateau",
                falsification_criteria="OOS PF >= 1.20 and WFA folds >= 60%",
            ),
            "// clean slot\n",
        )

    scores = {1: (True, 1.5), 2: (True, 1.2), 3: (False, 0.0)}
    res = run_dual_loop_evolution(
        max_generations=5,
        early_stop_patience=2,
        propose_fn=_propose,
        compile_fn=lambda _src, _r: (True, "ok"),
        eval_fn=lambda _src, g: scores.get(g, (False, 0.0)),
    )
    assert res.final_status == "EARLY_STOPPED"
    assert res.generations_run == 3
    assert res.steps[1].final_status == "PASSED"
    assert res.steps[2].final_status == "REJECTED_GATES"


def test_run_dual_loop_preserves_l2_l3_context_and_accounts_tokens() -> None:
    client = _client()
    # L2_DSL without explicit l2_dsl must NOT fall back to L1_SET when l2_dsl_context is passed
    r_l2 = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L2_DSL",
            "current_generation": 1,
            "max_generations": 1,
            "l2_dsl_context": {"blocked_sessions": ["ROLLOVER", "ASIA"]},
            "seed_diagnosis": {
                "hypotheses": [
                    {
                        "title": "Block rollover spikes",
                        "target_slot": "L2_DSL",
                        "rationale": "Rollover spread widens sharply.",
                        "evidence_summary": "n=40, expectancy_r=-0.42",
                        "proposed_change": "Block ROLLOVER and spread_atr_ratio > 0.29",
                        "falsification_criteria": "WFA OOS PF improves >= 0.10 with >= 100 trades",
                    }
                ]
            },
        },
    )
    assert r_l2.status_code == 200
    b_l2 = r_l2.json()
    assert b_l2["proposed_mutation_type"] == "L2_DSL"
    assert b_l2["token_usage"] > 0
    assert len(b_l2["llm_trace_sha256"]) == 64
    assert "AlphaAllowEntry" in b_l2["proposed_artifact_content"]

    # L3_SLOT_CODE with l3_slot_context must generate audited exit rule without collapsing to L1
    r_l3 = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L3_SLOT_CODE",
            "current_generation": 2,
            "max_generations": 1,
            "l3_slot_context": {"max_hold_duration_sec": 1800},
        },
    )
    assert r_l3.status_code == 200
    b_l3 = r_l3.json()
    assert b_l3["proposed_mutation_type"] == "L3_SLOT_CODE"
    assert "AlphaEvalExit" in b_l3["proposed_artifact_content"]

    # L1 with past_trials returns mutated_param_keys and search_engine
    r_l1 = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={
            "symbol": "XAUUSD",
            "dataset_role": "TRAIN_VALID",
            "evolution_level": "L1_SET",
            "current_generation": 3,
            "max_generations": 1,
            "base_set_content": "StopLoss=200\nTakeProfit=400\n",
            "param_bounds": {
                "StopLoss": {"min": 100, "max": 500, "step": 10, "integer": True},
                "TakeProfit": {"min": 200, "max": 800, "step": 20, "integer": True},
            },
            "past_trials": [
                {"params": {"StopLoss": 180, "TakeProfit": 420}, "fitness_score": 1.35},
                {"params": {"StopLoss": 250, "TakeProfit": 360}, "fitness_score": 0.92},
            ],
        },
    )
    assert r_l1.status_code == 200
    b_l1 = r_l1.json()
    assert b_l1["proposed_mutation_type"] == "L1_SET"
    assert len(b_l1["mutated_param_keys"]) >= 1
    assert b_l1["search_engine"] in ("optuna-tpe", "deterministic-local-fallback")
