from __future__ import annotations

from fastapi import FastAPI

from alpharsix_rsi import __version__
from alpharsix_rsi.api.deps import verify_internal_token
from alpharsix_rsi.api.router import build_api_router

__all__ = ["app", "create_app", "verify_internal_token"]


def create_app() -> FastAPI:
    app = FastAPI(title="AlphaRsiX α-Rsi AI Harness Sidecar", version=__version__)
    app.include_router(build_api_router())
    return app


app = create_app()
