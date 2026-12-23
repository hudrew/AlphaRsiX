from __future__ import annotations

from fastapi import APIRouter, Depends

from alpharsix_rsi.api.deps import verify_internal_token
from alpharsix_rsi.domain.schemas import (
    CausalCheckRequest,
    CausalCheckResponse,
    Mql5AuditReport,
    SlotBoundaryCheckRequest,
    SlotBoundaryCheckResponse,
)
from alpharsix_rsi.harness.guardrails.causal_check import run_causal_perturbation_check
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.guardrails.slot_boundary import verify_slot_boundary

router = APIRouter(
    prefix="/internal/rsi/guardrails",
    tags=["guardrails"],
    dependencies=[Depends(verify_internal_token)],
)


@router.post("/audit-mql5", response_model=Mql5AuditReport)
def post_audit_mql5(payload: dict[str, str]) -> Mql5AuditReport:
    return audit_mql5_slot_source(payload.get("source", ""))


@router.post("/causal-check", response_model=CausalCheckResponse)
def post_causal_check(req: CausalCheckRequest) -> CausalCheckResponse:
    return run_causal_perturbation_check(req)


@router.post("/verify-slot-boundary", response_model=SlotBoundaryCheckResponse)
def post_verify_slot_boundary(req: SlotBoundaryCheckRequest) -> SlotBoundaryCheckResponse:
    return verify_slot_boundary(req)
