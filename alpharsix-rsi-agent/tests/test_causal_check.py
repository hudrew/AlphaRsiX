from fastapi.testclient import TestClient

from alpharsix_rsi.harness.guardrails.causal_check import inject_future_perturbation
from alpharsix_rsi.main import create_app


def _sample_rows() -> list[dict]:
    return [
        {
            "signal_uid": "sig_1",
            "open_time_utc_ms": 1_000,
            "signal_action": "EXECUTED",
            "direction": "BUY",
            "session_bucket": "LONDON_CORE",
            "regime_state": "TREND",
            "atr_pct_rank_60m": 0.62,
            "move_5s_atr_ratio": 0.31,
            "spread_atr_ratio": 0.08,
        },
        {
            "signal_uid": "sig_2",
            "open_time_utc_ms": 2_000,
            "signal_action": "FILTERED_BY_SLOT",
            "direction": "SELL",
            "session_bucket": "NY_OVERLAP",
            "regime_state": "RANGE",
            "atr_pct_rank_60m": 0.45,
            "move_5s_atr_ratio": 0.12,
            "spread_atr_ratio": 0.05,
        },
        {
            "signal_uid": "sig_future",
            "open_time_utc_ms": 5_000,
            "signal_action": "EXECUTED",
            "direction": "BUY",
            "session_bucket": "NY_LATE",
            "regime_state": "HIGH_VOL",
            "atr_pct_rank_60m": 0.88,
            "move_5s_atr_ratio": 1.25,
            "spread_atr_ratio": 0.11,
        },
    ]


def test_causal_check_passes_when_only_future_perturbed() -> None:
    base = _sample_rows()
    pert = inject_future_perturbation(base, cutoff_utc_ms=2_000, multiplier=25.0)
    client = TestClient(create_app())
    resp = client.post(
        "/internal/rsi/guardrails/causal-check",
        json={
            "cutoff_utc_ms": 2_000,
            "baseline_snapshots": base,
            "perturbed_snapshots": pert,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["passed"] is True
    assert body["checked_count"] == 2
    assert body["reject_code"] is None


def test_causal_check_catches_lookahead_leakage() -> None:
    base = _sample_rows()
    pert = inject_future_perturbation(base, cutoff_utc_ms=2_000)
    pert[0]["move_5s_atr_ratio"] = 0.99  # Simulate lookahead leak into t <= cutoff
    client = TestClient(create_app())
    resp = client.post(
        "/internal/rsi/guardrails/causal-check",
        json={
            "cutoff_utc_ms": 2_000,
            "baseline_snapshots": base,
            "perturbed_snapshots": pert,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["passed"] is False
    assert body["reject_code"] == "CAUSAL_LEAKAGE_DETECTED"
    assert body["first_mismatch_uid"] == "sig_1"
    assert body["first_mismatch_field"] == "move_5s_atr_ratio"


def test_causal_check_catches_missing_historical_signal() -> None:
    base = _sample_rows()
    pert = [r for r in base if r["signal_uid"] != "sig_2"]
    client = TestClient(create_app())
    resp = client.post(
        "/internal/rsi/guardrails/causal-check",
        json={
            "cutoff_utc_ms": 2_000,
            "baseline_snapshots": base,
            "perturbed_snapshots": pert,
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["passed"] is False
    assert body["first_mismatch_uid"] == "sig_2"
    assert body["first_mismatch_field"] == "PRESENCE"
