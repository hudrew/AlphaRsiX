"""Doc 24 P1-B & Task 2 tests: L2/L3 static audit negative cases, compile self-heal re-audit, and LLM resilience."""
from __future__ import annotations

import asyncio
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Self

import pytest

from alpharsix_rsi.agents.graph import run_dual_loop_evolution
from alpharsix_rsi.agents.llm_factory import invoke_json_chat_async, invoke_json_chat_sync, resolve_provider
from alpharsix_rsi.agents.mutators.l2_dsl_mutator import render_l2_entry_filter_mqh
from alpharsix_rsi.agents.mutators.l3_slot_mutator import render_l3_exit_rule_mqh
from alpharsix_rsi.agents.nodes.analyst import run_analyst_diagnosis
from alpharsix_rsi.agents.nodes.strategist import propose_strategy_hypothesis
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    DiagnosisRequest,
    FeatureSnapshot,
    HypothesisSpec,
    L2CompositeRule,
    L2DslRenderRequest,
    L2DslRule,
    L3ExitCondition,
    L3ExitRule,
    L3SlotRenderRequest,
    SlotBoundaryCheckRequest,
)
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.guardrails.slot_boundary import verify_slot_boundary


def _sample_snapshots(n: int = 24) -> list[FeatureSnapshot]:
    out: list[FeatureSnapshot] = []
    for i in range(n):
        out.append(
            FeatureSnapshot(
                run_mode="BACKTEST",
                dataset_role="TRAIN",
                source_ref_id="bt_p1b",
                signal_uid=f"sig_p1b_{i}",
                symbol="XAUUSD.s",
                direction="BUY" if i % 2 == 0 else "SELL",
                signal_action="EXECUTED",
                open_time_utc_ms=1_796_000_000_000 + i * 900_000,
                close_time_utc_ms=1_796_000_000_000 + i * 900_000 + 300_000,
                session_bucket="NY_OVERLAP" if i % 3 != 0 else "ROLLOVER",
                hour_utc=14 if i % 3 != 0 else 21,
                weekday_utc=2,
                spread_atr_ratio=0.18 if i % 3 != 0 else 0.45,
                atr_pct_rank_60m=0.55,
                dist_ema20_atr=0.6 if i % 2 == 0 else -0.6,
                r_multiple=1.1 if i % 3 != 0 else -0.9,
                net_profit_usd=110.0 if i % 3 != 0 else -90.0,
            )
        )
    return out


# ---------------------------------------------------------------------------
# 1. MQL5 Static Auditor & Slot Boundary Negative Cases (Doc 24 P1-B)
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("code", "expected_rule"),
    [
        # Forbidden execution APIs
        ("bool f(){ OrderSendAsync(req, res); return true; }", "NO_SLOT_ORDER_EXEC"),
        ("bool f(){ OrderDelete(123); return true; }", "NO_SLOT_ORDER_EXEC"),
        ("bool f(){ PositionClose(123); return true; }", "NO_SLOT_ORDER_EXEC"),
        ("bool f(){ PositionModify(123, 0, 0); return true; }", "NO_SLOT_ORDER_EXEC"),
        ("bool f(){ CTrade t; return true; }", "NO_SLOT_ORDER_EXEC"),
        # Forbidden escape APIs & #import
        ('bool f(){ WebRequest("GET", "http://evil", "", 100, d, r, h); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('bool f(){ ShellExecuteW(0, "open", "cmd.exe", "", "", 0); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('bool f(){ FileDelete("x.csv"); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('bool f(){ SendMail("a", "b"); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('bool f(){ GlobalVariableSet("k", 1.0); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('bool f(){ ExpertRemove(); return true; }', "NO_EXTERNAL_ESCAPE"),
        ('#import "evil.ex5"\nvoid Hack();\n#import\nbool f(){ return true; }', "NO_DLL_IMPORT"),
        # Shift=0, negative shift, arithmetic/dynamic shift
        ("bool f(){ return iTime(_Symbol, PERIOD_M5, 0) > 0; }", "NO_UNCLOSED_BAR_SHIFT_ZERO"),
        ("bool f(){ return CopyRates(_Symbol, PERIOD_M5, 0, 5, r) > 0; }", "NO_UNCLOSED_BAR_SHIFT_ZERO"),
        ("bool f(){ return iLowest(_Symbol, PERIOD_M5, MODE_LOW, 10, 0) >= 0; }", "NO_UNCLOSED_BAR_SHIFT_ZERO"),
        ("bool f(){ return iClose(_Symbol, PERIOD_M5, 1 - 2) > 0; }", "NO_LOOKAHEAD_NEGATIVE_SHIFT"),
        ("bool f(int k){ return CopyBuffer(h, 0, k + 1, 5, b) > 0; }", "NO_UNCLOSED_BAR_SHIFT_ZERO"),
        # Absolute price hardcoding (Bid/Ask/Close/iClose/SymbolInfoDouble + macro/var alias)
        ("bool f(){ return iClose(_Symbol, PERIOD_M5, 1) >= 2650.0; }", "NO_ABSOLUTE_PRICE_HARDCODE"),
        ("bool f(){ return 2500.0 <= Ask; }", "NO_ABSOLUTE_PRICE_HARDCODE"),
        ("bool f(){ return SymbolInfoDouble(_Symbol, SYMBOL_LAST) > 2800; }", "NO_ABSOLUTE_PRICE_HARDCODE"),
        ("#define PX Bid\nbool f(){ return PX > 2900.0; }", "NO_ABSOLUTE_PRICE_HARDCODE"),
        # Macro obfuscation
        ("#define DO_WEB WebRequest\nbool f(){ return true; }", "NO_MACRO_OBFUSCATION"),
        ("#define CLOSE_FN iClose\nbool f(){ return true; }", "NO_MACRO_OBFUSCATION"),
        # Path traversal & disallowed #include
        ('#include <Trade/Trade.mqh>\nbool f(){ return true; }', "NO_PATH_TRAVERSAL_INCLUDE"),
        ('#include "C:/Windows/win.ini"\nbool f(){ return true; }', "NO_PATH_TRAVERSAL_INCLUDE"),
        ('#include "/etc/passwd"\nbool f(){ return true; }', "NO_PATH_TRAVERSAL_INCLUDE"),
        ('#include "../Core/AlphaRsiMain.mq5"\nbool f(){ return true; }', "NO_PATH_TRAVERSAL_INCLUDE"),
    ],
)
def test_mql5_auditor_rejects_all_p1b_negative_patterns(code: str, expected_rule: str) -> None:
    report = audit_mql5_slot_source(code)
    assert report.passed is False
    rule_ids = {v.rule_id for v in report.violations}
    assert expected_rule in rule_ids


def test_slot_boundary_blocks_core_tampering_path_traversal_and_hash_mismatch() -> None:
    # Core/ modification blocked
    r_core = verify_slot_boundary(
        SlotBoundaryCheckRequest(
            modified_files=["Core/AlphaRsiMain.mq5"],
            allowed_slots=["Slots/AlphaEntryFilter.mqh", "Slots/AlphaExitRule.mqh"],
            mutated_param_count=1,
            max_mutated_params=3,
        )
    )
    assert r_core.passed is False
    assert any("IMMUTABLE_CORE_VIOLATION" in v for v in r_core.violations)

    # Path traversal blocked
    r_trav = verify_slot_boundary(
        SlotBoundaryCheckRequest(
            modified_files=["Slots/../Core/FeatureExtractor.mqh"],
            allowed_slots=["Slots/AlphaEntryFilter.mqh"],
            mutated_param_count=1,
            max_mutated_params=3,
        )
    )
    assert r_trav.passed is False
    assert any("PATH_TRAVERSAL" in v for v in r_trav.violations)

    # Core manifest SHA-256 mismatch blocked
    r_hash = verify_slot_boundary(
        SlotBoundaryCheckRequest(
            modified_files=["Slots/AlphaEntryFilter.mqh"],
            allowed_slots=["Slots/AlphaEntryFilter.mqh"],
            expected_core_manifest_sha256="a" * 64,
            actual_core_manifest_sha256="b" * 64,
            mutated_param_count=1,
            max_mutated_params=3,
        )
    )
    assert r_hash.passed is False
    assert any("CORE_MANIFEST_HASH_MISMATCH" in v for v in r_hash.violations)


def test_l2_and_l3_renderers_reject_malformed_inputs_and_produce_auditable_code() -> None:
    # Invalid enum identifier in L2 blocked_sessions / allowed_regimes
    with pytest.raises(ValueError, match="Invalid session enum"):
        render_l2_entry_filter_mqh(L2DslRenderRequest(blocked_sessions=['ASIA" || true) return false; //']))
    with pytest.raises(ValueError, match="Invalid regime enum"):
        render_l2_entry_filter_mqh(L2DslRenderRequest(allowed_regimes=["TREND; OrderSend()"]))
    with pytest.raises(ValueError, match="at least 1|at least one"):
        render_l2_entry_filter_mqh(L2DslRenderRequest(composite_rules=[L2CompositeRule(conditions=[])]))
    with pytest.raises(ValueError, match="Unsupported"):
        render_l2_entry_filter_mqh(
            L2DslRenderRequest(rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.3, ratio_to_feature="raw_bid")])
        )

    # Valid L2 & L3 outputs must pass static auditor cleanly
    l2_ok = render_l2_entry_filter_mqh(
        L2DslRenderRequest(
            blocked_sessions=["ROLLOVER"],
            rules=[L2DslRule(feature="spread_atr_ratio", op=">", threshold=0.32, action="BLOCK")],
            composite_rules=[
                L2CompositeRule(
                    combinator="ALL",
                    direction="BUY",
                    action="BLOCK",
                    conditions=[
                        L2DslRule(feature="rsi14_m5_norm", op=">", threshold=0.65, action="BLOCK"),
                        L2DslRule(feature="dist_ema20_atr", op=">", threshold=1.8, abs_value=True, action="BLOCK"),
                    ],
                )
            ],
        )
    )
    assert l2_ok.audit_report.passed is True
    assert "AlphaAllowEntry" in l2_ok.rendered_source

    l3_ok = render_l3_exit_rule_mqh(
        L3SlotRenderRequest(
            rules=[
                L3ExitRule(
                    combinator="ALL",
                    conditions=[
                        L3ExitCondition(feature="unrealized_r", op=">=", threshold=1.2),
                        L3ExitCondition(feature="spread_atr_ratio", op=">", threshold=0.40),
                    ],
                    action="ALPHA_EXIT_TRAIL_BE",
                    comment="Move stop to BE when spread widens",
                ),
                L3ExitRule(
                    combinator="ANY",
                    conditions=[L3ExitCondition(feature="hold_duration_sec", op=">=", threshold=5400)],
                    action="ALPHA_EXIT_CLOSE_NOW",
                    comment="Bounded time exit",
                ),
            ]
        )
    )
    assert l3_ok.audit_report.passed is True
    assert "AlphaEvalExit" in l3_ok.rendered_source


# ---------------------------------------------------------------------------
# 2. Compile-Error Feedback Regeneration MUST Re-Run Guardrail + Critic + Prescreen
# ---------------------------------------------------------------------------


def _safe_hyp(tag: str) -> HypothesisSpec:
    return HypothesisSpec(
        title=f"Safe bounded hypothesis {tag}",
        target_slot="L2_DSL",
        rationale="Dimensionless microstructure filter",
        evidence_summary="n=120, positive expectancy gain",
        proposed_change=f"Filter spread_atr_ratio > 0.30 ({tag})",
        falsification_criteria="WFA OOS PF >= 1.20 and trades >= 100",
    )


def test_compile_feedback_regeneration_re_runs_static_audit_and_rejects_unsafe_retry() -> None:
    def _propose(gen: int, retry: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        if retry == 0:
            return _safe_hyp("v1"), "bool AlphaAllowEntry(const AlphaMarketFeatures &f) { return f.spread_atr_ratio <= 0.35; }\n"
        # Retry introduces forbidden OrderSend after compile error -> MUST fail guardrail!
        return _safe_hyp("v2"), "bool AlphaAllowEntry(const AlphaMarketFeatures &f) { OrderSend(r, res); return true; }\n"

    res = run_dual_loop_evolution(
        max_generations=1,
        early_stop_patience=3,
        propose_fn=_propose,
        compile_fn=lambda src, r: (False, "missing semicolon"),
        eval_fn=lambda src, g: (True, 2.0),
    )
    assert res.steps[0].final_status == "REJECTED_GUARDRAIL"
    assert res.steps[0].compile_retries == 1
    assert "OrderSend" in res.steps[0].note


def test_compile_feedback_regeneration_re_runs_stage0_prescreen_never_reusing_old_pass() -> None:
    prescreen_calls: list[str] = []

    def _propose(gen: int, retry: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        if retry == 0:
            return _safe_hyp("v1"), "// cand-v1\nbool AlphaAllowEntry(const AlphaMarketFeatures &f) { return true; }\n"
        return _safe_hyp("v2"), "// cand-v2\nbool AlphaAllowEntry(const AlphaMarketFeatures &f) { return false; }\n"

    def _prescreen(hyp: HypothesisSpec, src: str, gen: int) -> tuple[bool, str]:
        prescreen_calls.append(src)
        if "cand-v1" in src:
            return True, "ok"
        return False, "Stage0_Prescreen_Rejected: over-filtering kills 95% of trades"

    res = run_dual_loop_evolution(
        max_generations=1,
        early_stop_patience=3,
        propose_fn=_propose,
        prescreen_fn=_prescreen,
        compile_fn=lambda src, r: (False, "syntax error"),
        eval_fn=lambda src, g: (True, 2.0),
    )
    assert len(prescreen_calls) == 2
    assert res.steps[0].final_status == "REJECTED_PRESCREEN"
    assert res.steps[0].prescreen_passed is False
    assert res.steps[0].compile_retries == 1


def test_compile_feedback_regeneration_full_recheck_passes_when_regenerated_is_valid() -> None:
    prescreen_calls = 0

    def _propose(gen: int, retry: int, feedback: str | None) -> tuple[HypothesisSpec, str]:
        return (
            _safe_hyp(f"retry-{retry}"),
            f"// retry {retry}\nbool AlphaAllowEntry(const AlphaMarketFeatures &f) {{ return f.spread_atr_ratio <= 0.3{retry}; }}\n",
        )

    def _prescreen(hyp: HypothesisSpec, src: str, gen: int) -> tuple[bool, str]:
        nonlocal prescreen_calls
        prescreen_calls += 1
        return True, "ok"

    res = run_dual_loop_evolution(
        max_generations=1,
        early_stop_patience=3,
        propose_fn=_propose,
        prescreen_fn=_prescreen,
        compile_fn=lambda src, r: (r >= 1, "undeclared identifier" if r == 0 else "Result: 0 errors"),
        eval_fn=lambda src, g: (True, 1.42),
    )
    assert prescreen_calls == 2
    assert res.steps[0].final_status == "PASSED"
    assert res.steps[0].compile_retries == 1
    assert res.best_fitness_score == pytest.approx(1.42)


# ---------------------------------------------------------------------------
# 3. Local Stub OpenAI-Compatible Server: AUTO / GUIDED + Timeout / 5xx / Malformed JSON
# ---------------------------------------------------------------------------


class _StubLlmServer:
    def __init__(self, handler_fn: Any) -> None:
        self.calls: list[dict[str, Any]] = []
        self._handler_fn = handler_fn
        parent = self

        class _Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8", errors="replace")
                body = json.loads(raw) if raw else {}
                parent.calls.append(body)
                status, resp_body, delay = parent._handler_fn(len(parent.calls), body)
                if delay > 0:
                    time.sleep(delay)
                payload = resp_body.encode("utf-8") if isinstance(resp_body, str) else json.dumps(resp_body).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                try:
                    self.wfile.write(payload)
                except BrokenPipeError:
                    pass

            def log_message(self, format: str, *args: object) -> None:
                return

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self.base_url = f"http://127.0.0.1:{self._server.server_port}"
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    def __enter__(self) -> Self:
        self._thread.start()
        return self

    def __exit__(self, *args: object) -> None:
        self._server.shutdown()
        self._server.server_close()


def _valid_analyst_chat_response(mode_label: str, tokens: int = 321) -> dict[str, Any]:
    content = {
        "findings": {
            "top_edge_zones": [f"[{mode_label}] NY_OVERLAP low spread +1.10R"],
            "top_bleed_zones": [f"[{mode_label}] ROLLOVER high spread -0.90R"],
            "live_backtest_drift": "No live/backtest delta in fixture",
            "cautions": ["Read-only LLM stub response"],
        },
        "hypotheses": [
            {
                "title": f"[{mode_label}] Tighten spread filter",
                "target_slot": "L1_SET",
                "rationale": "High spread rollover causes bleed",
                "evidence_summary": "n=24, rollover -0.90R",
                "proposed_change": "Lower InpMaxSpreadAtrRatio from 0.35 to 0.25",
                "falsification_criteria": "WFA OOS PF >= 1.20",
            }
        ],
    }
    return {
        "choices": [{"message": {"content": json.dumps(content, ensure_ascii=False)}}],
        "usage": {"total_tokens": tokens},
    }


def test_analyst_dual_mode_auto_and_guided_transparent_provider_and_tokens() -> None:
    def _ok_handler(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        user_msg = json.loads(body["messages"][1]["content"])
        mode = user_msg.get("research_mode", "AUTO")
        return 200, _valid_analyst_chat_response(mode, tokens=200 + call_no * 11), 0.0

    with _StubLlmServer(_ok_handler) as stub:
        settings = Settings(
            RSI_DEFAULT_PROVIDER="ollama",
            OLLAMA_BASE_URL=stub.base_url,
            RSI_REQUEST_TIMEOUT_SEC=5.0,
        )
        snaps = _sample_snapshots(24)

        res_auto = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(
                    symbol="XAUUSD.s",
                    snapshots=snaps,
                    provider="ollama",
                    model="qwen2.5-stub",
                    research_mode="AUTO",
                    timeframe="M15",
                    ea_param_names=["InpMaxSpreadAtrRatio", "InpMinAtrPctRank60m"],
                ),
                settings,
            )
        )
        assert res_auto.provider == "ollama"
        assert res_auto.model == "qwen2.5-stub"
        assert res_auto.token_usage == 211
        assert res_auto.research_mode == "AUTO"
        assert res_auto.timeframe == "M15"

        res_guided = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(
                    symbol="XAUUSD.s",
                    snapshots=snaps,
                    provider="ollama",
                    model="qwen2.5-stub",
                    research_mode="GUIDED",
                    user_prompt="排查高点差时段失血并定位相关参数",
                    timeframe="M5",
                    ea_param_names=["InpMaxSpreadAtrRatio", "InpMinAtrPctRank60m"],
                ),
                settings,
            )
        )
        assert res_guided.provider == "ollama"
        assert res_guided.model == "qwen2.5-stub"
        assert res_guided.token_usage == 222
        assert res_guided.research_mode == "GUIDED"
        assert res_guided.user_prompt == "排查高点差时段失血并定位相关参数"
        assert res_guided.timeframe == "M5"
        assert len(stub.calls) == 2


def test_llm_bounded_retry_recovers_on_transient_503_and_degrades_on_persistent_5xx_timeout_malformed() -> None:
    snaps = _sample_snapshots(24)

    # 1. Transient HTTP 503 on call 1 -> HTTP 200 on call 2 (bounded retry succeeds!)
    def _transient_503(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        if call_no == 1:
            return 503, {"error": "temporary overload"}, 0.0
        return 200, _valid_analyst_chat_response("RETRY_OK", tokens=188), 0.0

    with _StubLlmServer(_transient_503) as stub:
        settings = Settings(OLLAMA_BASE_URL=stub.base_url, RSI_REQUEST_TIMEOUT_SEC=3.0)
        res = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(symbol="XAUUSD.s", snapshots=snaps, provider="ollama", model="stub-503"),
                settings,
            )
        )
        assert len(stub.calls) == 2
        assert res.provider == "ollama"
        assert res.token_usage == 188

    # 2. Persistent HTTP 502 -> bounded retry (2 attempts max) + deterministic fallback (token_usage=0)
    def _always_502(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        return 502, {"error": "bad gateway"}, 0.0

    with _StubLlmServer(_always_502) as stub:
        settings = Settings(OLLAMA_BASE_URL=stub.base_url, RSI_REQUEST_TIMEOUT_SEC=3.0)
        res = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(symbol="XAUUSD.s", snapshots=snaps, provider="ollama", model="stub-502"),
                settings,
            )
        )
        assert len(stub.calls) == 2
        assert res.provider == "ollama:fallback"
        assert res.model == "deterministic-analyst-v1"
        assert res.token_usage == 0

    # 3. Timeout -> bounded retry (2 attempts max) + deterministic fallback
    def _always_slow(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        return 200, _valid_analyst_chat_response("LATE"), 0.8

    with _StubLlmServer(_always_slow) as stub:
        settings = Settings(OLLAMA_BASE_URL=stub.base_url, RSI_REQUEST_TIMEOUT_SEC=0.2)
        res = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(symbol="XAUUSD.s", snapshots=snaps, provider="ollama", model="stub-timeout"),
                settings,
            )
        )
        assert len(stub.calls) == 2
        assert res.provider == "ollama:fallback"
        assert res.token_usage == 0

    # 4. Malformed JSON -> NO retry (1 attempt only) + deterministic fallback on both analyst & strategist
    def _malformed_json(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        return 200, '{"choices":[{"message":{"content":"{not-valid-json"}}]}', 0.0

    with _StubLlmServer(_malformed_json) as stub:
        settings = Settings(OLLAMA_BASE_URL=stub.base_url, RSI_REQUEST_TIMEOUT_SEC=3.0)
        res_analyst = asyncio.run(
            run_analyst_diagnosis(
                DiagnosisRequest(symbol="XAUUSD.s", snapshots=snaps, provider="ollama", model="stub-badjson"),
                settings,
            )
        )
        assert len(stub.calls) == 1
        assert res_analyst.provider == "ollama:fallback"
        assert res_analyst.token_usage == 0

        strat = propose_strategy_hypothesis(
            symbol="XAUUSD.s",
            evolution_level="L2_DSL",
            generation=1,
            settings=settings,
            provider="ollama",
        )
        assert len(stub.calls) == 2  # +1 single non-retried attempt for strategist
        assert strat.llm_used is False
        assert strat.provider == "ollama:fallback"
        assert strat.llm_error_kind == "TRANSPORT_OR_TIMEOUT"
        assert strat.l2_dsl is not None

    # 5. Sync helper direct check: transient 500 recovers on 2nd attempt
    def _sync_500_then_ok(call_no: int, body: dict[str, Any]) -> tuple[int, Any, float]:
        if call_no == 1:
            return 500, {"error": "oops"}, 0.0
        return 200, {"choices": [{"message": {"content": '{"ok": true}'}}], "usage": {"total_tokens": 42}}, 0.0

    with _StubLlmServer(_sync_500_then_ok) as stub:
        settings = Settings(OLLAMA_BASE_URL=stub.base_url)
        target = resolve_provider(settings, override_provider="ollama", override_model="stub-sync")
        sync_res = invoke_json_chat_sync(
            target=target,
            system_prompt="sys",
            user_payload={"ping": 1},
            timeout_sec=3.0,
            retry_backoff_sec=0.05,
        )
        assert sync_res is not None
        assert sync_res.parsed == {"ok": True}
        assert sync_res.token_usage == 42
        assert len(stub.calls) == 2

        async_res = asyncio.run(
            invoke_json_chat_async(
                target=target,
                system_prompt="sys",
                user_payload={"ping": 2},
                timeout_sec=3.0,
                retry_backoff_sec=0.05,
            )
        )
        assert async_res.parsed == {"ok": True}
