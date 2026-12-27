from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException

from alpharsix_rsi.agents.nodes.analyst import run_analyst_diagnosis
from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.analytics.diagnostics import compute_exit_diagnostics, compute_reconcile
from alpharsix_rsi.analytics.importance import run_factor_mining
from alpharsix_rsi.api.deps import verify_internal_token
from alpharsix_rsi.config import Settings, get_settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied, UnsupportedFactorError
from alpharsix_rsi.domain.schemas import (
    AttributionSummary,
    DiagnosisRequest,
    DiagnosisResponse,
    ExitDiagnosticsRequest,
    ExitDiagnosticsResponse,
    FactorMiningRequest,
    FactorMiningResponse,
    FeatureSnapshot,
    HeatmapRequest,
    HeatmapResponse,
    ReconcileRequest,
    ReconcileResponse,
)

router = APIRouter(
    prefix="/internal/rsi/attribution",
    tags=["attribution"],
    dependencies=[Depends(verify_internal_token)],
)


@router.post("/summary", response_model=AttributionSummary)
def post_summary(snapshots: list[FeatureSnapshot]) -> AttributionSummary:
    try:
        return compute_summary(snapshots)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/heatmap", response_model=HeatmapResponse)
def post_heatmap(req: HeatmapRequest) -> HeatmapResponse:
    try:
        return compute_heatmap(req.snapshots, req.x_factor, req.y_factor, req.bins, req.metric)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except UnsupportedFactorError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.post("/exit-diagnostics", response_model=ExitDiagnosticsResponse)
def post_exit_diagnostics(req: ExitDiagnosticsRequest) -> ExitDiagnosticsResponse:
    try:
        return compute_exit_diagnostics(req.snapshots)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/reconcile", response_model=ReconcileResponse)
def post_reconcile(req: ReconcileRequest) -> ReconcileResponse:
    try:
        return compute_reconcile(req.live_snapshots, req.backtest_snapshots, req.tolerance_sec)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/factor-mining", response_model=FactorMiningResponse)
def post_factor_mining(req: FactorMiningRequest) -> FactorMiningResponse:
    try:
        return run_factor_mining(req)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc


@router.post("/ai-diagnose", response_model=DiagnosisResponse)
async def post_diagnose(
    req: DiagnosisRequest,
    settings: Annotated[Settings, Depends(get_settings)],
) -> DiagnosisResponse:
    try:
        return await run_analyst_diagnosis(req, settings)
    except HoldoutAccessDenied as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except UnsupportedFactorError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
