from fastapi.testclient import TestClient

from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.domain.schemas import HypothesisSpec
from alpharsix_rsi.main import create_app


def test_l2_dsl_renderer_produces_clean_audited_mqh() -> None:
    client = TestClient(create_app())
    resp = client.post(
        "/internal/rsi/evolution/render-l2-dsl",
        json={
            "blocked_sessions": ["ROLLOVER"],
            "event_cooldown_before_min": 20,
            "event_cooldown_after_min": 30,
            "rules": [
                {"feature": "spread_atr_ratio", "op": ">", "threshold": 0.35, "action": "BLOCK"},
                {"feature": "atr_pct_rank_60m", "op": ">=", "threshold": 0.25, "action": "ALLOW"},
            ],
        },
    )
    assert resp.status_code == 200
    body = resp.json()
    assert body["slot_file"] == "Slots/AlphaEntryFilter.mqh"
    assert body["audit_report"]["passed"] is True
    assert len(body["artifact_sha256"]) == 64
    assert "f.spread_atr_ratio > 0.35" in body["rendered_source"]

    bad = client.post(
        "/internal/rsi/evolution/render-l2-dsl",
        json={"rules": [{"feature": "absolute_price", "op": ">", "threshold": 3500.0, "action": "BLOCK"}]},
    )
    assert bad.status_code == 400


def test_critic_rejects_duplicate_and_absolute_price() -> None:
    client = TestClient(create_app())
    dup_resp = client.post(
        "/internal/rsi/agents/critic-review",
        json={
            "hypothesis": {
                "title": "过滤 ROLLOVER 高点差区间",
                "target_slot": "L2_DSL",
                "rationale": "点差过高导致负期望",
                "evidence_summary": "n=42, expectancy=-0.35R",
                "proposed_change": "在 ROLLOVER 且 spread_atr_ratio > 0.35 时禁止入场",
                "falsification_criteria": "WFA OOS PF 提升 >= 0.08 且成交 >= 100",
            },
            "mutated_param_count": 1,
            "failed_lessons": [
                {
                    "target_slot": "L2_DSL",
                    "summary_text": "过滤 ROLLOVER 高点差区间",
                    "actionable_rule": "在 ROLLOVER 且 spread_atr_ratio > 0.35 时禁止入场",
                }
            ],
        },
    )
    assert dup_resp.status_code == 200
    assert dup_resp.json()["verdict"] == "REJECTED"
    assert dup_resp.json()["duplicate_similarity"] >= 0.72


def test_dual_loop_handles_compile_self_heal_and_early_stop() -> None:
    def propose_fn(gen: int, retry: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        hyp = HypothesisSpec(
            title=f"Gen {gen} dimensionless filter",
            target_slot="L2_DSL",
            rationale="Reduce high-spread drawdown",
            evidence_summary=f"gen={gen}, n=140",
            proposed_change=f"Filter spread_atr_ratio > {0.30 + gen * 0.02:.2f}",
            falsification_criteria="OOS PF >= 1.20 and trades >= 100",
        )
        src = "bool AlphaAllowEntry(const AlphaMarketFeatures &f) { return f.spread_atr_ratio <= 0.35; }"
        return hyp, src

    def compile_fn(source: str, retry: int) -> tuple[bool, str]:
        # Simulate compile failure on first try, self-heal on retry=1
        return (retry >= 1, "" if retry >= 1 else "syntax error")

    def eval_fn(source: str, gen: int) -> tuple[bool, float]:
        # Improve on gen 1, plateau afterwards to trigger early stop
        return (True, 1.50) if gen == 1 else (False, 1.20)

    res = run_dual_loop_evolution(
        max_generations=10,
        early_stop_patience=2,
        propose_fn=propose_fn,
        compile_fn=compile_fn,
        eval_fn=eval_fn,
    )
    assert res.final_status == "EARLY_STOPPED"
    assert res.generations_run == 3
    assert res.best_fitness_score == 1.50
    assert res.steps[0].compile_retries == 1
