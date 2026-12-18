#!/usr/bin/env bash
# Compatibility path; prefer alpharsix-research/tools/.
set -euo pipefail
dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
exec bash "$dir/tools/_internal/stage_research_sources.sh" "$@"
