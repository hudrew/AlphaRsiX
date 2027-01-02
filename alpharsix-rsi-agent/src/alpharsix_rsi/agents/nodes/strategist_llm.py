"""Structured LLM adapter for the Strategist node with explicit error classification (Doc 24 P1-A)."""
from __future__ import annotations

import logging
import math
from dataclasses import dataclass, field
from typing import Any, Literal

from pydantic import ValidationError

from alpharsix_rsi.agents.llm_factory import invoke_json_chat_sync, resolve_provider
from alpharsix_rsi.config import Settings
from alpharsix_rsi.domain.schemas import (
    HypothesisSpec,
    L2DslRenderRequest,
    L3SlotRenderRequest,
)

logger = logging.getLogger(__name__)

LlmErrorKind = Literal[
    "NONE",
    "NOT_CONFIGURED",
    "TRANSPORT_OR_TIMEOUT",
    "SCHEMA_VALIDATION_ERROR",
]


@dataclass(frozen=True)
class LlmStrategistResult:
    hypothesis: HypothesisSpec | None = None
    l2_dsl: L2DslRenderRequest | None = None
    l3_exit: L3SlotRenderRequest | None = None
    l1_param_targets: dict[str, float] = field(default_factory=dict)
    token_usage: int = 0
    provider: str = "mock"
    model: str = "deterministic-strategist-v1"
    error_kind: LlmErrorKind = "NONE"
    fallback_reason: str | None = None


def invoke_structured_strategist_llm(
    *,
    settings: Settings | None,
    override_provider: str | None,
    role_models: dict[str, str] | None,
    system_prompt: str,
    user_payload: dict[str, Any],
    evolution_level: Literal["L1_SET", "L2_DSL", "L3_SLOT_CODE"],
) -> LlmStrategistResult:
    """Invoke remote JSON LLM with strict schema validation and explicit error classification.

    Never swallows internal programming errors (TypeError/AttributeError); only converts
    expected remote/transport failures and Pydantic schema mismatches into structured fallback results.
    """
    if settings is None:
        return LlmStrategistResult(
            error_kind="NOT_CONFIGURED",
            fallback_reason="LLM settings not provided; using deterministic strategist",
        )
    target = resolve_provider(
        settings,
        override_provider=override_provider,
        role="strategist",
        role_models=role_models,
    )
    if not target.is_remote:
        return LlmStrategistResult(
            provider=target.provider,
            model=target.model,
            error_kind="NOT_CONFIGURED",
            fallback_reason=f"Provider '{target.provider}' is local/mock; using deterministic strategist",
        )

    res = invoke_json_chat_sync(
        target=target,
        system_prompt=system_prompt,
        user_payload=user_payload,
        timeout_sec=settings.rsi_request_timeout_sec,
        temperature=0.2,
    )
    if res is None:
        return LlmStrategistResult(
            provider=f"{target.provider}:fallback",
            model="deterministic-strategist-v1",
            error_kind="TRANSPORT_OR_TIMEOUT",
            fallback_reason=f"Remote LLM '{target.provider}/{target.model}' unavailable or timed out",
        )

    parsed = res.parsed
    if not isinstance(parsed, dict):
        return LlmStrategistResult(
            token_usage=res.token_usage,
            provider=f"{target.provider}:fallback",
            model="deterministic-strategist-v1",
            error_kind="SCHEMA_VALIDATION_ERROR",
            fallback_reason="Remote LLM returned non-object JSON payload",
        )

    hyp: HypothesisSpec | None = None
    l2_req: L2DslRenderRequest | None = None
    l3_req: L3SlotRenderRequest | None = None
    l1_targets: dict[str, float] = {}
    try:
        raw_hyp = parsed.get("hypothesis", parsed)
        if isinstance(raw_hyp, dict):
            raw_hyp_copy = dict(raw_hyp)
            raw_hyp_copy["target_slot"] = evolution_level
            hyp = HypothesisSpec.model_validate(raw_hyp_copy)
        if evolution_level == "L1_SET" and isinstance(parsed.get("l1_param_targets"), dict):
            for k, v in parsed["l1_param_targets"].items():
                if (
                    isinstance(k, str)
                    and k.strip()
                    and isinstance(v, (int, float))
                    and not isinstance(v, bool)
                    and math.isfinite(float(v))
                ):
                    l1_targets[k.strip()] = float(v)
        if evolution_level == "L2_DSL" and isinstance(parsed.get("l2_dsl"), dict):
            l2_req = L2DslRenderRequest.model_validate(parsed["l2_dsl"])
        if evolution_level == "L3_SLOT_CODE" and isinstance(parsed.get("l3_exit"), dict):
            l3_req = L3SlotRenderRequest.model_validate(parsed["l3_exit"])
    except (ValidationError, ValueError, KeyError) as exc:
        logger.warning("Structured LLM strategist schema validation failed: %s", exc)
        return LlmStrategistResult(
            token_usage=res.token_usage,
            provider=f"{target.provider}:fallback",
            model="deterministic-strategist-v1",
            error_kind="SCHEMA_VALIDATION_ERROR",
            fallback_reason=f"LLM schema validation error: {type(exc).__name__}",
        )

    if hyp is None:
        return LlmStrategistResult(
            token_usage=res.token_usage,
            provider=f"{target.provider}:fallback",
            model="deterministic-strategist-v1",
            error_kind="SCHEMA_VALIDATION_ERROR",
            fallback_reason="LLM payload omitted valid hypothesis object",
        )

    return LlmStrategistResult(
        hypothesis=hyp,
        l2_dsl=l2_req,
        l3_exit=l3_req,
        l1_param_targets=l1_targets,
        token_usage=res.token_usage,
        provider=res.provider,
        model=res.model,
        error_kind="NONE",
        fallback_reason=None,
    )
