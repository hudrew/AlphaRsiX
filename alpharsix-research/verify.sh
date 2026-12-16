#!/usr/bin/env bash
# Run from the repository root under WSL. Never bind a real config, output, tick or terminal directory.
set -euo pipefail
export TZ=UTC
cd "$(dirname "$(realpath "$0")")/.."
r=alpharsix-research
tmp=$(mktemp -d)
echo "Evidence directory: $tmp"
export ALPHA_CHECK_TAG="verify-$(openssl rand -hex 6)"
export UV_PROJECT_ENVIRONMENT=$tmp/env
# Freeze the verifier and consumer together for both runs.
mkdir -p "$tmp/$r" "$tmp/alpharsix/test-fixtures/config"
cp "$r"/*.py "$r"/*.sh "$r"/{pyproject.toml,uv.lock,compose.check.yml,check_sealed_receipts.sql} "$tmp/$r/"
# Shell preflight regression tests need the same relative, frozen fixture layout as L1.
cp alpharsix/test-fixtures/config/{xauusd-pilot,instruments,alpharsix-engine-default}.yaml "$tmp/alpharsix/test-fixtures/config/"
r=$tmp/$r
python3 "$r/check_contracts.py"
uv sync --project "$r" --frozen
"$tmp/env/bin/python" -m pytest -q -p no:cacheprovider "$r"
mkdir -p "$tmp/src"
cp --parents -r .dockerignore alpharsix/{pom.xml,lombok.config,Dockerfile} \
  alpharsix/{common,engine,indicator,extensions,backtest,server}/pom.xml \
  alpharsix/{common,engine,indicator,extensions,backtest,server}/src \
  alpharsix/test-fixtures/config/{alpha-001,xauusd-pilot,instruments,alpharsix-engine-default,indicators-default}.yaml \
  alpharsix-web/{.dockerignore,Dockerfile,package.json,package-lock.json,index.html,tsconfig.json,vite.config.ts,vitest.config.ts,nginx.conf,src} "$tmp/src/"
sed -i -E 's/^([ ]*webhookUrl:).*/\1 ""/' "$tmp/src/alpharsix/test-fixtures/config/indicators-default.yaml"
sed -i 's/mvn -B -ntp -U/mvn -B -ntp -Duser.timezone=UTC/' "$tmp/src/alpharsix/Dockerfile"
if [[ "${ALPHA_OFFLINE:-0}" == 1 ]]; then
  sed -i 's/mvn -B -ntp/mvn -B -ntp -o/' "$tmp/src/alpharsix/Dockerfile"
fi
cp "$r/compose.check.yml" "$tmp/src/compose.yml"
compose=(docker compose -p "$ALPHA_CHECK_TAG" -f "$tmp/src/compose.yml")
"${compose[@]}" config --quiet
"${compose[@]}" --progress plain build >"$tmp/build.log" 2>&1 || { tail -60 "$tmp/build.log"; exit 1; }
lab=alpharsix-lab:$ALPHA_CHECK_TAG
web=alpharsix-web:$ALPHA_CHECK_TAG
docker image inspect --format '{{.Id}}' "$lab" "$web" > "$tmp/images.txt"
mkdir "$tmp/runs"
sandbox=(docker run --rm --network none --user "$(id -u):$(id -g)" --memory=1500m -v "$tmp/runs:/work")
"${sandbox[@]}" "$lab" --demo-synthetic --demo-hours 72 --threads 1 --ai-mode mock --export-features --output /work/base > "$tmp/mock.log"
for name in A B; do
  "${sandbox[@]}" --entrypoint java "$lab" -Duser.timezone=UTC -Xmx1g -cp /app/alpharsix-lab.jar \
    com.quant.alpharsix.backtest.research.AlphaReplay /app/config "/work/$name"
  "$tmp/env/bin/python" "$r/research.py" "$tmp/runs/$name" "$tmp/runs/report$name"
done
diff -qr "$tmp/runs/A" "$tmp/runs/B"
diff -qr "$tmp/runs/reportA" "$tmp/runs/reportB"
echo "PASS: byte-identical replay inputs, reports and Parquet"
"${sandbox[@]}" --entrypoint java "$lab" -Duser.timezone=UTC -Xmx1g -cp /app/alpharsix-lab.jar \
  com.quant.alpharsix.backtest.research.MicroTableExporter --plan xauusd-pilot.yaml /app/config /work/micro
ALPHA_MICRO_EXPORT="$tmp/runs/micro" "$tmp/env/bin/python" -m pytest -q -p no:cacheprovider \
  "$r/test_sweep_validation.py" -k java_reclaim_export
cp -r "$tmp/runs/A" "$tmp/runs/corrupt"
printf 'X' >> "$tmp/runs/corrupt/labels.json"
if "$tmp/env/bin/python" "$r/research.py" "$tmp/runs/corrupt" "$tmp/runs/rejected" 2>"$tmp/rejected.log"; then
  echo "Tamper accepted" >&2
  exit 1
fi
grep -q labels.json "$tmp/runs/rejected/failure.json"
test ! -e "$tmp/runs/rejected/summary.json"
echo "PASS: altered label rejected"
bash "$r/smoke.sh" "$tmp/runs/A" "$tmp/env" "$lab" "$web"
pg="alpha-pg-$(openssl rand -hex 8)"
export POSTGRES_PASSWORD=$(openssl rand -hex 32)
docker run -d --rm --network none --name "$pg" --tmpfs /var/lib/postgresql/data -e POSTGRES_PASSWORD -e TZ=UTC postgres:16-alpine >/dev/null
trap 'docker stop "$pg" >/dev/null' EXIT
for i in {1..30}; do
  if docker exec "$pg" pg_isready -U postgres -h 127.0.0.1 >/dev/null; then break; fi
  sleep 1
done
cat "$tmp/src/alpharsix/server/src/main/resources"/research/V*.sql | docker exec -i "$pg" psql -U postgres -q -v ON_ERROR_STOP=1
python3 "$r/check_pg.py" "$pg" "$tmp/runs/reportA/summary.json"
docker exec -i "$pg" psql -U postgres -q -v ON_ERROR_STOP=1 < "$r/check_sealed_receipts.sql"
docker exec "$pg" pg_dump -U postgres -Fc postgres > "$tmp/synthetic.dump"
docker exec "$pg" createdb -U postgres restored
docker exec -i "$pg" pg_restore -U postgres -e -d restored < "$tmp/synthetic.dump"
docker exec "$pg" psql -U postgres -d restored -v ON_ERROR_STOP=1 -c "
 BEGIN;
 UPDATE ah.queue SET enabled=false;
 UPDATE ah.task_attempt SET ended_at=clock_timestamp(),outcome='RESTORE' WHERE ended_at IS NULL;
 UPDATE ah.task SET state='FAILED',lease_until=null,worker_id=null WHERE state IN ('RUNNING','CANCELLING');
 UPDATE ah.credential SET revoked=true;
 COMMIT;"
for tbl in holdout_use artifact publication audit_event; do
  for db in postgres restored; do
    docker exec "$pg" psql -U postgres -d "$db" -Atc "select to_jsonb(t)::text from ah.$tbl t order by 1" | sha256sum > "$tmp/$tbl-$db"
  done
  diff "$tmp/$tbl-postgres" "$tmp/$tbl-restored"
done
echo "PASS: recovery, publication, consumption and audit hashes"
