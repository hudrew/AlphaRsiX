#!/usr/bin/env bash
# Explicit dispatch: requesting L1 never starts Docker verification.
set -euo pipefail
dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
case "${1:-}" in
  l1|l2|l3) level=$1; shift; exec bash "$dir/_internal/verify_${level}.sh" "$@" ;;
  -h|--help) echo "Usage: bash alpharsix-research/tools/verify.sh {l1|l2|l3}" ;;
  *) echo "Usage: bash alpharsix-research/tools/verify.sh {l1|l2|l3}" >&2; exit 2 ;;
esac
