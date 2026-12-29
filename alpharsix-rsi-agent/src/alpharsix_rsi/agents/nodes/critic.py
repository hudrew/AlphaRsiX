from __future__ import annotations

import re

from alpharsix_rsi.domain.schemas import CriticReviewRequest, CriticReviewResponse
from alpharsix_rsi.harness.orchestration.memory_store import (
    compute_hypothesis_fingerprint,
    find_duplicate_failed_lesson,
)

_ABS_PRICE_HINT_RE = re.compile(
    r"(?:(?:price|价位|价格|bid|ask|gold|xauusd|above|below|exceeds|高于|低于|突破|跌破)\s*(?:>=|<=|>|<|==|在)?\s*\$?[1-9]\d{2,})",
    re.IGNORECASE,
)
_HOLDOUT_PEEK_RE = re.compile(
    r"(?:holdout|blind\s*test|final_test|盲测集|盲测期)[^。；;.\n]{0,40}(?:调参|选阈值|校准|fit|tune|optimize|calibrate)"
    r"|(?:调参|选阈值|校准|fit|tune|optimize|calibrate)[^。；;.\n]{0,40}(?:holdout|blind\s*test|final_test|盲测集|盲测期)",
    re.IGNORECASE,
)
_SINGLE_DATE_OVERFIT_RE = re.compile(
    r"(?:排除|跳过|避开|exclude|skip|block|filter\s+out)\s*(?:20\d{2}[-/年]\d{1,2}[-/月]\d{1,2}日?|20\d{6})",
    re.IGNORECASE,
)


def evaluate_hypothesis_critic(req: CriticReviewRequest) -> CriticReviewResponse:
    """Layer 2/4 Red-Team Critic: rejects non-falsifiable, absolute-price, HOLDOUT-peeking, date-overfit, high-DoF, or duplicate hypotheses."""
    reasons: list[str] = []
    hyp = req.hypothesis

    if len(hyp.falsification_criteria.strip()) < 10:
        reasons.append("假设缺少具体可证伪标准（falsification_criteria 过短）。")

    if len(hyp.evidence_summary.strip()) < 6:
        reasons.append("假设缺少确定性统计证据摘要（evidence_summary）。")

    combined = f"{hyp.title} {hyp.rationale} {hyp.proposed_change}"
    if _ABS_PRICE_HINT_RE.search(combined):
        reasons.append("检测到非平稳绝对价位硬编码倾向，请改用 ATR / EMA 无量纲特征。")

    if _HOLDOUT_PEEK_RE.search(f"{combined} {hyp.evidence_summary}"):
        reasons.append("红线拦截：检测到利用 HOLDOUT/盲测期 调参或选阈值企图（必须严格物理隔离）。")

    if _SINGLE_DATE_OVERFIT_RE.search(combined):
        reasons.append("检测到针对单一历史日期硬编码剔除的过拟合倾向，请改用无量纲波动/事件窗口特征。")

    if req.mutated_param_count > req.max_mutated_params:
        reasons.append(
            f"单代变异参数自由度超限：{req.mutated_param_count} > {req.max_mutated_params}。"
        )

    is_dup, sim, matched = find_duplicate_failed_lesson(
        target_slot=hyp.target_slot,
        title=hyp.title,
        proposed_change=hyp.proposed_change,
        failed_lessons=req.failed_lessons,
    )
    if is_dup:
        reasons.append(f"假设与历史失败教训高度重复（相似度 {sim:.2f}）：{matched}")

    fp = compute_hypothesis_fingerprint(hyp.target_slot, hyp.title, hyp.proposed_change)
    return CriticReviewResponse(
        verdict="APPROVED" if not reasons else "REJECTED",
        fingerprint=fp,
        duplicate_similarity=sim,
        reasons=reasons,
    )
