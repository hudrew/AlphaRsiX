from __future__ import annotations

import asyncio
import json
import logging
import time
from dataclasses import dataclass
from typing import Any

import httpx

from alpharsix_rsi.config import Settings

logger = logging.getLogger(__name__)

_RETRYABLE_HTTP_STATUSES: frozenset[int] = frozenset({429, 500, 502, 503, 504})
_DEFAULT_MAX_RETRIES = 1
_DEFAULT_RETRY_BACKOFF_SEC = 0.25


@dataclass(frozen=True)
class ProviderTarget:
    provider: str
    model: str
    base_url: str | None
    api_key: str | None

    @property
    def is_remote(self) -> bool:
        return self.provider != "mock" and bool(self.base_url) and bool(self.api_key)


@dataclass(frozen=True)
class LlmJsonResult:
    parsed: dict[str, Any]
    token_usage: int
    provider: str
    model: str


def resolve_provider(
    settings: Settings,
    override_provider: str | None = None,
    override_model: str | None = None,
    *,
    role: str | None = None,
    role_models: dict[str, str] | None = None,
) -> ProviderTarget:
    """Resolve LLM provider & model with role-level model routing (analyst/strategist/critic/reflector)."""
    requested = (override_provider or settings.rsi_default_provider or "auto").strip().lower()
    role_model = ""
    if role and role_models:
        role_model = str(role_models.get(role) or "").strip()
    custom_model = (override_model or role_model or settings.rsi_default_model or "").strip()

    candidates: list[tuple[str, str, str, str]] = [
        ("deepseek", custom_model or "deepseek-chat", "https://api.deepseek.com/v1", settings.deepseek_api_key),
        (
            "dashscope",
            custom_model or "qwen-plus",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            settings.dashscope_api_key,
        ),
        ("openai", custom_model or "gpt-4o-mini", "https://api.openai.com/v1", settings.openai_api_key),
        (
            "openrouter",
            custom_model or "deepseek/deepseek-chat",
            "https://openrouter.ai/api/v1",
            settings.openrouter_api_key,
        ),
    ]

    if requested == "mock":
        return ProviderTarget("mock", "deterministic-analyst-v1", None, None)

    if requested != "auto":
        for name, model, url, key in candidates:
            if name == requested and key:
                return ProviderTarget(name, model, url, key)
        if requested == "ollama" and settings.ollama_base_url:
            return ProviderTarget(
                "ollama",
                custom_model or "qwen2.5:14b",
                settings.ollama_base_url.rstrip("/") + "/v1",
                "ollama",
            )
        return ProviderTarget("mock", "deterministic-analyst-v1", None, None)

    for name, model, url, key in candidates:
        if key:
            return ProviderTarget(name, model, url, key)
    return ProviderTarget("mock", "deterministic-analyst-v1", None, None)


def list_configured_providers(settings: Settings) -> list[dict[str, object]]:
    """Return provider readiness metadata without ever exposing API keys or secrets."""
    return [
        {
            "id": "deepseek",
            "label": "DeepSeek",
            "configured": bool(settings.deepseek_api_key.strip()),
            "defaultModel": "deepseek-chat",
        },
        {
            "id": "dashscope",
            "label": "DashScope (通义)",
            "configured": bool(settings.dashscope_api_key.strip()),
            "defaultModel": "qwen-plus",
        },
        {
            "id": "openai",
            "label": "OpenAI",
            "configured": bool(settings.openai_api_key.strip()),
            "defaultModel": "gpt-4o-mini",
        },
        {
            "id": "openrouter",
            "label": "OpenRouter",
            "configured": bool(settings.openrouter_api_key.strip()),
            "defaultModel": "deepseek/deepseek-chat",
        },
        {
            "id": "ollama",
            "label": "Ollama (本地)",
            "configured": bool(settings.ollama_base_url.strip()),
            "defaultModel": "qwen2.5:14b",
        },
        {
            "id": "mock",
            "label": "Mock (确定性统计)",
            "configured": True,
            "defaultModel": "deterministic-analyst-v1",
        },
    ]


def _build_chat_body(
    model: str,
    system_prompt: str,
    user_payload: dict[str, Any],
    temperature: float = 0.1,
) -> dict[str, Any]:
    return {
        "model": model,
        "temperature": temperature,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": json.dumps(user_payload, ensure_ascii=False)},
        ],
    }


def _parse_chat_json_response(data: dict[str, Any], target: ProviderTarget) -> LlmJsonResult:
    content = str(data["choices"][0]["message"]["content"])
    parsed = json.loads(content)
    if not isinstance(parsed, dict):
        raise TypeError("LLM response JSON root must be an object")
    usage = int(data.get("usage", {}).get("total_tokens", 0))
    return LlmJsonResult(
        parsed=parsed,
        token_usage=max(0, usage),
        provider=target.provider,
        model=target.model,
    )


def _is_retryable_http_error(exc: Exception) -> bool:
    if isinstance(exc, (httpx.TimeoutException, httpx.ConnectError, httpx.RemoteProtocolError)):
        return True
    if isinstance(exc, httpx.HTTPStatusError):
        return exc.response.status_code in _RETRYABLE_HTTP_STATUSES
    return False


async def invoke_json_chat_async(
    *,
    target: ProviderTarget,
    system_prompt: str,
    user_payload: dict[str, Any],
    timeout_sec: float = 30.0,
    temperature: float = 0.1,
    max_retries: int = _DEFAULT_MAX_RETRIES,
    retry_backoff_sec: float = _DEFAULT_RETRY_BACKOFF_SEC,
) -> LlmJsonResult:
    """Invoke OpenAI-compatible chat completions asynchronously with bounded retries on transient 5xx/timeout."""
    if not target.is_remote or not target.base_url or not target.api_key:
        raise RuntimeError("Target provider is not configured for remote LLM calls")
    body = _build_chat_body(target.model, system_prompt, user_payload, temperature=temperature)
    attempts = max(1, min(3, int(max_retries) + 1))
    last_exc: Exception | None = None
    async with httpx.AsyncClient(timeout=timeout_sec) as client:
        for attempt in range(attempts):
            try:
                resp = await client.post(
                    f"{target.base_url}/chat/completions",
                    headers={"Authorization": f"Bearer {target.api_key}"},
                    json=body,
                )
                resp.raise_for_status()
                return _parse_chat_json_response(resp.json(), target)
            except Exception as exc:
                last_exc = exc
                if attempt + 1 < attempts and _is_retryable_http_error(exc):
                    logger.warning(
                        "Remote LLM (%s/%s) async transient error on attempt %d/%d (%s); retrying once.",
                        target.provider,
                        target.model,
                        attempt + 1,
                        attempts,
                        type(exc).__name__,
                    )
                    if retry_backoff_sec > 0:
                        await asyncio.sleep(retry_backoff_sec * (attempt + 1))
                    continue
                raise
    raise RuntimeError(f"Remote LLM call failed after {attempts} attempts: {last_exc}")


def invoke_json_chat_sync(
    *,
    target: ProviderTarget,
    system_prompt: str,
    user_payload: dict[str, Any],
    timeout_sec: float = 25.0,
    temperature: float = 0.1,
    max_retries: int = _DEFAULT_MAX_RETRIES,
    retry_backoff_sec: float = _DEFAULT_RETRY_BACKOFF_SEC,
) -> LlmJsonResult | None:
    """Invoke OpenAI-compatible chat completions synchronously with bounded retries; returns None on fallback."""
    if not target.is_remote or not target.base_url or not target.api_key:
        return None
    body = _build_chat_body(target.model, system_prompt, user_payload, temperature=temperature)
    attempts = max(1, min(3, int(max_retries) + 1))
    with httpx.Client(timeout=timeout_sec) as client:
        for attempt in range(attempts):
            try:
                resp = client.post(
                    f"{target.base_url}/chat/completions",
                    headers={"Authorization": f"Bearer {target.api_key}"},
                    json=body,
                )
                resp.raise_for_status()
                return _parse_chat_json_response(resp.json(), target)
            except Exception as exc:  # noqa: BLE001
                if attempt + 1 < attempts and _is_retryable_http_error(exc):
                    logger.warning(
                        "Remote LLM (%s/%s) sync transient error on attempt %d/%d (%s); retrying once.",
                        target.provider,
                        target.model,
                        attempt + 1,
                        attempts,
                        type(exc).__name__,
                    )
                    if retry_backoff_sec > 0:
                        time.sleep(retry_backoff_sec * (attempt + 1))
                    continue
                logger.warning(
                    "Remote LLM (%s/%s) sync call failed (%s); falling back to deterministic logic.",
                    target.provider,
                    target.model,
                    type(exc).__name__,
                )
                return None
    return None
