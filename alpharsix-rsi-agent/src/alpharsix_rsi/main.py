from __future__ import annotations

import hmac
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, status

from alpharsix_rsi import __version__
from alpharsix_rsi.agents.nodes.analyst import (
    list_configured_providers,
    resolve_provider,
    run_analyst_diagnosis,
)
from alpharsix_rsi.agents.nodes.mutator import propose_l1_set_mutation
from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.config import Settings, get_settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied, UnsupportedFactorError
from alpharsix_rsi.domain.schemas import (
    AttributionSummary,
    DiagnosisRequest,
    DiagnosisResponse,
    EvaluateGatesRequest,
    FeatureSnapshot,
    GatesVerdict,
    HeatmapRequest,
    HeatmapResponse,
    L1MutationProposalRequest,
    L1MutationProposalResponse,
    Mql5AuditReport,
)
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source
from alpharsix_rsi.harness.verification.gates import evaluate_four_gates


def verify_internal_token(
    settings: Annotated[Settings, Depends(get_settings)],
    x_internal_service_token: Annotated[str | None, Header()] = None,
) -> None:
    expected = settings.rsi_internal_token.strip()
    if not expected:
        return
    supplied = (x_internal_service_token or "").strip()
    if not hmac.compare_digest(supplied, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid X-Internal-Service-Token",
        )


def create_app() -> FastAPI:
    app = FastAPI(title="AlphaRsiX α-Rsi AI Harness Sidecar", version=__version__)

    @app.get("/internal/rsi/health")
    def health(settings: Annotated[Settings, Depends(get_settings)]) -> dict[str, object]:
        target = resolve_provider(settings)
        return {
            "status": "UP",
            "version": __version__,
            "activeProvider": target.provider,
            "activeModel": target.model,
            "holdoutIsolated": True,
            "configuredProviders": list_configured_providers(settings),
        }

    @app.post(
        "/internal/rsi/attribution/summary",
        response_model=AttributionSummary,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_summary(snapshots: list[FeatureSnapshot]) -> AttributionSummary:
        try:
            return compute_summary(snapshots)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/heatmap",
        response_model=HeatmapResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_heatmap(req: HeatmapRequest) -> HeatmapResponse:
        try:
            return compute_heatmap(req.snapshots, req.x_factor, req.y_factor, req.bins, req.metric)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except UnsupportedFactorError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post(
        "/internal/rsi/attribution/ai-diagnose",
        response_model=DiagnosisResponse,
        dependencies=[Depends(verify_internal_token)],
    )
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

    @app.post(
        "/internal/rsi/guardrails/audit-mql5",
        response_model=Mql5AuditReport,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_audit_mql5(payload: dict[str, str]) -> Mql5AuditReport:
        return audit_mql5_slot_source(payload.get("source", ""))

    @app.post(
        "/internal/rsi/verification/evaluate-gates",
        response_model=GatesVerdict,
        dependencies=[Depends(verify_internal_token)],
    )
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
        )

    @app.post(
        "/internal/rsi/evolution/propose-l1",
        response_model=L1MutationProposalResponse,
        dependencies=[Depends(verify_internal_token)],
    )
    def post_propose_l1(req: L1MutationProposalRequest) -> L1MutationProposalResponse:
        try:
            return propose_l1_set_mutation(req)
        except HoldoutAccessDenied as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    return app


app = create_app()
