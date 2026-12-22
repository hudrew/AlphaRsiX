from fastapi.testclient import TestClient

from alpharsix_rsi.main import create_app


def _client() -> TestClient:
    return TestClient(create_app())


def test_render_l3_exit_rule_passes_guardrail_audit() -> None:
    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/render-l3-exit",
        json={
            "rules": [
                {
                    "combinator": "ALL",
                    "conditions": [
                        {"feature": "unrealized_r", "op": ">=", "threshold": 1.5},
                        {"feature": "spread_atr_ratio", "op": ">", "threshold": 0.5},
                    ],
                    "action": "ALPHA_EXIT_TRAIL_BE",
                    "comment": "Protect profit when spread expands",
                },
                {
                    "combinator": "ANY",
                    "conditions": [
                        {"feature": "hold_duration_sec", "op": ">=", "threshold": 7200},
                    ],
                    "action": "ALPHA_EXIT_CLOSE_NOW",
                    "comment": "Time stop after 2 hours",
                },
            ]
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["slot_file"] == "Slots/AlphaExitRule.mqh"
    assert body["audit_report"]["passed"] is True
    assert len(body["artifact_sha256"]) == 64
    assert "ALPHA_EXIT_TRAIL_BE" in body["rendered_source"]
    assert "ALPHA_EXIT_CLOSE_NOW" in body["rendered_source"]


def test_render_l3_exit_rule_rejects_raw_price_feature() -> None:
    client = _client()
    resp = client.post(
        "/internal/rsi/evolution/render-l3-exit",
        json={
            "rules": [
                {
                    "combinator": "ALL",
                    "conditions": [
                        {"feature": "bid_price", "op": ">", "threshold": 2650.0},
                    ],
                    "action": "ALPHA_EXIT_CLOSE_NOW",
                }
            ]
        },
    )
    assert resp.status_code == 400
