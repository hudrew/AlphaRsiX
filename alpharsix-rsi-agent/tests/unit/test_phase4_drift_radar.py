from fastapi.testclient import TestClient

from alpharsix_rsi.main import create_app


def test_drift_radar_healthy_and_retire_suggested() -> None:
    client = TestClient(create_app())

    healthy = client.post(
        "/internal/rsi/monitoring/evaluate-drift",
        json={
            "oos_baseline_expectancy_r": 0.25,
            "live_r_multiples": [0.3, -0.2, 0.5, 0.4, -0.1, 0.6] * 5,
            "baseline_feature_values": [0.2, 0.3, 0.4, 0.5, 0.6, 0.7] * 5,
            "live_feature_values": [0.22, 0.31, 0.39, 0.52, 0.58, 0.68] * 5,
            "expected_slippage_pips": 0.5,
            "live_avg_slippage_pips": 0.55,
        },
    )
    assert healthy.status_code == 200
    hb = healthy.json()
    assert hb["drift_state"] == "HEALTHY"
    assert hb["auto_live_change_allowed"] is False

    decayed = client.post(
        "/internal/rsi/monitoring/evaluate-drift",
        json={
            "oos_baseline_expectancy_r": 0.30,
            "live_r_multiples": [-0.5, -0.4, -0.6, 0.1, -0.5, -0.3] * 6,
            "baseline_feature_values": [0.1, 0.2, 0.25, 0.3, 0.35, 0.4] * 5,
            "live_feature_values": [0.75, 0.80, 0.85, 0.90, 0.92, 0.95] * 5,
            "expected_slippage_pips": 0.4,
            "live_avg_slippage_pips": 0.95,
        },
    )
    assert decayed.status_code == 200
    db = decayed.json()
    assert db["drift_state"] == "RETIRE_SUGGESTED"
    assert db["psi_score"] >= 0.25
    assert db["cusum_stat"] >= 4.0
    assert db["slippage_overrun_ratio"] >= 1.8
    assert db["auto_live_change_allowed"] is False
