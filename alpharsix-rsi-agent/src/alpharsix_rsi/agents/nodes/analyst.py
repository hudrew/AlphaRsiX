from __future__ import annotations

import hashlib
import json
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
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    DiagnosisFindings,
    DiagnosisRequest,
    DiagnosisResponse,
    HypothesisSpec,
)
from alpharsix_rsi.harness.orchestration.trace import build_trace_record

PROMPT_VERSION = "analyst_v1"

__all__ = [
    "PROMPT_VERSION",
    "ProviderTarget",
    "list_configured_providers",
    "resolve_provider",
    "run_analyst_diagnosis",
]


def _deterministic_evidence(req: DiagnosisRequest) -> tuple[dict[str, Any], str]:
    summary = compute_summary(req.snapshots)
    heatmap = compute_heatmap(req.snapshots, req.x_factor, req.y_factor, bins=5, metric="expectancy_r")
    valid_cells = [c for c in heatmap.cells if not c.low_sample]
    top_edge = sorted(valid_cells, key=lambda c: c.expectancy_r, reverse=True)[:3]
    top_bleed = sorted(valid_cells, key=lambda c: c.expectancy_r)[:3]

    payload = {
        "symbol": req.symbol,
        "summary": summary.model_dump(),
        "x_factor": req.x_factor,
        "y_factor": req.y_factor,
        "top_edge_cells": [c.model_dump() for c in top_edge],
        "top_bleed_cells": [c.model_dump() for c in top_bleed],
        "low_sample_cells_count": sum(1 for c in heatmap.cells if c.low_sample and c.count > 0),
    }
    canonical = json.dumps(payload, sort_keys=True, ensure_ascii=False)
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    return payload, digest


def _build_deterministic_diagnosis(evidence: dict[str, Any]) -> tuple[DiagnosisFindings, list[HypothesisSpec]]:
    summary = evidence["summary"]
    edge_cells = evidence["top_edge_cells"]
    bleed_cells = evidence["top_bleed_cells"]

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

    hypotheses: list[HypothesisSpec] = []
    if bleed_cells and bleed_cells[0]["expectancy_r"] < 0:
        worst = bleed_cells[0]
        hypotheses.append(
            HypothesisSpec(
                title=f"过滤负期望区间：{worst['x_label']} × {worst['y_label']}",
                target_slot="L1_SET",
                rationale="该无量纲因子组合在充足样本下持续呈现负期望，疑似高摩擦或不利波动结构。",
                evidence_summary=f"n={worst['count']}, expectancy_r={worst['expectancy_r']:+.3f}, PF={worst['profit_factor']:.2f}",
                proposed_change=f"在 Slots/AlphaEntryFilter.mqh 或对应 .set 参数中收紧 {evidence['x_factor']} / {evidence['y_factor']} 边界以过滤该分桶。",
                falsification_criteria="WFA 样本外 PF 提升 >= 0.08 且有效成交笔数维持 >= 100，±10% 参数高原留存 >= 70%。",
            )
        )
    if edge_cells and edge_cells[0]["expectancy_r"] > 0:
        best = edge_cells[0]
        hypotheses.append(
            HypothesisSpec(
                title=f"聚焦高期望高原：{best['x_label']} × {best['y_label']}",
                target_slot="L1_SET",
                rationale="该分桶呈现正向期望与较高盈亏比，值得检验邻域参数高原稳健性。",
                evidence_summary=f"n={best['count']}, expectancy_r={best['expectancy_r']:+.3f}, PF={best['profit_factor']:.2f}",
                proposed_change=f"围绕 {evidence['y_factor']}={best['y_label']} 进行 L1 邻域寻优并验证滑点压力门。",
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
        )

    try:
        llm_res = await invoke_json_chat_async(
            target=target,
            system_prompt=prompt_doc.content,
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
        )
    except Exception:  # noqa: BLE001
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
        )
