#!/usr/bin/env bash
# Freeze only repository-owned research code and curated synthetic test fixtures.
set -euo pipefail
repo=$(cd "$(dirname "$(realpath "$0")")/.." && pwd)
if [[ $# -ne 1 || ! -d "$1" || -L "$1" ]]; then
  echo "Usage: bash alpharsix-research/stage_research_sources.sh EXISTING_STAGE_DIR" >&2
  exit 2
fi
stage=$(realpath "$1")
r=$repo/alpharsix-research
if [[ -e "$stage/alpharsix-research" || -L "$stage/alpharsix-research" ||
      -e "$stage/alpharsix" || -L "$stage/alpharsix" ]]; then
  echo 'Research stage already exists; refusing to overwrite it.' >&2
  exit 2
fi
mkdir -p "$stage/alpharsix-research" "$stage/alpharsix/test-fixtures/config"
cp "$r"/*.py "$r"/*.sh "$r"/{pyproject.toml,uv.lock,compose.check.yml,check_sealed_receipts.sql} "$stage/alpharsix-research/"
cp "$repo"/alpharsix/test-fixtures/config/{xauusd-pilot,instruments,alpharsix-engine-default}.yaml "$stage/alpharsix/test-fixtures/config/"
