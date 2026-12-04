#!/bin/bash
# Runs the resizable display ETS sequence (@goldfish_test//ets/resizable:resizable_api_<N>) on
# Linux RBE for API 34, 35, 36 and 37 (or a single level with API=<N>).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../../../../.." && pwd)"

case "$(uname -s)" in
  Linux*)  BAZEL="${REPO_ROOT}/prebuilts/bazel/linux-x86_64/bazel" ;;
  Darwin*) BAZEL="${REPO_ROOT}/prebuilts/bazel/darwin-x86_64/bazel" ;;
  *)       echo "Unsupported host OS: $(uname -s)" >&2; exit 1 ;;
esac

if [[ -n "${API:-}" ]]; then
  TARGETS=("@goldfish_test//ets/resizable:resizable_api_${API}")
else
  TARGETS=("@goldfish_test//ets/resizable:resizable_api_34_to_37")
fi

cd "${REPO_ROOT}"
exec "${BAZEL}" test \
  --config=remote \
  --nocache_test_results \
  --config=sponge \
  "${TARGETS[@]}" \
  "$@"
