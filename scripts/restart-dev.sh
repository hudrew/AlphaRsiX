#!/usr/bin/env bash
# One-click Build + Compile + Restart + Health-Check + WSL2 Keepalive script (WSL2 Ubuntu)
# Usage:
#   ./scripts/restart-dev.sh                       # Full build (backend+frontend) + restart + healthcheck + keepalive logs
#   ./scripts/restart-dev.sh --no-build            # Fast restart without rebuilding Docker images
#   ./scripts/restart-dev.sh --backend-only        # Rebuild backend (alpharsix-admin) only + restart both
#   ./scripts/restart-dev.sh --frontend-only       # Rebuild frontend (alpharsix-dashboard) only + restart both
#   ./scripts/restart-dev.sh --no-keepalive        # Exit after health-check (no log tail)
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
echo " KeepLive: ${KEEP_ALIVE}"
echo "================================================================"

# 1. Stop legacy Python sync loop (replaced by embedded Quartz scheduler) & stale renamed containers
pkill -f "scripts/sync_recent_klines.py" 2>/dev/null || true
docker rm -f market-alpharsix-engine-alpharsix-admin-1 market-alpharsix-engine-alpharsix-dashboard-1 >/dev/null 2>&1 || true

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

for EP in "/" "/api/system/status" "/api/scheduler/status" "/api/alerts" "/data/manifest.json"; do
  CODE="$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:8088${EP}" || echo 000)"
  printf "  [HTTP %s] http://localhost:8088%s\n" "${CODE}" "${EP}"
  if [[ "${CODE}" != "200" ]]; then
    echo "[WARN] Endpoint ${EP} returned HTTP ${CODE}" >&2
  fi
done

echo ""
echo "[OK] Services are UP:"
echo "  - Dashboard UI    : http://localhost:8088/"
echo "  - Admin API       : http://127.0.0.1:8089/api/"
echo "  - Quartz Scheduler: http://localhost:8088/api/scheduler/status"

if [[ "${KEEP_ALIVE}" == "true" ]]; then
  echo ""
  echo "[4/4] Attaching live container logs to keep WSL2 awake (Ctrl+C to detach; containers keep running)..."
  exec docker compose logs -f --tail "${TAIL_LINES}" alpharsix-admin alpharsix-dashboard
else
  echo "[4/4] Detached mode (--no-keepalive). Done."
fi
