FROM python:3.12-slim AS base

ARG HTTP_PROXY=""
ARG HTTPS_PROXY=""
ENV HTTP_PROXY=${HTTP_PROXY} \
    HTTPS_PROXY=${HTTPS_PROXY} \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    UV_SYSTEM_PYTHON=1

WORKDIR /app

RUN pip install --no-cache-dir uv

COPY pyproject.toml ./
COPY src ./src

RUN uv pip install --system --no-cache .

EXPOSE 8095

CMD ["sh", "-c", "exec uvicorn alpharsix_rsi.main:app --host 127.0.0.1 --port \"${RSI_PORT:-8095}\""]
