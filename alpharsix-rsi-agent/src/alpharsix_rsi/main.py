from __future__ import annotations

import hmac
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, status

from alpharsix_rsi import __version__
from alpharsix_rsi.agents.nodes.analyst import resolve_provider, run_analyst_diagnosis
from alpharsix_rsi.analytics.bucketing import compute_heatmap, compute_summary
from alpharsix_rsi.config import Settings, get_settings
from alpharsix_rsi.domain.exceptions import HoldoutAccessDenied, UnsupportedFactorError
from alpharsix_rsi.domain.schemas import (
    AttributionSummary,
    DiagnosisRequest,
    DiagnosisResponse,
    FeatureSnapshot,
    HeatmapRequest,
    HeatmapResponse,
    Mql5AuditReport,
)
from alpharsix_rsi.harness.guardrails.mql5_auditor import audit_mql5_slot_source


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

    return app


app = create_app()
