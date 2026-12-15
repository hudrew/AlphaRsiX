#!/usr/bin/env bash
# One-click Build + Compile + Restart + Health-Check + WSL2 Keepalive script (WSL2 Ubuntu)
# Usage:
#   ./scripts/restart-dev.sh                       # Full build (backend+frontend) + restart + healthcheck + keepalive logs
#   ./scripts/restart-dev.sh --no-build            # Fast restart without rebuilding Docker images
#   ./scripts/restart-dev.sh --backend-only        # Rebuild backend (alpharsix-admin) only + restart both
#   ./scripts/restart-dev.sh --frontend-only       # Rebuild frontend (alpharsix-dashboard) only + restart both
#   ./scripts/restart-dev.sh --no-keepalive        # Exit after health-check (no log tail)
#   ./scripts/restart-dev.sh --no-db               # Run without PostgreSQL durable notification persistence
#   ./scripts/restart-dev.sh --proxy http://127.0.0.1:7897

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd -P)"
if [[ ! -f "$PROJECT_DIR/docker-compose.yml" || ! -d "$PROJECT_DIR/alpharsix" ]]; then
  echo "[ERR] AlphaRsiX workspace not found" >&2
  exit 1
fi
cd "${PROJECT_DIR}"

PROXY_URL="${HTTP_PROXY:-http://127.0.0.1:7897}"
BUILD_MODE="all"   # all | backend | frontend | none
KEEP_ALIVE="true"
USE_DB="true"
TAIL_LINES="20"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-build|--skip-build)
      BUILD_MODE="none"
      shift
      ;;
    --backend-only)
      BUILD_MODE="backend"
      shift
      ;;
    --frontend-only)
      BUILD_MODE="frontend"
      shift
      ;;
    --no-keepalive|--detach)
      KEEP_ALIVE="false"
      shift
      ;;
    --no-db)
      USE_DB="false"
      shift
      ;;
    --proxy)
      PROXY_URL="${2:-}"
      shift 2
      ;;
    --tail)
      TAIL_LINES="${2:-20}"
      shift 2
      ;;
    -h|--help)
      sed -n '2,10p' "$0"
      exit 0
      ;;
    *)
      echo "[ERR] Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

export HTTP_PROXY="${PROXY_URL}"
export HTTPS_PROXY="${PROXY_URL}"
export http_proxy="${PROXY_URL}"
export https_proxy="${PROXY_URL}"
export NO_PROXY="localhost,127.0.0.1,::1"
export no_proxy="localhost,127.0.0.1,::1"

echo "================================================================"
echo " Market Alpharsix Web - One-Click Build / Restart / WSL2 Keepalive"
echo " Project : ${PROJECT_DIR}"
echo " Proxy   : ${PROXY_URL:-<direct>}"
echo " Build   : ${BUILD_MODE}"
echo " DB Mode : ${USE_DB}"
echo " KeepLive: ${KEEP_ALIVE}"
echo "================================================================"

# 1. Stop legacy Python sync loop (replaced by embedded Quartz scheduler) & stale renamed containers
pkill -f "scripts/sync_recent_klines.py" 2>/dev/null || true
docker rm -f market-alpharsix-engine-alpharsix-admin-1 market-alpharsix-engine-alpharsix-dashboard-1 >/dev/null 2>&1 || true

# 1b. Optional PostgreSQL durable persistence for notification configs (enabled by default; disable with --no-db)
if [[ "${USE_DB}" == "true" ]]; then
  PG_PORT="${POSTGRES_PORT:-5432}"
  PG_DB="${POSTGRES_DB:-market_alpharsix}"
  PG_USER="${POSTGRES_USER:-quant}"
  PG_PASS="${POSTGRES_PASSWORD:-quant_pass}"
  if [[ -z "${ALPHARSIX_CONFIG_SECRET_KEY:-}" ]]; then
    KEY_DIR="${HOME}/.alpharsix"
    KEY_FILE="${KEY_DIR}/notification-master.key"
    mkdir -p "${KEY_DIR}"
    if [[ ! -s "${KEY_FILE}" ]]; then
      (umask 077 && openssl rand -base64 32 > "${KEY_FILE}")
    fi
    ALPHARSIX_CONFIG_SECRET_KEY="$(tr -d '\r\n' < "${KEY_FILE}")"
  fi
  export POSTGRES_PORT="${PG_PORT}"
  export POSTGRES_DB="${PG_DB}"
  export POSTGRES_USER="${PG_USER}"
  export POSTGRES_PASSWORD="${PG_PASS}"
  export ALPHARSIX_DB_ENABLED="${ALPHARSIX_DB_ENABLED:-true}"
  export ALPHARSIX_DB_URL="${ALPHARSIX_DB_URL:-jdbc:postgresql://127.0.0.1:${PG_PORT}/${PG_DB}}"
  export ALPHARSIX_DB_USER="${ALPHARSIX_DB_USER:-${PG_USER}}"
  export ALPHARSIX_DB_PASSWORD="${ALPHARSIX_DB_PASSWORD:-${PG_PASS}}"
  export ALPHARSIX_CONFIG_SECRET_KEY
  echo "[0/4] Starting PostgreSQL 16 (pg_data durable volume) for notification config persistence..."
  docker compose --profile db up -d postgres
  PG_READY="false"
  for i in $(seq 1 30); do
    if docker compose --profile db exec -T postgres pg_isready -U "${PG_USER}" -d "${PG_DB}" >/dev/null 2>&1; then
      PG_READY="true"
      break
    fi
    sleep 1
  done
  if [[ "${PG_READY}" != "true" ]]; then
    echo "[ERR] PostgreSQL did not become ready within 30s." >&2
    docker compose --profile db logs --tail 30 postgres >&2
    exit 1
  fi
fi

# 2. Optional Docker multi-stage build (Java 25 Maven verify + Vue 3 Vite bundle)
case "${BUILD_MODE}" in
  all)
    echo "[1/4] Building backend (Java 25 + JUnit 5) & frontend (Vue 3)..."
    docker compose build alpharsix-admin alpharsix-dashboard
    ;;
  backend)
    echo "[1/4] Building backend (Java 25 + JUnit 5)..."
    docker compose build alpharsix-admin
    ;;
  frontend)
    echo "[1/4] Building frontend (Vue 3)..."
    docker compose build alpharsix-dashboard
    ;;
  none)
    echo "[1/4] Skipping Docker build (--no-build)..."
    ;;
esac

# 3. Force recreate & start services with host networking + proxy
echo "[2/4] Starting alpharsix-admin & alpharsix-dashboard..."
docker compose up -d --no-build --force-recreate alpharsix-admin alpharsix-dashboard

# 4. Health verification (wait up to 30s for JVM + Nginx readiness)
echo "[3/4] Verifying endpoints on http://localhost:8088 ..."
READY="false"
for i in $(seq 1 30); do
  CODE="$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8088/api/system/status || echo 000)"
  if [[ "${CODE}" == "200" ]]; then
    READY="true"
    break
  fi
  sleep 1
done

if [[ "${READY}" != "true" ]]; then
  echo "[ERR] Backend did not become ready within 30s. Recent logs:" >&2
  docker compose logs --tail 40 alpharsix-admin alpharsix-dashboard >&2
  exit 1
fi

for EP in "/" "/api/system/status" "/api/scheduler/status" "/api/alerts" "/api/alerts/config" "/data/manifest.json"; do
  CODE="$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:8088${EP}" || echo 000)"
  printf "  [HTTP %s] http://localhost:8088%s\n" "${CODE}" "${EP}"
  if [[ "${CODE}" != "200" ]]; then
    echo "[WARN] Endpoint ${EP} returned HTTP ${CODE}" >&2
  fi
done

PERSIST_BACKEND="$(curl --noproxy '*' -s http://127.0.0.1:8088/api/alerts/config | grep -oE '"backend":"[^"]+"' | head -n 1 || true)"

echo ""
echo "[OK] Services are UP:"
echo "  - Dashboard UI    : http://localhost:8088/"
echo "  - Admin API       : http://127.0.0.1:8089/api/"
echo "  - Quartz Scheduler: http://localhost:8088/api/scheduler/status"
echo "  - Notify Store    : ${PERSIST_BACKEND:-unknown}"

if [[ "${KEEP_ALIVE}" == "true" ]]; then
  echo ""
  echo "[4/4] Attaching live container logs to keep WSL2 awake (Ctrl+C to detach; containers keep running)..."
  exec docker compose logs -f --tail "${TAIL_LINES}" alpharsix-admin alpharsix-dashboard
else
  echo "[4/4] Detached mode (--no-keepalive). Done."
fi
