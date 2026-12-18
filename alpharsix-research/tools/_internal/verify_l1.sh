#!/usr/bin/env bash
# L1 fast research verification loop (seconds): static contracts + Python pytest (single & multi-symbol).
set -euo pipefail
export TZ=UTC
export PATH="$HOME/.local/bin:$PATH"
export UV_PROJECT_ENVIRONMENT="${UV_PROJECT_ENVIRONMENT:-$HOME/.cache/alpharsix-research-venv}"
cd "$(dirname "$(realpath "$0")")/../../.."

python3 alpharsix-research/tests/contracts/check_contracts.py
if ! command -v uv >/dev/null 2>&1; then
  echo "ERROR: uv is required for L1 verification (install uv 0.8.22+ into ~/.local/bin)." >&2
  exit 1
fi
uv sync --project alpharsix-research --frozen --quiet
"$UV_PROJECT_ENVIRONMENT/bin/python" -m pytest -q -p no:cacheprovider alpharsix-research/tests
echo "PASS: L1 fast research verification complete"
