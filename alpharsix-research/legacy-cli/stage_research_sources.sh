#!/usr/bin/env bash
# Compatibility entry point. New commands should use alpharsix-research/.
set -euo pipefail
dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
exec bash "$dir/../stage_research_sources.sh" "$@"
