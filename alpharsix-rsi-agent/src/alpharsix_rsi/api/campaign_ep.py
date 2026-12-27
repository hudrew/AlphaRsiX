from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException

from alpharsix_rsi.agents.mutators import (
    propose_l1_set_mutation,
    render_l2_entry_filter_mqh,
    render_l3_exit_rule_mqh,
)
from alpharsix_rsi.agents.nodes.critic import evaluate_hypothesis_critic
from alpharsix_rsi.agents.nodes.reflector import reflect_trial_outcome
from alpharsix_rsi.agents.orchestrator import execute_dual_loop_request
from alpharsix_rsi.api.deps import verify_internal_token
from alpharsix_rsi.config import Settings, get_settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied
from alpharsix_rsi.domain.schemas import (
    CriticReviewRequest,
    CriticReviewResponse,
    DualLoopRunRequest,
    DualLoopRunResponse,
    L1MutationProposalRequest,
    L1MutationProposalResponse,
    L2DslRenderRequest,
    L2DslRenderResponse,
    L3SlotRenderRequest,
    L3SlotRenderResponse,
    ReflectTrialRequest,
    ReflectTrialResponse,
)

router = APIRouter(
    prefix="/internal/rsi",
    tags=["campaign"],
    dependencies=[Depends(verify_internal_token)],
)


@router.post("/evolution/propose-l1", response_model=L1MutationProposalResponse)
def post_propose_l1(req: L1MutationProposalRequest) -> L1MutationProposalResponse:
    try:
        return propose_l1_set_mutation(req)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/evolution/render-l2-dsl", response_model=L2DslRenderResponse)
def post_render_l2_dsl(req: L2DslRenderRequest) -> L2DslRenderResponse:
    try:
        return render_l2_entry_filter_mqh(req)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/evolution/render-l3-exit", response_model=L3SlotRenderResponse)
def post_render_l3_exit(req: L3SlotRenderRequest) -> L3SlotRenderResponse:
    try:
        return render_l3_exit_rule_mqh(req)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/agents/critic-review", response_model=CriticReviewResponse)
def post_critic_review(req: CriticReviewRequest) -> CriticReviewResponse:
    return evaluate_hypothesis_critic(req)


@router.post("/agents/reflect", response_model=ReflectTrialResponse)
def post_reflect_trial(
    req: ReflectTrialRequest,
    settings: Annotated[Settings, Depends(get_settings)],
) -> ReflectTrialResponse:
    params_hint = (
        f" [params={req.mutated_params}]"
        if req.mutated_params
        else ""
    )
    res = reflect_trial_outcome(
        target_slot=req.target_slot,
        final_verdict=req.final_verdict,
        reject_code=req.reject_code,
        reject_detail=req.reject_detail,
        proposed_change=f"{req.proposed_change}{params_hint}".strip(),
        settings=settings,
        provider=req.provider,
        role_models=req.role_models,
    )
    return ReflectTrialResponse(
        lesson_type=res.lesson_type,
        summary_text=res.summary_text,
        actionable_rule=res.actionable_rule,
        token_usage=res.token_usage,
        llm_used=res.llm_used,
    )


@router.post("/evolution/run-dual-loop", response_model=DualLoopRunResponse)
def post_run_dual_loop(
    req: DualLoopRunRequest,
    settings: Annotated[Settings, Depends(get_settings)],
) -> DualLoopRunResponse:
    try:
        return execute_dual_loop_request(req, settings=settings)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
