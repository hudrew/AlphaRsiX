from __future__ import annotations

from fastapi import APIRouter

from alpharsix_rsi.api.attribution_ep import router as attribution_router
from alpharsix_rsi.api.campaign_ep import router as campaign_router
from alpharsix_rsi.api.guardrails_ep import router as guardrails_router
from alpharsix_rsi.api.health_ep import router as health_router
from alpharsix_rsi.api.verification_ep import router as verification_router


def build_api_router() -> APIRouter:
    api_router = APIRouter()
    api_router.include_router(health_router)
    api_router.include_router(attribution_router)
    api_router.include_router(guardrails_router)
    api_router.include_router(verification_router)
    api_router.include_router(campaign_router)
    return api_router
