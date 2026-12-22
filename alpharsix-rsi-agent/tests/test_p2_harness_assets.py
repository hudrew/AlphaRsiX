from __future__ import annotations

from fastapi.testclient import TestClient

from alpharsix_rsi.agents.graph import EvolutionGraphState, run_dual_loop_evolution
from alpharsix_rsi.agents.nodes.mutator import propose_l1_set_mutation
from alpharsix_rsi.agents.prompts import load_versioned_prompt
from alpharsix_rsi.domain.schemas import (
    HypothesisSpec,
    L1MutationProposalRequest,
)
from alpharsix_rsi.main import create_app


def _client() -> TestClient:
    return TestClient(create_app())


def test_versioned_prompts_and_analyst_trace_sha256() -> None:
    for version in ("analyst_v1", "strategist_v1", "critic_v1", "reflector_v1"):
        vp = load_versioned_prompt(version)
        assert len(vp.sha256) == 64
        assert len(vp.content) > 20

    client = _client()
    snaps = [
        {
            "signal_uid": f"sig_{i}",
            "source_ref_id": "bt_p2_01",
            "symbol": "XAUUSD",
            "run_mode": "BACKTEST",
            "dataset_role": "TRAIN_VALID",
            "signal_action": "EXECUTED",
            "direction": "BUY",
            "open_time_utc_ms": 1750000000000 + i * 60_000,
            "session_bucket": "ASIA" if i % 2 == 0 else "LONDON",
            "hour_utc": 3 if i % 2 == 0 else 10,
            "weekday_utc": 2,
            "atr_pct_rank_60m": 0.25 if i % 2 == 0 else 0.75,
            "spread_atr_ratio": 0.45 if i % 2 == 0 else 0.15,
            "net_profit_usd": -25.0 if i % 2 == 0 else 45.0,
            "r_multiple": -1.0 if i % 2 == 0 else 1.8,
        }
        for i in range(40)
    ]
    resp = client.post(
        "/internal/rsi/attribution/ai-diagnose",
        json={
            "symbol": "XAUUSD",
            "x_factor": "session_bucket",
            "y_factor": "atr_pct_rank_60m",
            "provider": "mock",
            "snapshots": snaps,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["prompt_version"] == "analyst_v1"
    assert len(body["prompt_sha256"]) == 64
    assert len(body["trace_sha256"]) == 64


def test_slot_boundary_guardrail_endpoint() -> None:
    client = _client()

    ok_resp = client.post(
        "/internal/rsi/guardrails/verify-slot-boundary",
        json={
            "modified_files": ["Slots/AlphaEntryFilter.mqh"],
            "allowed_slots": ["Slots/AlphaEntryFilter.mqh", "Slots/AlphaParams.mqh"],
            "expected_core_manifest_sha256": "a" * 64,
            "actual_core_manifest_sha256": "a" * 64,
            "mutated_param_count": 2,
            "max_mutated_params": 3,
        },
    )
    assert ok_resp.status_code == 200
    assert ok_resp.json()["passed"] is True
    assert ok_resp.json()["violations"] == []

    bad_resp = client.post(
        "/internal/rsi/guardrails/verify-slot-boundary",
        json={
            "modified_files": [
                "Core/FeatureExtractor.mqh",
                "Slots/../Core/RiskGuard.mqh",
                "Slots/Unlisted.mqh",
            ],
            "allowed_slots": ["Slots/AlphaEntryFilter.mqh"],
            "expected_core_manifest_sha256": "a" * 64,
            "actual_core_manifest_sha256": "b" * 64,
            "mutated_param_count": 5,
            "max_mutated_params": 3,
        },
    )
    assert bad_resp.status_code == 200
    body = bad_resp.json()
    assert body["passed"] is False
    joined = "\n".join(body["violations"])
    assert "IMMUTABLE_CORE_VIOLATION" in joined
    assert "PATH_TRAVERSAL" in joined
    assert "UNLISTED_SLOT_FILE" in joined
    assert "CORE_MANIFEST_HASH_MISMATCH" in joined
    assert "PARAM_DOF_EXCEEDED" in joined


def test_l1_mutator_uses_past_trials_and_stays_in_bounds() -> None:
    resp = propose_l1_set_mutation(
        L1MutationProposalRequest(
            symbol="XAUUSD",
            dataset_role="TRAIN_VALID",
            generation=7,
            base_set_content="StopLoss=200||100||10||500||Y\nTakeProfit=400||100||20||1000||Y\n",
            param_bounds={
                "StopLoss": {"min": 100, "max": 500, "step": 10},
                "TakeProfit": {"min": 100, "max": 1000, "step": 20},
            },
            max_mutated_params=2,
            past_trials=[
                {"params": {"StopLoss": 180, "TakeProfit": 420}, "fitness": 1.32},
                {"params": {"StopLoss": 220, "TakeProfit": 360}, "fitness": 0.85},
            ],
        )
    )
    assert 1 <= len(resp.mutated_params) <= 2
    by_name = {c.param: float(c.new_value) for c in resp.mutated_params}
    if "StopLoss" in by_name:
        assert 100 <= by_name["StopLoss"] <= 500
    if "TakeProfit" in by_name:
        assert 100 <= by_name["TakeProfit"] <= 1000
    assert len(resp.artifact_sha256) == 64


def test_graph_typed_state_and_causal_check_hook() -> None:
    state: EvolutionGraphState = {
        "campaign_id": "camp_1",
        "evolution_level": "L2_DSL",
        "generation": 1,
        "status": "RUNNING",
    }
    assert state["evolution_level"] == "L2_DSL"

    def _propose(gen: int, _retry: int, _fb: str | None) -> tuple[HypothesisSpec, str]:
        return (
            HypothesisSpec(
                title=f"Gen {gen} entry filter hypothesis",
                target_slot="L2_DSL",
                rationale="Avoid high spread spikes in low liquidity.",
                evidence_summary="n=110, expectancy_r=-0.20",
                proposed_change="Block spread_atr_ratio > 0.40",
                falsification_criteria="OOS PF >= 1.25",
            ),
            "// clean slot\n",
        )

    res = run_dual_loop_evolution(
        max_generations=2,
        early_stop_patience=3,
        propose_fn=_propose,
        compile_fn=lambda _src, _r: (True, "ok"),
        eval_fn=lambda _src, _g: (True, 1.5),
        causal_check_fn=lambda _src, _g: (False, "prefix drift at bar 128"),
    )
    assert res.generations_run == 2
    assert all(step.final_status == "REJECTED_GUARDRAIL" for step in res.steps)
    assert "prefix drift" in res.steps[0].note
