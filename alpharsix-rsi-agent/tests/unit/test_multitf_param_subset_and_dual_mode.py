from __future__ import annotations

import asyncio

import pytest
from fastapi.testclient import TestClient

from alpharsix_rsi.agents.mutators.l1_set_mutator import propose_l1_set_mutation
from alpharsix_rsi.agents.nodes.analyst import run_analyst_diagnosis
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.schemas import (
    DiagnosisRequest,
    FeatureSnapshot,
    L1MutationProposalRequest,
)
from alpharsix_rsi.main import create_app


def _sample_snapshots(role: str = "TRAIN", count: int = 32) -> list[FeatureSnapshot]:
    items: list[FeatureSnapshot] = []
    for i in range(count):
        is_asia = i % 2 == 0
        r_val = -0.6 if is_asia else 0.9
        items.append(
            FeatureSnapshot(
                schema_version="1.0",
                run_mode="BACKTEST",
                dataset_role=role,
                source_ref_id="src_unit_v13",
                signal_uid=f"sig_{role}_{i}",
                deal_ticket=1000 + i,
                magic_number=3001,
                symbol="XAUUSD",
                direction="BUY" if i % 3 else "SELL",
                signal_action="EXECUTED",
                open_time_utc_ms=1_750_000_000_000 + i * 900_000,
                close_time_utc_ms=1_750_000_600_000 + i * 900_000,
                session_bucket="ASIA" if is_asia else "LONDON",
                hour_utc=2 if is_asia else 9,
                weekday_utc=2,
                atr_m1_pips=12.0,
                atr_m5_pips=22.0,
                atr_pct_rank_60m=0.8 if is_asia else 0.4,
                spread_atr_ratio=0.42 if is_asia else 0.14,
                spread_pips=3.5 if is_asia else 1.2,
                net_profit_usd=r_val * 100.0,
                r_multiple=r_val,
                mfe_atr=1.8,
                mae_atr=0.7,
                hold_duration_sec=600,
            )
        )
    return items


def test_l1_mutator_restricts_mutations_to_target_param_keys() -> None:
    base_set = "InpRsiPeriod=14||6||2||30||Y\nInpSlAtr=1.5||0.5||0.25||4.0||Y\nInpTpAtr=3.0||1.0||0.5||6.0||Y\n"
    bounds = {
        "InpRsiPeriod": {"min": 6, "max": 30, "step": 2, "integer": True},
        "InpSlAtr": {"min": 0.5, "max": 4.0, "step": 0.25, "integer": False},
        "InpTpAtr": {"min": 1.0, "max": 6.0, "step": 0.5, "integer": False},
    }
    res = propose_l1_set_mutation(
        L1MutationProposalRequest(
            base_set_content=base_set,
            param_bounds=bounds,
            max_mutated_params=3,
            generation_no=2,
            timeframe="H1",
            target_param_keys=["InpRsiPeriod"],
            research_prompt="Focus only on RSI period sensitivity on H1",
            dataset_role="TRAIN_VALID",
        )
    )
    assert res.mutated_params, "Expected selected parameter to be mutated"
    assert set(res.mutated_params.keys()) == {"InpRsiPeriod"}
    assert "InpSlAtr=1.5" in res.proposed_set_content
    assert "InpTpAtr=3.0" in res.proposed_set_content
    assert "H1" in res.rationale


def test_l1_mutator_fail_closed_when_target_param_keys_match_nothing() -> None:
    base_set = "InpRsiPeriod=14\nInpSlAtr=1.5\n"
    bounds = {
        "InpRsiPeriod": {"min": 6, "max": 30, "step": 2, "integer": True},
        "InpSlAtr": {"min": 0.5, "max": 4.0, "step": 0.25, "integer": False},
    }
    res = propose_l1_set_mutation(
        L1MutationProposalRequest(
            base_set_content=base_set,
            param_bounds=bounds,
            max_mutated_params=2,
            generation_no=1,
            target_param_keys=["UnknownParam"],
            dataset_role="TRAIN_VALID",
        )
    )
    assert res.mutated_params == {}
    assert "InpRsiPeriod=14" in res.proposed_set_content
    assert "InpSlAtr=1.5" in res.proposed_set_content


def test_dual_loop_api_differentiates_timeframes_respects_subset_and_blocks_holdout() -> None:
    client = TestClient(create_app())
    common = {
        "symbol": "XAUUSD",
        "dataset_role": "TRAIN_VALID",
        "evolution_level": "L1_SET",
        "current_generation": 0,
        "max_generations": 1,
        "base_set_content": "StopLoss=200||100||10||500||Y\nTakeProfit=400||100||20||1000||Y\n",
        "param_bounds": {
            "StopLoss": {"min": 100, "max": 500, "step": 10, "integer": True},
            "TakeProfit": {"min": 100, "max": 1000, "step": 20, "integer": True},
        },
        "max_mutated_params": 2,
        "target_param_keys": ["StopLoss"],
        "research_mode": "GUIDED",
        "research_prompt": "Tighten StopLoss while keeping TakeProfit fixed",
    }
    r_m5 = client.post("/internal/rsi/evolution/run-dual-loop", json={**common, "timeframe": "M5"})
    r_h1 = client.post("/internal/rsi/evolution/run-dual-loop", json={**common, "timeframe": "H1"})
    assert r_m5.status_code == 200
    assert r_h1.status_code == 200
    b_m5 = r_m5.json()
    b_h1 = r_h1.json()
    assert b_m5["candidate_fingerprint"] != b_h1["candidate_fingerprint"]
    assert set(b_m5["mutated_params"].keys()).issubset({"StopLoss"})
    assert "TakeProfit=400" in b_m5["proposed_artifact_content"]

    r_holdout = client.post(
        "/internal/rsi/evolution/run-dual-loop",
        json={**common, "timeframe": "H1", "dataset_role": "HOLDOUT"},
    )
    assert r_holdout.status_code == 403


def test_analyst_dual_mode_auto_vs_guided_and_holdout_firewall() -> None:
    settings = Settings()
    snaps = _sample_snapshots("TRAIN", 36)

    auto_res = asyncio.run(
        run_analyst_diagnosis(
            DiagnosisRequest(
                symbol="XAUUSD",
                x_factor="session_bucket",
                y_factor="atr_pct_rank_60m",
                provider="local-deterministic",
                research_mode="AUTO",
                timeframe="M15",
                ea_param_names=["InpRsiPeriod", "InpSlAtr", "InpTpAtr"],
                snapshots=snaps,
            ),
            settings,
        )
    )
    guided_res = asyncio.run(
        run_analyst_diagnosis(
            DiagnosisRequest(
                symbol="XAUUSD",
                x_factor="session_bucket",
                y_factor="atr_pct_rank_60m",
                provider="local-deterministic",
                research_mode="GUIDED",
                user_prompt="Inspect Asia session spread spike and tune InpSlAtr / InpTpAtr",
                timeframe="M15",
                ea_param_names=["InpRsiPeriod", "InpSlAtr", "InpTpAtr"],
                snapshots=snaps,
            ),
            settings,
        )
    )

    assert auto_res.research_mode == "AUTO"
    assert guided_res.research_mode == "GUIDED"
    assert guided_res.timeframe == "M15"
    assert guided_res.user_prompt == "Inspect Asia session spread spike and tune InpSlAtr / InpTpAtr"
    assert auto_res.input_stats_sha256 != guided_res.input_stats_sha256
    assert guided_res.hypotheses
    assert any(
        "InpSlAtr" in h.proposed_change or "InpTpAtr" in h.proposed_change
        for h in guided_res.hypotheses
    )

    holdout_snaps = _sample_snapshots("HOLDOUT", 4)
    with pytest.raises(HoldoutAccessDenied):
        asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(
                    symbol="XAUUSD",
                    provider="local-deterministic",
                    research_mode="GUIDED",
                    user_prompt="Attempt guided read on blind set",
                    snapshots=holdout_snaps,
                ),
                settings,
            )
        )
