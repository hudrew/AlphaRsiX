from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException

from alpharsix_rsi.analytics.drift import evaluate_drift_radar
from alpharsix_rsi.api.deps import verify_internal_token
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.schemas import (
    BudgetCheckRequest,
    BudgetCheckResponse,
    DriftEvaluateRequest,
    DriftEvaluateResponse,
    EvaluateGatesRequest,
    FunnelDecideRequest,
    FunnelDecideResponse,
    GatesVerdict,
    L2PrescreenRequest,
    L2PrescreenResponse,
    L3PrescreenRequest,
    L3PrescreenResponse,
    MonteCarloRequest,
    MonteCarloResponse,
)
from alpharsix_rsi.harness.orchestration.budget import check_campaign_budget
from alpharsix_rsi.harness.verification.funnel import decide_funnel_action
from alpharsix_rsi.harness.verification.gates import evaluate_four_gates
from alpharsix_rsi.harness.verification.monte_carlo import run_monte_carlo_bootstrap
from alpharsix_rsi.harness.verification.prescreen import prescreen_l2_dsl, prescreen_l3_exit

router = APIRouter(
    prefix="/internal/rsi",
    tags=["verification"],
    dependencies=[Depends(verify_internal_token)],
)


@router.post("/verification/evaluate-gates", response_model=GatesVerdict)
def post_evaluate_gates(req: EvaluateGatesRequest) -> GatesVerdict:
    return evaluate_four_gates(
        oos_trades=req.oos_trades,
        is_expectancy=req.is_expectancy,
        oos_expectancy=req.oos_expectancy,
        wfa_profitable_fold_ratio=req.wfa_profitable_fold_ratio,
        stress_expectancy=req.stress_expectancy,
        stress_pf=req.stress_pf,
        center_fitness=req.center_fitness,
        plateau_neighbor_avg_fitness=req.plateau_neighbor_avg_fitness,
        plateau_has_cliff_loss=req.plateau_has_cliff_loss,
        oos_calmar=req.oos_calmar,
        oos_pf=req.oos_pf,
        dd_penalty=req.dd_penalty,
        total_trials_n=req.total_trials_n,
        policy=req.policy,
        oos_trade_returns=req.oos_trade_returns,
        profile_cumulative_trials_n=req.profile_cumulative_trials_n,
        max_corr_existing=req.max_corr_existing,
        path_smoothness=req.path_smoothness,
        skip_plateau=req.skip_plateau,
        extra_cost_r_per_trade=req.extra_cost_r_per_trade,
        rule_complexity_count=req.rule_complexity_count,
    )


@router.post("/verification/prescreen-l2", response_model=L2PrescreenResponse)
def post_prescreen_l2(req: L2PrescreenRequest) -> L2PrescreenResponse:
    try:
        return prescreen_l2_dsl(req)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/verification/prescreen-l3", response_model=L3PrescreenResponse)
def post_prescreen_l3(req: L3PrescreenRequest) -> L3PrescreenResponse:
    try:
        return prescreen_l3_exit(req)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/verification/funnel-decide", response_model=FunnelDecideResponse)
def post_funnel_decide(req: FunnelDecideRequest) -> FunnelDecideResponse:
    return decide_funnel_action(req)


@router.post("/verification/monte-carlo", response_model=MonteCarloResponse)
def post_monte_carlo(req: MonteCarloRequest) -> MonteCarloResponse:
    return run_monte_carlo_bootstrap(req)


@router.post("/orchestration/budget-check", response_model=BudgetCheckResponse)
def post_budget_check(req: BudgetCheckRequest) -> BudgetCheckResponse:
    return check_campaign_budget(req)


@router.post("/monitoring/evaluate-drift", response_model=DriftEvaluateResponse)
def post_evaluate_drift(req: DriftEvaluateRequest) -> DriftEvaluateResponse:
    return evaluate_drift_radar(req)
