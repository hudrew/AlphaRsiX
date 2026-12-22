"""Deterministic SHA-256 trace recorder for LLM/Harness invocations (Doc 19 §2-§3)."""
from __future__ import annotations

import hashlib
import json
import time
from typing import Any

from pydantic import BaseModel


class TraceRecord(BaseModel):
    node: str
    provider: str
    model: str
    prompt_version: str
    prompt_sha256: str
    input_sha256: str
    output_sha256: str
    trace_sha256: str
    token_usage: int
    latency_ms: int
    recorded_at_utc_ms: int


def _canonical_sha256(payload: Any) -> str:
    raw = json.dumps(payload, sort_keys=True, ensure_ascii=False, default=str)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def build_trace_record(
    *,
    node: str,
    provider: str,
    model: str,
    prompt_version: str,
    prompt_sha256: str,
    input_payload: Any,
    output_payload: Any,
    token_usage: int = 0,
    latency_ms: int = 0,
) -> TraceRecord:
    input_sha = _canonical_sha256(input_payload)
    output_sha = _canonical_sha256(output_payload)
    envelope = {
        "node": node,
        "provider": provider,
        "model": model,
        "prompt_version": prompt_version,
        "prompt_sha256": prompt_sha256,
        "input_sha256": input_sha,
        "output_sha256": output_sha,
    }
    return TraceRecord(
        node=node,
        provider=provider,
        model=model,
        prompt_version=prompt_version,
        prompt_sha256=prompt_sha256,
        input_sha256=input_sha,
        output_sha256=output_sha,
        trace_sha256=_canonical_sha256(envelope),
        token_usage=max(0, int(token_usage)),
        latency_ms=max(0, int(latency_ms)),
        recorded_at_utc_ms=int(time.time() * 1000),
    )
