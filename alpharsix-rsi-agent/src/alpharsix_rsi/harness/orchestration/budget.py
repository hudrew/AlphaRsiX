from __future__ import annotations

from alpharsix_rsi.domain.schemas import BudgetCheckRequest, BudgetCheckResponse


def check_campaign_budget(req: BudgetCheckRequest) -> BudgetCheckResponse:
    if req.token_usage_total >= req.max_total_tokens:
        return BudgetCheckResponse(
            should_stop=True,
            status="BUDGET_EXCEEDED",
            reason=f"Token 消耗 ({req.token_usage_total}) 已达到上限 ({req.max_total_tokens})，触发预算熔断。",
        )
    if req.max_wall_time_min > 0 and req.elapsed_min >= req.max_wall_time_min:
        return BudgetCheckResponse(
            should_stop=True,
            status="BUDGET_EXCEEDED",
            reason=f"运行时长 ({req.elapsed_min:.1f}m) 已达到上限 ({req.max_wall_time_min}m)，触发超时熔断。",
        )
    if req.consecutive_no_improve >= req.early_stop_patience:
        return BudgetCheckResponse(
            should_stop=True,
            status="EARLY_STOPPED",
            reason=f"连续 {req.consecutive_no_improve} 代无 OOS Fitness 提升（阈值 {req.early_stop_patience}），自动早停收敛。",
        )
    if req.current_generation >= req.max_generations:
        return BudgetCheckResponse(
            should_stop=True,
            status="COMPLETED",
            reason=f"已完成全部 {req.max_generations} 代进化。",
        )
    return BudgetCheckResponse(
        should_stop=False,
        status="RUNNING",
        reason=f"继续第 {req.current_generation + 1}/{req.max_generations} 代进化。",
    )
