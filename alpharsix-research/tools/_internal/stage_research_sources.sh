#!/usr/bin/env bash
# Freeze only repository-owned research code and curated synthetic test fixtures.
set -euo pipefail
repo=$(cd "$(dirname "$(realpath "$0")")/../../.." && pwd)
if [[ $# -ne 1 || ! -d "$1" || -L "$1" ]]; then
  echo "Usage: bash alpharsix-research/tools/_internal/stage_research_sources.sh EXISTING_STAGE_DIR" >&2
  exit 2
fi
stage=$(realpath "$1")
r=$repo/alpharsix-research
if [[ -e "$stage/alpharsix-research" || -L "$stage/alpharsix-research" ||
      -e "$stage/alpharsix" || -L "$stage/alpharsix" ]]; then
  echo 'Research stage already exists; refusing to overwrite it.' >&2
  exit 2
fi

unsafe() {
  printf 'Unsafe or missing research stage input: %s\n' "${1#"$repo"/}" >&2
  exit 2
}

fixtures=$repo/alpharsix/test-fixtures/config
for directory in "$r" "$repo/alpharsix" "$repo/alpharsix/test-fixtures" "$fixtures"; do
  [[ ! -L "$directory" && -d "$directory" ]] || unsafe "$directory"
done

shopt -s nullglob dotglob
# Explicit staging inputs; never copy arbitrary files from the project root or tools directory.
tool_names=(tools/research_cli.py tools/verify.sh tools/run_xauusd_pilot.sh
  tools/_internal/check_sdk.sh tools/_internal/smoke.sh tools/_internal/stage_research_sources.sh
  tools/_internal/verify_l1.sh tools/_internal/verify_l2.sh tools/_internal/verify_l3.sh)
code=("$r"/{pyproject.toml,uv.lock,tests/integration/compose.check.yml,tests/integration/postgres/check_sealed_receipts.sql})
for directory in "$r/tools" "$r/tools/_internal"; do
  [[ ! -L "$directory" && -d "$directory" ]] || unsafe "$directory"
done
for name in "${tool_names[@]}"; do code+=("$r/$name"); done
configs=("$fixtures"/{xauusd-pilot,instruments,alpharsix-engine-default}.yaml)
for file in "${code[@]}" "${configs[@]}"; do
  [[ ! -L "$file" && -f "$file" ]] || unsafe "$file"
done

package_files=()
collect_package() {
  local dir=$1 entry
  [[ ! -L "$dir" && -d "$dir" ]] || unsafe "$dir"
  for entry in "$dir"/*; do
    [[ ! -L "$entry" ]] || unsafe "$entry"
    case ${entry##*/} in
      .*|__pycache__|fixtures|test-fixtures|raw|output) continue ;;
    esac
    if [[ -d "$entry" ]]; then
      collect_package "$entry"
    elif [[ "$entry" == *.py ||
            ( "$dir" == "$r/tests/integration"* && ( "$entry" == *.sql || "$entry" == *.java || "$entry" == */compose.check.yml ) ) ]]; then
      [[ -f "$entry" ]] || unsafe "$entry"
      package_files+=("$entry")
    fi
  done
}

package=$r/alpharsix_research
collect_package "$package"
collect_package "$r/tests"
[[ -f "$package/__init__.py" ]] || unsafe "$package/__init__.py"

# Validation precedes any writes; mkdir without -p rejects a concurrently created root.
mkdir "$stage/alpharsix-research" "$stage/alpharsix"
mkdir -p "$stage/alpharsix/test-fixtures/config"
for file in "${code[@]}"; do
  [[ "$file" != "$r/tests/"* ]] || continue  # Checked above; copied by the recursive pass.
  relative=${file#"$r"/}
  target="$stage/alpharsix-research/$relative"
  mkdir -p -- "${target%/*}"
  cp -- "$file" "$target"
done
cp -- "${configs[@]}" "$stage/alpharsix/test-fixtures/config/"
for file in "${package_files[@]}"; do
  relative=${file#"$r"/}
  mkdir -p -- "$stage/alpharsix-research/${relative%/*}"
  cp -- "$file" "$stage/alpharsix-research/$relative"
done
