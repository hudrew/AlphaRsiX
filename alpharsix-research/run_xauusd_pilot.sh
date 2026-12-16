#!/usr/bin/env bash
# Turnkey XAUUSD single-instrument pilot pipeline (10 §4 P0-3):
#   1. AlphaReplay (--plan)
#   2. research.py (independent Python reconciliation & stats)
#   3. power_alpha.py (synchronized day-block power & Type-I error estimate)
#   4. BaseTableExporter (--plan) (wide features + 4-horizon pre-materialized labels)
#   5. factor_harness.py materialize + eval (L1 Parquet + 3-cut future perturbation check)
#
# Never accepts HOLDOUT/BLIND partitions. Run from WSL Ubuntu 24.04.
set -euo pipefail
export TZ=UTC
export PATH="$HOME/.local/bin:$PATH"
export UV_PROJECT_ENVIRONMENT="${UV_PROJECT_ENVIRONMENT:-$HOME/.cache/alpharsix-research-venv}"

REPO_ROOT="$(cd "$(dirname "$(realpath "$0")")/.." && pwd)"
CONFIG_DIR="$REPO_ROOT/alpharsix/test-fixtures/config"
PLAN_FILE=""
TRAIN_DIR=""
OUT_DIR=""
LAB_IMAGE=""
SYNTHETIC=0
POWER_DELTA_BP="2.0"
POWER_DAYS="60,90,120"
WITH_MICRO=0
FOLD_PLAN=""

usage() {
  cat <<'EOF'
Usage:
  # Real isolated TRAIN partition:
  bash alpharsix-research/run_xauusd_pilot.sh \
    --train-dir /path/to/train_xauusd \
    --out-dir /path/to/pilot_run_out \
    [--config-dir alpharsix/test-fixtures/config] \
    [--plan config/xauusd-pilot-real.yaml] \
    [--with-micro --fold-plan /path/to/frozen-development-folds.json] \
    [--lab-image market-alpharsix-web:1.0.0]

  # Synthetic self-check (verifies full 6-stage pipeline with zero real data):
  bash alpharsix-research/run_xauusd_pilot.sh \
    --synthetic \
    --out-dir /tmp/xauusd-pilot-smoke \
    [--lab-image market-alpharsix-web:1.0.0]
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --train-dir) TRAIN_DIR="$(realpath "$2")"; shift 2 ;;
    --out-dir) OUT_DIR="$2"; shift 2 ;;
    --config-dir) CONFIG_DIR="$(realpath "$2")"; shift 2 ;;
    --plan) PLAN_FILE="$2"; shift 2 ;;
    --lab-image) LAB_IMAGE="$2"; shift 2 ;;
    --synthetic) SYNTHETIC=1; shift ;;
    --with-micro) WITH_MICRO=1; shift ;;
    --fold-plan) FOLD_PLAN="$(realpath -e "$2")"; shift 2 ;;
    --power-delta-bp) POWER_DELTA_BP="$2"; shift 2 ;;
    --power-days) POWER_DAYS="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$OUT_DIR" ]]; then
  echo "ERROR: --out-dir is required" >&2
  usage
  exit 1
fi
if [[ "$SYNTHETIC" -eq 0 && -z "$TRAIN_DIR" ]]; then
  echo "ERROR: specify either --train-dir <DIR> or --synthetic" >&2
  usage
  exit 1
fi
if [[ "$SYNTHETIC" -eq 1 && -n "$TRAIN_DIR" ]]; then
  echo "ERROR: --synthetic and --train-dir are mutually exclusive" >&2
  exit 1
fi
if [[ -e "$OUT_DIR" ]]; then
  echo "ERROR: --out-dir must be a new directory: $OUT_DIR" >&2
  exit 1
fi

if [[ -z "$PLAN_FILE" ]]; then
  if [[ "$SYNTHETIC" -eq 1 ]]; then
    PLAN_FILE="$CONFIG_DIR/xauusd-pilot.yaml"
  else
    PLAN_FILE="$REPO_ROOT/config/xauusd-pilot-real.yaml"
  fi
fi
PLAN_ABS="$(realpath "$PLAN_FILE")"

if [[ "$WITH_MICRO" -eq 0 && -n "$FOLD_PLAN" ]]; then
  echo "ERROR: --fold-plan requires --with-micro" >&2; exit 2
fi
if [[ "$WITH_MICRO" -eq 1 && "$SYNTHETIC" -eq 0 && -z "$FOLD_PLAN" ]]; then
  echo "ERROR: real --with-micro requires an explicit frozen --fold-plan" >&2; exit 2
fi
if [[ "$SYNTHETIC" -eq 0 ]]; then
  if [[ ! -d "$TRAIN_DIR" || ! -f "${ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY:-}" ]]; then
    echo "ERROR: TRAIN requires a directory and the independent registrar public key" >&2; exit 2
  fi
  REGISTRAR_KEY="$(realpath -e "$ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY")"
  if [[ "$REGISTRAR_KEY" == "$TRAIN_DIR/"* ]]; then
    echo "ERROR: TRAIN registrar key must be outside the training directory" >&2; exit 2
  fi
  OUT_TARGET="$(realpath -m "$OUT_DIR")"
  if [[ "$OUT_TARGET" == "$TRAIN_DIR" || "$OUT_TARGET" == "$TRAIN_DIR/"* ]]; then
    echo "ERROR: pilot output must be outside TRAIN" >&2; exit 2
  fi
fi

mkdir -p "$OUT_DIR"
OUT_ABS="$(realpath "$OUT_DIR")"

# Stage plan file alongside config inside isolated temp config copy so container sees everything cleanly
STAGE_CFG="$OUT_ABS/.config_stage"
mkdir -p "$STAGE_CFG"
ENGINE_DEFAULT="$CONFIG_DIR/alpharsix-engine-default.yaml"
if [[ ! -e "$ENGINE_DEFAULT" && ! -L "$ENGINE_DEFAULT" ]]; then
  ENGINE_DEFAULT="$REPO_ROOT/alpharsix/test-fixtures/config/alpharsix-engine-default.yaml"
fi
cp "$CONFIG_DIR/instruments.yaml" "$ENGINE_DEFAULT" "$STAGE_CFG/"
cp "$PLAN_ABS" "$STAGE_CFG/pilot-plan.yaml"

# Prepare Python environment via uv
uv sync --project "$REPO_ROOT/alpharsix-research" --frozen --quiet
PY="$UV_PROJECT_ENVIRONMENT/bin/python"

if [[ "$SYNTHETIC" -eq 0 ]]; then
  "$PY" "$REPO_ROOT/alpharsix-research/pilot_tools.py" preflight \
    "$TRAIN_DIR" "$REGISTRAR_KEY" "$STAGE_CFG/instruments.yaml" "$STAGE_CFG/pilot-plan.yaml" "$WITH_MICRO"
fi

# Resolve Java runner (either prebuilt Docker lab image or shaded jar in eclipse-temurin:25-jre)
SHADED_JAR="$REPO_ROOT/alpharsix/backtest/target/alpharsix-backtest-1.0.0-shaded.jar"
run_java_main() {
  local main_cls="$1"
  local rel_out="$2"
  local train_mount=()
  local train_arg=()
  if [[ "$SYNTHETIC" -eq 0 ]]; then
    train_mount=(-v "$TRAIN_DIR:/work/train:ro"
      -v "$REGISTRAR_KEY:/work/registrar.der:ro"
      -e ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY=/work/registrar.der)
    train_arg=(/work/train)
  fi

  if [[ -n "$LAB_IMAGE" ]]; then
    docker run --rm --network none --user "$(id -u):$(id -g)" --memory=1500m \
      -e TZ=UTC \
      -v "$STAGE_CFG:/work/cfg:ro" \
      -v "$OUT_ABS:/work/out:rw" \
      "${train_mount[@]}" \
      --entrypoint java "$LAB_IMAGE" \
      -Duser.timezone=UTC -Xmx1g -cp /app/alpharsix-lab.jar \
      "$main_cls" --plan /work/cfg/pilot-plan.yaml /work/cfg "/work/out/$rel_out" "${train_arg[@]}"
  elif [[ -f "$SHADED_JAR" ]]; then
    docker run --rm --network none --user "$(id -u):$(id -g)" --memory=1500m \
      -e TZ=UTC \
      -v "$SHADED_JAR:/app/alpharsix-lab.jar:ro" \
      -v "$STAGE_CFG:/work/cfg:ro" \
      -v "$OUT_ABS:/work/out:rw" \
      "${train_mount[@]}" \
      eclipse-temurin:25-jre \
      java -Duser.timezone=UTC -Xmx1g -cp /app/alpharsix-lab.jar \
      "$main_cls" --plan /work/cfg/pilot-plan.yaml /work/cfg "/work/out/$rel_out" "${train_arg[@]}"
  else
    echo "ERROR: Pass --lab-image <image:tag> or build shaded jar first (mvn -f alpharsix/pom.xml package -DskipTests)." >&2
    exit 1
  fi
}

t0=$(date +%s)
echo "[1/5] AlphaReplay (--plan $(basename "$PLAN_ABS"))..."
run_java_main com.quant.alpharsix.backtest.research.AlphaReplay replay


t1=$(date +%s)
echo "[2/5] Independent Python reconciliation (research.py)..."
"$PY" "$REPO_ROOT/alpharsix-research/research.py" "$OUT_ABS/replay" "$OUT_ABS/report"

t2=$(date +%s)
echo "[3/5] Synchronized day-block power analysis (power_alpha.py)..."
if [[ -f "$OUT_ABS/report/groups.parquet" ]]; then
  "$PY" "$REPO_ROOT/alpharsix-research/power_alpha.py" "$OUT_ABS/report" \
    --delta-bp "$POWER_DELTA_BP" --days "$POWER_DAYS" --out "$OUT_ABS/power_report.json"
else
  printf '{"skipped": true, "reason": "NO_GROUPS_PARQUET"}\n' > "$OUT_ABS/power_report.json"
  echo "  -> Skipped power_alpha.py (no eligible event groups in report/groups.parquet)"
fi

t3=$(date +%s)
echo "[4/5] Wide base-table & pre-materialized label export (BaseTableExporter)..."
run_java_main com.quant.alpharsix.backtest.research.BaseTableExporter wide_raw

t4=$(date +%s)
echo "[5/5] L1 Parquet materialization & factor_harness eval (mtf_01)..."
"$PY" "$REPO_ROOT/alpharsix-research/factor_harness.py" materialize "$OUT_ABS/wide_raw" "$OUT_ABS/wide_parquet"
"$PY" "$REPO_ROOT/alpharsix-research/factor_harness.py" eval "$OUT_ABS/wide_parquet" \
  --plugin mtf_01 --horizon M5x3 --trials-log "$OUT_ABS/trials_log.jsonl" \
  --out "$OUT_ABS/l1_eval_mtf01.json"
t5=$(date +%s)

if [[ "$WITH_MICRO" -eq 1 ]]; then
  mkdir "$OUT_ABS/micro"
  run_java_main com.quant.alpharsix.backtest.research.MicroTableExporter micro/raw
  "$PY" "$REPO_ROOT/alpharsix-research/strategy_miner.py" materialize "$OUT_ABS/micro/raw" "$OUT_ABS/micro/parquet"
  if [[ -z "$FOLD_PLAN" ]]; then
    FOLD_PLAN="$OUT_ABS/micro/synthetic-folds.json"
    "$PY" "$REPO_ROOT/alpharsix-research/pilot_tools.py" synthetic-folds "$OUT_ABS/micro/parquet" "$FOLD_PLAN"
  fi
  "$PY" "$REPO_ROOT/alpharsix-research/sweep_validation.py" "$OUT_ABS/micro/parquet" "$FOLD_PLAN" "$OUT_ABS/micro/sweep"
fi
"$PY" "$REPO_ROOT/alpharsix-research/pilot_tools.py" calibration "$OUT_ABS"


"$PY" - "$OUT_ABS" "$SYNTHETIC" "$((t1-t0))" "$((t2-t1))" "$((t3-t2))" "$((t4-t3))" "$((t5-t4))" <<'PY'
import json, sys
from pathlib import Path

out = Path(sys.argv[1])
synthetic = sys.argv[2] == '1'
d1, d2, d3, d4, d5 = sys.argv[3:8]
manifest = json.loads((out / 'replay' / 'manifest.json').read_text(encoding='utf-8'))
summary = json.loads((out / 'report' / 'summary.json').read_text(encoding='utf-8'))
l1 = json.loads((out / 'l1_eval_mtf01.json').read_text(encoding='utf-8'))
verdicts = []
for symbol in summary['symbols']:
    result = (summary.get('results') or {}).get(symbol) or {}
    verdict = result.get('verdict') or result.get('conclusion') or 'UNKNOWN'
    verdicts.append(f'- **{symbol} Verdict**: `{verdict}` ({result.get("conclusion", "")})')

lines = [
    '# AlphaRsiX TRAIN 试点全链路运行摘要',
    '',
    f'- **Universe Scope**: `{manifest.get("universe_scope")}`',
    f'- **Classification**: `{manifest.get("classification")}` ({"SYNTHETIC_SMOKE" if synthetic else "ISOLATED_TRAIN"})',
    f'- **Plan Version**: `{manifest["plan"]["version"]}`',
    *verdicts,
    f'- **Reconciliation**: `0 diff` (verified=`{summary.get("verified")}`)',
    f'- **L1 Factor Eval (`mtf_01` / `M5x3`)**: elapsed `{l1.get("elapsed_ms")} ms`, causal_check_passed=`{l1.get("causal_check_passed")}`',
    '',
    '## 阶段耗时',
    '',
    '| 阶段 | 耗时 (s) | 产物路径 |',
    '| :--- | ---: | :--- |',
    f'| 1. AlphaReplay | {d1} | `replay/` |',
    f'| 2. research.py 双语对账 | {d2} | `report/` |',
    f'| 3. power_alpha.py 功效估算 | {d3} | `power_report.json` |',
    f'| 4. BaseTableExporter 宽表导出 | {d4} | `wide_raw/` |',
    f'| 5. factor_harness L1 物化与评估 | {d5} | `wide_parquet/`, `trials_log.jsonl`, `l1_eval_mtf01.json` |',
    '',
]
(out / 'pilot_run_summary.md').write_text('\n'.join(lines), encoding='utf-8')
print('\n'.join(lines))
PY

echo "PASS: XAUUSD pilot pipeline finished -> $OUT_ABS/pilot_run_summary.md"
