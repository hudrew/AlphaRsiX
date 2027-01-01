from __future__ import annotations

import hashlib
import json
import logging
import re
import time
from typing import Any

from alpharsix_rsi.agents.llm_factory import (
    ProviderTarget,
    invoke_json_chat_async,
    list_configured_providers,
    resolve_provider,
)
from alpharsix_rsi.agents.prompts import load_versioned_prompt
from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.analytics.diagnostics import compute_exit_diagnostics
from alpharsix_rsi.analytics.importance import run_factor_mining
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    DiagnosisFindings,
    DiagnosisRequest,
    DiagnosisResponse,
    FactorMiningRequest,
    HypothesisSpec,
)
from alpharsix_rsi.harness.orchestration.trace import build_trace_record

logger = logging.getLogger(__name__)

PROMPT_VERSION = "analyst_v1"

__all__ = [
    "PROMPT_VERSION",
    "ProviderTarget",
    "list_configured_providers",
    "resolve_provider",
    "run_analyst_diagnosis",
]


_VALID_PARAM_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,63}$")
_ALLOWED_TIMEFRAMES = frozenset({"M1", "M5", "M10", "M15", "M30", "H1", "H4", "D1"})
_CTRL_CHAR_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")


def _sanitize_prompt(raw: str | None, max_len: int = 1200) -> str | None:
    if not raw:
        return None
    cleaned = _CTRL_CHAR_RE.sub(" ", raw).strip()
    if not cleaned:
        return None
    return cleaned[:max_len]


def _normalize_timeframe(raw: str | None) -> str | None:
    if not raw:
        return None
    tf = raw.strip().upper()
    return tf if tf in _ALLOWED_TIMEFRAMES else None


def _sanitize_ea_param_names(names: list[str] | None) -> list[str]:
    if not names:
        return []
    out: list[str] = []
    for item in names:
        key = str(item).strip()
        if _VALID_PARAM_RE.match(key) and key not in out:
            out.append(key)
            if len(out) >= 64:
                break
    return out


def _match_relevant_ea_params(
    ea_param_names: list[str],
    prompt: str | None,
    x_factor: str,
    y_factor: str,
) -> list[str]:
    if not ea_param_names:
        return []
    haystack = " ".join(part for part in (prompt or "", x_factor, y_factor) if part).lower()
    keyword_hints: list[str] = []
    for zh_or_en, tokens in (
        ("点差", ("spread",)),
        ("滑点", ("spread", "slip")),
        ("止损", ("sl", "stop", "loss", "atr")),
        ("止盈", ("tp", "take", "profit", "trail", "be")),
        ("时段", ("session", "hour", "time", "start", "end")),
        ("波动", ("atr", "vol", "range")),
        ("rsi", ("rsi", "period", "overbought", "oversold", "level")),
        ("均线", ("ema", "ma", "dist")),
        ("事件", ("news", "event", "cooldown", "min")),
    ):
        if zh_or_en in haystack:
            keyword_hints.extend(tokens)
    matched: list[str] = []
    for name in ea_param_names:
        low = name.lower()
        stem = low
        for prefix in ("inpmin", "inpmax", "inp"):
            if stem.startswith(prefix) and len(stem) > len(prefix) + 2:
                stem = stem[len(prefix) :]
                break
        if low in haystack or (len(stem) >= 4 and stem in haystack) or any(tok in low for tok in keyword_hints):
            matched.append(name)
    return matched[:4] if matched else ea_param_names[:3]


def _deterministic_evidence(req: DiagnosisRequest) -> tuple[dict[str, Any], str]:
    summary = compute_summary(req.snapshots)
    heatmap = compute_heatmap(req.snapshots, req.x_factor, req.y_factor, bins=5, metric="expectancy_r")
    exit_diag = compute_exit_diagnostics(req.snapshots)
    factor_mining = run_factor_mining(
        FactorMiningRequest(symbol=req.symbol, snapshots=req.snapshots, max_rules=6)
    )
    valid_cells = [c for c in heatmap.cells if not c.low_sample]
    top_edge = sorted(valid_cells, key=lambda c: c.expectancy_r, reverse=True)[:3]
    top_bleed = sorted(valid_cells, key=lambda c: c.expectancy_r)[:3]

    clean_prompt = _sanitize_prompt(req.user_prompt, 1200)
    effective_mode = "GUIDED" if (req.research_mode == "GUIDED" and clean_prompt) else "AUTO"
    clean_tf = _normalize_timeframe(req.timeframe)
    clean_params = _sanitize_ea_param_names(req.ea_param_names)

    payload: dict[str, Any] = {
        "symbol": req.symbol,
        "summary": summary.model_dump(),
        "x_factor": req.x_factor,
        "y_factor": req.y_factor,
        "research_mode": effective_mode,
        "top_edge_cells": [c.model_dump() for c in top_edge],
        "top_bleed_cells": [c.model_dump() for c in top_bleed],
        "low_sample_cells_count": sum(1 for c in heatmap.cells if c.low_sample and c.count > 0),
        "factor_mining": {
            "factors_scanned": factor_mining.factors_scanned,
            "extra_factors_scanned": factor_mining.extra_factors_scanned,
            "fdr_significant_count": factor_mining.fdr_significant_count,
            "top_factors": [f.model_dump() for f in factor_mining.ranked_factors[:6]],
            "mined_rules": [r.model_dump() for r in factor_mining.mined_rules[:4]],
            "recommended_l2_dsl": (
                factor_mining.recommended_l2_dsl.model_dump()
                if factor_mining.recommended_l2_dsl is not None
                else None
            ),
        },
        "exit_diagnostics": {
            "win_mfe_p50_atr": exit_diag.mfe_mae.win_mfe_atr.p50,
            "win_mae_p75_atr": exit_diag.mfe_mae.win_mae_atr.p75,
            "loss_mfe_p75_atr": exit_diag.mfe_mae.loss_mfe_atr.p75,
            "avg_mfe_capture_ratio": exit_diag.mfe_mae.avg_mfe_capture_ratio,
            "filter_value_add_r": exit_diag.filter_value_add.net_value_add_r,
            "event_windows": [
                ew.model_dump() for ew in exit_diag.event_windows if not ew.low_sample
            ],
        },
    }
    if clean_prompt:
        payload["user_prompt"] = clean_prompt
    if clean_tf:
        payload["timeframe"] = clean_tf
    if clean_params:
        payload["ea_param_names"] = clean_params

    canonical = json.dumps(payload, sort_keys=True, ensure_ascii=False)
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    return payload, digest


def _build_deterministic_diagnosis(evidence: dict[str, Any]) -> tuple[DiagnosisFindings, list[HypothesisSpec]]:
    summary = evidence["summary"]
    edge_cells = evidence["top_edge_cells"]
    bleed_cells = evidence["top_bleed_cells"]
    research_mode = str(evidence.get("research_mode") or "AUTO")
    user_prompt = evidence.get("user_prompt")
    timeframe = evidence.get("timeframe")
    ea_param_names = list(evidence.get("ea_param_names") or [])
    matched_params = _match_relevant_ea_params(
        ea_param_names,
        user_prompt if isinstance(user_prompt, str) else None,
        str(evidence.get("x_factor") or ""),
        str(evidence.get("y_factor") or ""),
    )
    tf_suffix = f" [{timeframe}]" if timeframe else ""

    edge_lines = [
        f"{c['x_label']} × {c['y_label']}: 期望 {c['expectancy_r']:+.3f}R, PF {c['profit_factor']:.2f}, 胜率 {c['win_rate']:.1%} (n={c['count']})"
        for c in edge_cells
    ] or ["当前筛选条件下暂无满足最小样本量 (n>=15) 的显著盈利优势区间。"]

    bleed_lines = [
        f"{c['x_label']} × {c['y_label']}: 期望 {c['expectancy_r']:+.3f}R, PF {c['profit_factor']:.2f}, 胜率 {c['win_rate']:.1%} (n={c['count']})"
        for c in bleed_cells
        if c["expectancy_r"] < 0
    ] or ["当前筛选条件下暂无满足最小样本量 (n>=15) 的显著负期望失血区间。"]

    drift_delta = summary.get("live_vs_backtest_slippage_delta_pips")
    if drift_delta is not None:
        drift_text = f"实盘平均滑点较回测偏高 {drift_delta:+.2f} pips，建议在压力测试门中按该值上调成本扰动。"
    elif summary.get("avg_slippage_pips") is not None:
        drift_text = f"当前样本平均滑点 {summary['avg_slippage_pips']:.2f} pips（缺少实盘/回测双模对照数据）。"
    else:
        drift_text = "未检测到滑点字段或仅包含单模式样本，暂无法量化实盘-回测滑点偏差。"

    cautions = [
        f"有效成交笔数 n={summary['executed_count']}，有 {evidence['low_sample_cells_count']} 个非空分桶因 n<15 被标记为低样本。",
        "本诊断仅基于确定性统计工具输出（只读模式），不会自动改动任何策略或实盘参数。",
    ]
    if research_mode == "GUIDED" and isinstance(user_prompt, str) and user_prompt:
        cautions.append(f"人工引导模式（GUIDED）已生效{tf_suffix}，聚焦研究提示：{user_prompt[:160]}")

    fm = evidence.get("factor_mining") or {}
    top_factors = fm.get("top_factors") or []
    mined_rules = fm.get("mined_rules") or []
    exit_diag = evidence.get("exit_diagnostics") or {}
    if fm:
        cautions.append(
            f"全因子扫描覆盖 {fm.get('factors_scanned', 0)} 个无量纲因子（含 {fm.get('extra_factors_scanned', 0)} 个扩展因子），"
            f"BH-FDR 校正显著因子 {fm.get('fdr_significant_count', 0)} 个。"
        )
    for tf in top_factors[:2]:
        if tf.get("fdr_significant"):
            dir_note = (
                f" (BUY IC={tf['buy_rank_ic']:+.3f}, SELL IC={tf['sell_rank_ic']:+.3f})"
                if tf.get("directional_asymmetry")
                else f" (Rank IC={tf['rank_ic']:+.3f})"
            )
            edge_lines.append(
                f"[全因子扫描·FDR显著] {tf['factor']}{dir_note}, 分位差 {tf['top_bottom_spread_r']:+.3f}R, q={tf['q_value']:.3f}"
            )

    hypotheses: list[HypothesisSpec] = []
    if research_mode == "GUIDED" and isinstance(user_prompt, str) and user_prompt:
        param_hint = ", ".join(matched_params) if matched_params else f"{evidence['x_factor']} / {evidence['y_factor']}"
        hypotheses.append(
            HypothesisSpec(
                title=f"人工引导聚焦假设{tf_suffix}: {user_prompt[:48]}"[:120],
                target_slot="L1_SET",
                rationale=f"响应人工提示「{user_prompt[:180]}」，结合当前非 HOLDOUT 统计分布定向聚焦可调 EA 参数子集。",
                evidence_summary=(
                    f"n={summary['executed_count']}, expectancy_r={summary['expectancy_r']:+.3f}, "
                    f"PF={summary['profit_factor']:.2f}, matched_params={param_hint}"
                ),
                proposed_change=f"优先在参数子集 ({param_hint}) 内开展小步长 L1_SET 寻优并对照基线验证。",
                falsification_criteria="WFA 样本外期望 > 0，盈利折 >= 60%，滑点压力 PF >= 1.15，±10% 参数高原留存 >= 70%。",
            )
        )

    if mined_rules:
        top_r = mined_rules[0]
        cond_desc = " AND ".join(
            f"{'|' + c['feature'] + '|' if c.get('abs_value') else c['feature']} {c['op']} {c['threshold']}"
            for c in top_r.get("conditions", [])
        )
        hypotheses.append(
            HypothesisSpec(
                title=f"全因子挖掘规则 ({top_r.get('direction', 'ALL')}){tf_suffix}: 过滤 {cond_desc}"[:120],
                target_slot="L2_DSL",
                rationale=str(top_r.get("rationale") or "确定性 1D/2D 规则扫描发现统计显著负期望区间。"),
                evidence_summary=(
                    f"n={top_r['matched_count']}, matched_r={top_r['matched_expectancy_r']:+.3f}, "
                    f"gain_r={top_r['expectancy_gain_r']:+.3f}, net_va={top_r['net_value_add_r']:+.2f}R, p={top_r['p_value']:.3f}"
                ),
                proposed_change=f"在 Slots/AlphaEntryFilter.mqh 中加入 {top_r.get('direction', 'ALL')} 方向过滤：{cond_desc}。",
                falsification_criteria="WFA 样本外期望提升 >= 0.05R，盈利折 >= 60%，滑点压力 PF >= 1.15，±10% 阈值高原留存 >= 70%。",
            )
        )
    if bleed_cells and bleed_cells[0]["expectancy_r"] < 0:
        worst = bleed_cells[0]
        param_suffix = f"（建议优先检查 {', '.join(matched_params)}）" if matched_params else ""
        hypotheses.append(
            HypothesisSpec(
                title=f"过滤负期望区间{tf_suffix}：{worst['x_label']} × {worst['y_label']}"[:120],
                target_slot="L1_SET",
                rationale="该无量纲因子组合在充足样本下持续呈现负期望，疑似高摩擦或不利波动结构。",
                evidence_summary=f"n={worst['count']}, expectancy_r={worst['expectancy_r']:+.3f}, PF={worst['profit_factor']:.2f}",
                proposed_change=(
                    f"在 Slots/AlphaEntryFilter.mqh 或对应 .set 参数中收紧 "
                    f"{evidence['x_factor']} / {evidence['y_factor']} 边界以过滤该分桶{param_suffix}。"
                ),
                falsification_criteria="WFA 样本外 PF 提升 >= 0.08 且有效成交笔数维持 >= 100，±10% 参数高原留存 >= 70%。",
            )
        )
    loss_mfe_p75 = exit_diag.get("loss_mfe_p75_atr")
    if isinstance(loss_mfe_p75, (int, float)) and loss_mfe_p75 >= 1.0:
        hypotheses.append(
            HypothesisSpec(
                title=f"L3 动态保本止盈{tf_suffix}：亏损单浮盈回吐治理 (loss MFE P75={loss_mfe_p75:.2f} ATR)"[:120],
                target_slot="L3_SLOT_CODE",
                rationale="亏损单在反转止损前普遍出现显著浮盈（MFE），表明出场插槽缺少无量纲浮盈保护机制。",
                evidence_summary=f"loss_mfe_p75_atr={loss_mfe_p75:.2f}, win_mfe_p50_atr={exit_diag.get('win_mfe_p50_atr', 0):.2f}",
                proposed_change="在 Slots/AlphaExitRule.mqh 中对 unrealized_r >= 1.0 且高点差/波动耗尽场景触发 ALPHA_EXIT_TRAIL_BE。",
                falsification_criteria="WFA OOS Calmar 提升且滑点压力 PF >= 1.15，不显著削减趋势单盈利尾部。",
            )
        )
    elif edge_cells and edge_cells[0]["expectancy_r"] > 0:
        best = edge_cells[0]
        param_suffix = f"（关联参数 {', '.join(matched_params)}）" if matched_params else ""
        hypotheses.append(
            HypothesisSpec(
                title=f"聚焦高期望高原{tf_suffix}：{best['x_label']} × {best['y_label']}"[:120],
                target_slot="L1_SET",
                rationale="该分桶呈现正向期望与较高盈亏比，值得检验邻域参数高原稳健性。",
                evidence_summary=f"n={best['count']}, expectancy_r={best['expectancy_r']:+.3f}, PF={best['profit_factor']:.2f}",
                proposed_change=f"围绕 {evidence['y_factor']}={best['y_label']} 进行 L1 邻域寻优并验证滑点压力门{param_suffix}。",
                falsification_criteria="叠加滑点压力后 OOS 净期望 > 0 且 PF >= 1.15。",
            )
        )

    return (
        DiagnosisFindings(
            top_edge_zones=edge_lines,
            top_bleed_zones=bleed_lines,
            live_backtest_drift=drift_text,
            cautions=cautions,
        ),
        hypotheses,
    )


async def run_analyst_diagnosis(req: DiagnosisRequest, settings: Settings) -> DiagnosisResponse:
    started = time.perf_counter()
    prompt_doc = load_versioned_prompt(PROMPT_VERSION)
    evidence, digest = _deterministic_evidence(req)
    effective_mode = evidence["research_mode"]
    clean_prompt = evidence.get("user_prompt")
    clean_tf = evidence.get("timeframe")
    target = resolve_provider(settings, req.provider, req.model, role="analyst")
    fallback_findings, fallback_hypotheses = _build_deterministic_diagnosis(evidence)

    if not target.is_remote:
        elapsed_ms = int((time.perf_counter() - started) * 1000)
        trace = build_trace_record(
            node="analyst",
            provider=target.provider,
            model=target.model,
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            input_payload=evidence,
            output_payload={
                "findings": fallback_findings.model_dump(),
                "hypotheses": [h.model_dump() for h in fallback_hypotheses],
            },
            token_usage=0,
            latency_ms=elapsed_ms,
        )
        return DiagnosisResponse(
            input_stats_sha256=digest,
            sample_count=evidence["summary"]["executed_count"],
            provider=target.provider,
            model=target.model,
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            trace_sha256=trace.trace_sha256,
            findings=fallback_findings,
            hypotheses=fallback_hypotheses,
            token_usage=0,
            latency_ms=elapsed_ms,
            research_mode=effective_mode,
            user_prompt=clean_prompt,
            timeframe=clean_tf,
        )

    effective_system_prompt = prompt_doc.content
    if effective_mode == "GUIDED" and clean_prompt:
        effective_system_prompt = (
            f"{prompt_doc.content}\n\n"
            "GUIDED MODE: Prioritize addressing the researcher's question in `user_prompt` using strictly "
            "the provided non-HOLDOUT statistics. When proposing L1_SET adjustments, explicitly reference "
            "relevant parameter names from `ea_param_names` if provided. Never hardcode absolute prices."
        )

    try:
        llm_res = await invoke_json_chat_async(
            target=target,
            system_prompt=effective_system_prompt,
            user_payload=evidence,
            timeout_sec=settings.rsi_request_timeout_sec,
            temperature=0.1,
        )
        findings = DiagnosisFindings.model_validate(llm_res.parsed["findings"])
        hypotheses = [HypothesisSpec.model_validate(h) for h in llm_res.parsed.get("hypotheses", [])]
        elapsed_ms = int((time.perf_counter() - started) * 1000)
        trace = build_trace_record(
            node="analyst",
            provider=llm_res.provider,
            model=llm_res.model,
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            input_payload=evidence,
            output_payload={
                "findings": findings.model_dump(),
                "hypotheses": [h.model_dump() for h in hypotheses],
            },
            token_usage=llm_res.token_usage,
            latency_ms=elapsed_ms,
        )
        return DiagnosisResponse(
            input_stats_sha256=digest,
            sample_count=evidence["summary"]["executed_count"],
            provider=llm_res.provider,
            model=llm_res.model,
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            trace_sha256=trace.trace_sha256,
            findings=findings,
            hypotheses=hypotheses,
            token_usage=llm_res.token_usage,
            latency_ms=elapsed_ms,
            research_mode=effective_mode,
            user_prompt=clean_prompt,
            timeframe=clean_tf,
        )
    except Exception as exc:  # noqa: BLE001
        logger.warning(
            "Analyst LLM call failed (%s/%s), falling back to deterministic attribution: %s",
            target.provider,
            target.model,
            exc,
        )
        elapsed_ms = int((time.perf_counter() - started) * 1000)
        fallback_findings.cautions.append(
            f"远程 LLM ({target.provider}/{target.model}) 调用超时或不可用，已自动降级为确定性统计归因。"
        )
        trace = build_trace_record(
            node="analyst",
            provider=f"{target.provider}:fallback",
            model="deterministic-analyst-v1",
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            input_payload=evidence,
            output_payload={
                "findings": fallback_findings.model_dump(),
                "hypotheses": [h.model_dump() for h in fallback_hypotheses],
            },
            token_usage=0,
            latency_ms=elapsed_ms,
        )
        return DiagnosisResponse(
            input_stats_sha256=digest,
            sample_count=evidence["summary"]["executed_count"],
            provider=f"{target.provider}:fallback",
            model="deterministic-analyst-v1",
            prompt_version=prompt_doc.version,
            prompt_sha256=prompt_doc.sha256,
            trace_sha256=trace.trace_sha256,
            findings=fallback_findings,
            hypotheses=fallback_hypotheses,
            token_usage=0,
            latency_ms=elapsed_ms,
            research_mode=effective_mode,
            user_prompt=clean_prompt,
            timeframe=clean_tf,
        )
