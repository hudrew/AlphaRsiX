#!/usr/bin/env bash
# Usage: bash alpharsix-research/tools/_internal/smoke.sh RUN_DIR UV_ENV LAB_IMAGE WEB_IMAGE
set -euo pipefail
run=$(realpath "$1")
venv=$(realpath "$2")
lab=$3
web=$4
src=$(realpath "$(dirname "$0")/../..")
py=python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
test -d "$venv/lib/python3.12/site-packages/pyarrow"
test -f "$run/manifest.json"
stage=$(mktemp -d)
# Synthetic fixtures only. The server sees the staged reports through a read-only mount.
chmod 0755 "$stage"
pg="alpha-pg-$(openssl rand -hex 8)"
export ADMIN_API_TOKEN=$(openssl rand -hex 32)
export VIEWER_API_TOKEN=$(openssl rand -hex 32)
export ALPHA_WORKER_KEY=$(openssl rand -hex 32)
export POSTGRES_PASSWORD=$(openssl rand -hex 32)
export ALPHARSIX_DB_PASSWORD=$POSTGRES_PASSWORD
cleanup() {
  docker stop "$pg-web" "$pg-api" "$pg" >/dev/null 2>&1 || true
}
docker run --rm -d --name "$pg" --network none --tmpfs /var/lib/postgresql/data -e TZ=UTC -e POSTGRES_PASSWORD postgres:16-alpine >/dev/null
trap cleanup EXIT
for i in {1..30}; do
  if docker exec "$pg" pg_isready -U postgres -h 127.0.0.1 >/dev/null; then break; fi
  sleep 1
done
shared=(--network "container:$pg" --rm)
docker run -d "${shared[@]}" --name "$pg-api" --tmpfs /app/sql:ro --entrypoint java -e TZ=UTC -e ALPHARSIX_DB_ENABLED=true \
  -e ALPHARSIX_DB_URL=jdbc:postgresql://127.0.0.1:5432/postgres -e ALPHARSIX_DB_USER=postgres \
  -e ALPHARSIX_DB_PASSWORD -e ALPHARSIX_RESEARCH_ENABLED=true -e ALPHARSIX_RESEARCH_ARTIFACT_DIR=/research-artifacts \
  -v "$stage:/research-artifacts:ro" -e ADMIN_API_TOKEN -e VIEWER_API_TOKEN \
  -e LIVE_SYNC_SCHEDULER_ENABLED=false "$lab" -Duser.timezone=UTC -jar /app/alpharsix-server.jar >/dev/null
docker run -d "${shared[@]}" --name "$pg-web" "$web" >/dev/null
for i in {1..45}; do
  if docker exec "$pg-web" wget -qO- http://127.0.0.1:8088/actuator/health >/dev/null 2>&1; then break; fi
  sleep 1
done
python3 "$src/tools/research_cli.py" register-demo "$run/manifest.json" | docker exec -i "$pg" psql -q -U postgres -v ON_ERROR_STOP=1
client=(docker run "${shared[@]}" -v "$src:/src:ro" -e ADMIN_API_TOKEN -e VIEWER_API_TOKEN "$py" python /src/tests/integration/http/smoke_http.py)
"${client[@]}" submit
docker run "${shared[@]}" --read-only --memory=512m --cpus=1 --pids-limit=64 --cap-drop ALL \
  --security-opt no-new-privileges --user "$(id -u):$(id -g)" -v "$src:/src:ro" \
  -v "$venv/lib/python3.12/site-packages:/usr/local/lib/python3.12/site-packages:ro" \
  -e PYTHONDONTWRITEBYTECODE=1 -e ALPHA_WORKER_KEY -v "$run:/input:ro" -v "$stage:/staging" \
  "$py" python /src/tools/research_cli.py worker /input /staging
docker run "${shared[@]}" -v "$src:/src:ro" -v "$stage:/staging:ro" \
  -e ADMIN_API_TOKEN -e VIEWER_API_TOKEN -e ALPHA_WORKER_KEY "$py" python /src/tests/integration/http/smoke_http.py forged
report=$(find "$stage" -mindepth 3 -maxdepth 3 -name report.md -type f)
test -f "$report"
original=$(mktemp)
cp "$report" "$original"
printf '\nreplaced\n' >> "$report"
"${client[@]}" tampered
mv "$original" "$report"
chmod 0644 "$report"
"${client[@]}" review
echo "Verified synthetic artifacts in $stage"
