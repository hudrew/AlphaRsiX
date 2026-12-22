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


def test_exit_diagnostics_and_reconcile_endpoints() -> None:
    client = TestClient(create_app())
    base_ms = 1766000000000
    snaps = [
        {
            "run_mode": "BACKTEST",
            "dataset_role": "TRAIN",
            "source_ref_id": "bt_01",
            "signal_uid": "bt_1",
            "symbol": "XAUUSD",
            "direction": "BUY",
            "signal_action": "EXECUTED",
            "open_time_utc_ms": base_ms,
            "session_bucket": "NY_OVERLAP",
            "hour_utc": 14,
            "weekday_utc": 3,
            "expected_slippage_pips": 0.2,
            "net_profit_usd": 80.0,
            "r_multiple": 0.8,
            "mfe_atr": 1.6,
            "mae_atr": 0.4,
            "mins_to_high_impact_event": 15,
        },
        {
            "run_mode": "BACKTEST",
            "dataset_role": "TRAIN",
            "source_ref_id": "bt_01",
            "signal_uid": "bt_2",
            "symbol": "XAUUSD",
            "direction": "SELL",
            "signal_action": "FILTERED_BY_SLOT",
            "open_time_utc_ms": base_ms + 60000,
            "session_bucket": "ROLLOVER",
            "hour_utc": 22,
            "weekday_utc": 3,
            "shadow_r_multiple": -0.65,
            "shadow_mfe_atr": 0.2,
            "shadow_mae_atr": 1.1,
            "mins_since_high_impact_event": 20,
        },
    ]

    diag_resp = client.post("/internal/rsi/attribution/exit-diagnostics", json={"snapshots": snaps})
    assert diag_resp.status_code == 200
    diag = diag_resp.json()
    assert diag["executed_count"] == 1
    assert diag["filtered_count"] == 1
    assert diag["mfe_mae"]["all_mfe_atr"]["p50"] == 1.6
    assert len(diag["scatter_points"]) == 1
    assert diag["scatter_points"][0]["mfe_atr"] == 1.6
    assert diag["filter_value_add"]["avoided_loss_count"] == 1
    assert diag["filter_value_add"]["net_value_add_r"] == 0.65
    assert any(w["window_code"] == "PRE_EVENT_30M" and w["count"] == 1 for w in diag["event_windows"])

    live_snaps = [
        {
            "run_mode": "LIVE",
            "dataset_role": "LIVE_OBS",
            "source_ref_id": "live_01",
            "signal_uid": "lv_1",
            "symbol": "XAUUSD",
            "direction": "BUY",
            "signal_action": "EXECUTED",
            "open_time_utc_ms": base_ms + 2000,
            "session_bucket": "NY_OVERLAP",
            "hour_utc": 14,
            "weekday_utc": 3,
            "expected_slippage_pips": 1.1,
            "net_profit_usd": 65.0,
            "r_multiple": 0.65,
        }
    ]
    rec_resp = client.post(
        "/internal/rsi/attribution/reconcile",
        json={"live_snapshots": live_snaps, "backtest_snapshots": snaps, "tolerance_sec": 5},
    )
    assert rec_resp.status_code == 200
    rec = rec_resp.json()
    assert rec["matched_count"] == 1
    assert rec["signal_alignment_rate"] == 1.0
    assert rec["avg_slippage_delta_pips"] == 0.9
    assert rec["avg_pnl_delta_usd"] == -15.0

    # HOLDOUT guard must reject both endpoints
    holdout_snap = dict(live_snaps[0], dataset_role="HOLDOUT")
    assert client.post("/internal/rsi/attribution/exit-diagnostics", json={"snapshots": [holdout_snap]}).status_code == 403
    assert (
        client.post(
            "/internal/rsi/attribution/reconcile",
            json={"live_snapshots": [holdout_snap], "backtest_snapshots": snaps},
        ).status_code
        == 403
    )
