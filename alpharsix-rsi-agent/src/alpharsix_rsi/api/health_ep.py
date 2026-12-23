from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends

from alpharsix_rsi import __version__
from alpharsix_rsi.agents.llm_factory import list_configured_providers, resolve_provider
from alpharsix_rsi.config import Settings, get_settings

router = APIRouter(prefix="/internal/rsi", tags=["health"])


@router.get("/health")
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
