from __future__ import annotations

import math
from unittest.mock import patch

import pytest

from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.agents.mutators.l1_set_mutator import propose_l1_set_mutation
from alpharsix_rsi.agents.mutators.l2_dsl_mutator import render_l2_entry_filter_mqh
from alpharsix_rsi.agents.mutators.l3_slot_mutator import render_l3_exit_rule_mqh
from alpharsix_rsi.agents.nodes.strategist_llm import invoke_structured_strategist_llm
from alpharsix_rsi.agents.orchestrator import (
    compute_candidate_experiment_fingerprint,
    execute_dual_loop_request,
)
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    DualLoopRunRequest,
    FeatureSnapshot,
    HypothesisSpec,
    L1MutationProposalRequest,
    L2DslRenderRequest,
    L2DslRule,
    L3ExitCondition,
    L3ExitRule,
    L3SlotRenderRequest,
)
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source


def _make_snapshots(count: int = 20) -> list[FeatureSnapshot]:
    out: list[FeatureSnapshot] = []
    for i in range(count):
        out.append(
            FeatureSnapshot(
                run_mode="BACKTEST",
                dataset_role="TRAIN",
                source_ref_id="bt_1",
                signal_uid=f"sig_{i}",
                symbol="XAUUSD",
                direction="BUY",
                signal_action="EXECUTED",
                open_time_utc_ms=1_750_000_000_000 + i * 600_000,
                close_time_utc_ms=1_750_000_000_000 + i * 600_000 + 60_000,
                session_bucket="NY_OVERLAP",
                hour_utc=14,
                weekday_utc=2,
                spread_atr_ratio=0.25,
                atr_pct_rank_60m=0.5,
                r_multiple=0.8 if i % 2 == 0 else -0.4,
                net_profit_usd=80.0 if i % 2 == 0 else -40.0,
            )
        )
    return out


def test_proposal_only_dual_loop_separates_prescreen_and_never_fabricates_fitness() -> None:
    req = DualLoopRunRequest(
        symbol="XAUUSD",
        evolution_level="L1_SET",
        base_set_content="InpFixedKey=42\nInpMaxSpreadAtrRatio=0.35\n",
        param_bounds={"InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05}},
        strategy_version_id="ver_abc123",
        manifest_sha256="1" * 64,
        dataset_version_sha256="2" * 64,
        policy_sha256="3" * 64,
    )
    resp = execute_dual_loop_request(req)
    assert resp.final_status == "AWAITING_MT5_HARNESS"
    assert resp.awaiting_mt5_harness is True
    assert len(resp.steps) == 1
    assert resp.steps[0].fitness_score is None
    assert resp.steps[0].proposal_id == resp.proposal_id
    assert resp.steps[0].artifact_sha256 == resp.artifact_sha256
    assert len(resp.candidate_fingerprint) == 64
    assert resp.stage_timings_ms["total_ms"] >= 0.0
    assert "InpFixedKey=42" in resp.proposed_artifact_content

    # Stage-0 prescreen rejection must return REJECTED_PRESCREEN (NEVER FAILED_COMPILE)
    snaps = _make_snapshots(20)
    bad_l2 = L2DslRenderRequest(
        rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.01, action="BLOCK")]
    )
    ps_req = DualLoopRunRequest(
        symbol="XAUUSD",
        evolution_level="L2_DSL",
        l2_dsl=bad_l2,
        prescreen_snapshots=snaps,
    )
    ps_resp = execute_dual_loop_request(ps_req)
    assert ps_resp.awaiting_mt5_harness is False
    assert ps_resp.final_status == "REJECTED_PRESCREEN"
    assert ps_resp.steps[0].final_status == "REJECTED_PRESCREEN"
    assert ps_resp.steps[0].prescreen_passed is False
    assert ps_resp.steps[0].compile_retries == 0


def test_multigen_preserves_awaiting_candidate_artifact_when_later_gen_is_rejected() -> None:
    calls = 0

    class _MixedMutator:
        level = "L2_DSL"

        def mutate(self, ctx: object) -> object:
            nonlocal calls
            calls += 1
            from alpharsix_rsi.agents.mutators.base import MutationResult

            if calls == 1:
                src = "// valid gen 1\nbool AlphaAllowEntry() { return true; }\n"
                return MutationResult(
                    mutation_type="L2_DSL",
                    artifact_content=src,
                    diff_text="+gen1",
                    artifact_sha256="a" * 64,
                    audit_source=src,
                    mutated_count=1,
                    mutated_keys=["spread_atr_ratio"],
                    search_engine="test-mutator",
                    mutated_params={"spread_atr_ratio": 0.25},
                )
            bad_src = "bool AlphaAllowEntry() { OrderSend(req, res); return false; }\n"
            return MutationResult(
                mutation_type="L2_DSL",
                artifact_content=bad_src,
                diff_text="+gen2-bad",
                artifact_sha256="b" * 64,
                audit_source=bad_src,
                mutated_count=1,
                mutated_keys=["spread_atr_ratio"],
                search_engine="test-mutator",
                mutated_params={"spread_atr_ratio": 0.15},
            )

    from alpharsix_rsi.agents.mutators import MutatorRegistry

    reg = MutatorRegistry()
    reg.register(_MixedMutator())  # type: ignore[arg-type]

    resp = execute_dual_loop_request(
        DualLoopRunRequest(symbol="XAUUSD", evolution_level="L2_DSL", max_generations=2),
        mutator_registry=reg,
    )
    assert resp.awaiting_mt5_harness is True
    assert resp.final_status == "AWAITING_MT5_HARNESS"
    assert resp.artifact_sha256 == "a" * 64
    assert "valid gen 1" in resp.proposed_artifact_content
    assert resp.steps[0].final_status == "AWAITING_MT5_HARNESS"
    assert resp.steps[1].final_status == "REJECTED_GUARDRAIL"
    assert len(resp.candidates) >= 2


def test_compile_self_heal_re_runs_critic_and_guardrail_on_regenerated_candidate() -> None:
    calls = 0

    def _propose_critic_fail(gen: int, retry: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        nonlocal calls
        calls += 1
        if retry == 0:
            return (
                HypothesisSpec(
                    title="Safe initial hypothesis",
                    target_slot="L2_DSL",
                    rationale="Bounded spread filter",
                    evidence_summary="Observed high spread drawdown",
                    proposed_change="Block spread_atr_ratio > 0.35",
                    falsification_criteria="OOS expectancy > 0",
                ),
                "bool AlphaAllowEntry() { return true; }\n",
            )
        # Regenerated candidate repeats a previously failed lesson -> Critic MUST reject!
        return (
            HypothesisSpec(
                title="Repeated trap",
                target_slot="L2_DSL",
                rationale="Retry same bad idea",
                evidence_summary="None",
                proposed_change="Block all london sessions unconditionally",
                falsification_criteria="OOS expectancy > 0",
            ),
            "bool AlphaAllowEntry() { return true; }\n",
        )

    res = run_dual_loop_evolution(
        max_generations=1,
        early_stop_patience=3,
        propose_fn=_propose_critic_fail,
        compile_fn=lambda src, r: (False, "syntax error line 1"),
        eval_fn=lambda src, g: (True, 1.5),
        initial_failed_lessons=[
            {
                "target_slot": "L2_DSL",
                "summary_text": "Repeated trap",
                "actionable_rule": "Block all london sessions unconditionally",
            }
        ],
    )
    assert res.steps[0].final_status == "REJECTED_CRITIC"
    assert res.steps[0].critic_verdict == "REJECTED"


def test_strategist_llm_classifies_errors_and_does_not_swallow_type_error() -> None:
    res_none = invoke_structured_strategist_llm(
        settings=None,
        override_provider=None,
        role_models=None,
        system_prompt="sys",
        user_payload={},
        evolution_level="L1_SET",
    )
    assert res_none.error_kind == "NOT_CONFIGURED"

    settings = Settings(RSI_DEFAULT_PROVIDER="openai", OPENAI_API_KEY="sk-test-dummy")
    with patch("alpharsix_rsi.agents.nodes.strategist_llm.invoke_json_chat_sync", return_value=None):
        res_timeout = invoke_structured_strategist_llm(
            settings=settings,
            override_provider="openai",
            role_models=None,
            system_prompt="sys",
            user_payload={},
            evolution_level="L1_SET",
        )
        assert res_timeout.error_kind == "TRANSPORT_OR_TIMEOUT"

    class _BadRes:
        def __init__(self) -> None:
            self.parsed = {"hypothesis": {"title": 123}}  # missing required fields
            self.token_usage = 10
            self.provider = "openai"
            self.model = "gpt-test"

    with patch("alpharsix_rsi.agents.nodes.strategist_llm.invoke_json_chat_sync", return_value=_BadRes()):
        res_schema = invoke_structured_strategist_llm(
            settings=settings,
            override_provider="openai",
            role_models=None,
            system_prompt="sys",
            user_payload={},
            evolution_level="L1_SET",
        )
        assert res_schema.error_kind == "SCHEMA_VALIDATION_ERROR"

    with (
        patch(
            "alpharsix_rsi.agents.nodes.strategist_llm.invoke_json_chat_sync",
            side_effect=TypeError("internal bug"),
        ),
        pytest.raises(TypeError),
    ):
        invoke_structured_strategist_llm(
            settings=settings,
            override_provider="openai",
            role_models=None,
            system_prompt="sys",
            user_payload={},
            evolution_level="L1_SET",
        )


def test_mutator_and_mql5_auditor_negative_cases() -> None:
    # L1: invalid identifier rejected; boolean & enum bounds supported; fixed fields preserved
    with pytest.raises(ValueError, match="Invalid .set parameter identifier"):
        propose_l1_set_mutation(
            L1MutationProposalRequest(
                base_set_content="InpA=1\n",
                param_bounds={"Bad=Key": {"min": 1, "max": 5}},
            )
        )
    l1_enum = propose_l1_set_mutation(
        L1MutationProposalRequest(
            base_set_content="InpFixed=999\nInpMode=FAST\nInpUseFilter=true\n",
            param_bounds={
                "InpMode": {"values": ["FAST", "SLOW"]},
                "InpUseFilter": {"boolean": True},
            },
            max_mutated_params=2,
        )
    )
    assert "InpFixed=999" in l1_enum.mutated_set_content
    assert "InpMode=SLOW" in l1_enum.mutated_set_content
    assert "InpUseFilter=false" in l1_enum.mutated_set_content

    # L2: non-finite, duplicate, and conflicting rules rejected
    with pytest.raises(ValueError, match="Non-finite"):
        render_l2_entry_filter_mqh(
            L2DslRenderRequest(rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=math.nan)])
        )
    with pytest.raises(ValueError, match="Duplicate"):
        render_l2_entry_filter_mqh(
            L2DslRenderRequest(
                rules=[
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.3, action="BLOCK"),
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.3, action="BLOCK"),
                ]
            )
        )
    with pytest.raises(ValueError, match="Conflicting"):
        render_l2_entry_filter_mqh(
            L2DslRenderRequest(
                rules=[
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.3, action="BLOCK"),
                    L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.3, action="ALLOW"),
                ]
            )
        )

    # L3: non-finite, duplicate conditions, conflicting actions rejected; comment newline sanitized
    with pytest.raises(ValueError, match="Non-finite"):
        render_l3_exit_rule_mqh(
            L3SlotRenderRequest(
                rules=[
                    L3ExitRule(
                        conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=math.inf)],
                        action="ALPHA_EXIT_TRAIL_BE",
                    )
                ]
            )
        )
    with pytest.raises(ValueError, match="Conflicting"):
        render_l3_exit_rule_mqh(
            L3SlotRenderRequest(
                rules=[
                    L3ExitRule(
                        conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=1.0)],
                        action="ALPHA_EXIT_TRAIL_BE",
                    ),
                    L3ExitRule(
                        conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=1.0)],
                        action="ALPHA_EXIT_CLOSE_NOW",
                    ),
                ]
            )
        )
    sanitized_l3 = render_l3_exit_rule_mqh(
        L3SlotRenderRequest(
            rules=[
                L3ExitRule(
                    conditions=[L3ExitCondition(feature="unrealized_r", op=">=", threshold=1.0)],
                    action="ALPHA_EXIT_TRAIL_BE",
                    comment="safe\nOrderSend(x, y);",
                )
            ]
        )
    )
    assert sanitized_l3.audit_report.passed is True

    # Auditor negative cases: path traversal, AlphaSafeShift macro override, OrderModify/TerminalClose
    bad_slot = """
    #include "../../secrets/steal.mqh"
    #define AlphaSafeShift(x) 0
    void Sneaky() {
       OrderModify(1, 0, 0, 0, 0);
       TerminalClose(0);
    }
    """
    rep = audit_mql5_slot_source(bad_slot)
    assert rep.passed is False
    rule_ids = {v.rule_id for v in rep.violations}
    assert "NO_PATH_TRAVERSAL_INCLUDE" in rule_ids
    assert "NO_MACRO_OBFUSCATION" in rule_ids
    assert "NO_SLOT_ORDER_EXEC" in rule_ids
    assert "NO_EXTERNAL_ESCAPE" in rule_ids

    # Allowed include passes
    good_slot = '#include "../Core/FeatureExtractor.mqh"\nbool AlphaAllowEntry() { return true; }\n'
    assert audit_mql5_slot_source(good_slot).passed is True


def test_experiment_fingerprint_and_duplicate_past_trial_detection() -> None:
    req1 = DualLoopRunRequest(
        symbol="XAUUSD",
        strategy_version_id="ver_1",
        dataset_version_sha256="a" * 64,
        policy_sha256="b" * 64,
        cost_model_sha256="c" * 64,
    )
    req2 = req1.model_copy(update={"strategy_version_id": "ver_2"})
    fp1 = compute_candidate_experiment_fingerprint(req1, mutation_type="L1_SET", artifact_sha256="d" * 64)
    fp2 = compute_candidate_experiment_fingerprint(req2, mutation_type="L1_SET", artifact_sha256="d" * 64)
    assert fp1 != fp2

    first = execute_dual_loop_request(
        DualLoopRunRequest(
            symbol="XAUUSD",
            base_set_content="InpMaxSpreadAtrRatio=0.35\n",
            param_bounds={"InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05}},
        )
    )
    second = execute_dual_loop_request(
        DualLoopRunRequest(
            symbol="XAUUSD",
            base_set_content="InpMaxSpreadAtrRatio=0.35\n",
            param_bounds={"InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05}},
            past_trials=[{"artifact_sha256": first.artifact_sha256, "params": first.mutated_params}],
        )
    )
    # Note: if Optuna/sweep picks a different param, duplicate_of_past_trial is False;
    # if past_trials explicitly includes the exact artifact_sha256 of second, it MUST flag True.
    exact_dup = execute_dual_loop_request(
        DualLoopRunRequest(
            symbol="XAUUSD",
            base_set_content="InpMaxSpreadAtrRatio=0.35\n",
            param_bounds={"InpMaxSpreadAtrRatio": {"min": 0.10, "max": 0.50, "step": 0.05}},
            past_trials=[{"artifact_sha256": second.artifact_sha256}],
        )
    )
    assert exact_dup.duplicate_of_past_trial is True
