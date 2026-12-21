from fastapi.testclient import TestClient

from alpharsix_rsi.main import create_app


def test_health_and_mock_diagnosis_endpoint() -> None:
    client = TestClient(create_app())
    h = client.get("/internal/rsi/health")
    assert h.status_code == 200
    health_body = h.json()
    assert health_body["status"] == "UP"
    assert health_body["holdoutIsolated"] is True
    providers = health_body["configuredProviders"]
    assert isinstance(providers, list)
    assert any(p["id"] == "mock" and p["configured"] is True for p in providers)
    for p in providers:
        assert "apiKey" not in p and "api_key" not in p

    snaps = [
        {
            "run_mode": "BACKTEST",
            "dataset_role": "TRAIN",
            "source_ref_id": "fixture_bt",
            "signal_uid": f"sig_{i}",
            "symbol": "XAUUSD",
            "direction": "BUY",
            "signal_action": "EXECUTED",
            "open_time_utc_ms": 1766000000000 + i * 60000,
            "session_bucket": "NY_OVERLAP" if i < 20 else "ROLLOVER",
            "hour_utc": 14 if i < 20 else 22,
            "weekday_utc": 3,
            "atr_pct_rank_60m": 0.60 if i < 20 else 0.15,
            "move_5s_atr_ratio": 0.35,
            "spread_atr_ratio": 0.12 if i < 20 else 0.45,
            "expected_slippage_pips": 0.8,
            "net_profit_usd": 45.0 if i < 20 else -35.0,
            "r_multiple": 0.45 if i < 20 else -0.35,
        }
        for i in range(36)
    ]

    resp = client.post(
        "/internal/rsi/attribution/ai-diagnose",
        json={"symbol": "XAUUSD", "snapshots": snaps, "provider": "mock"},
    )
    assert resp.status_code == 200
    body = resp.json()
    assert len(body["input_stats_sha256"]) == 64
    assert body["sample_count"] == 36
    assert body["provider"] == "mock"
    assert len(body["hypotheses"]) >= 1
