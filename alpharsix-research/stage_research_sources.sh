#!/usr/bin/env bash
# Compatibility entry point. New commands should use research-python/.
set -euo pipefail
dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
exec bash "$dir/../research-python/stage_research_sources.sh" "$@"
