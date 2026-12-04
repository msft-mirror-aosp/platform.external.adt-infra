#!/bin/bash
# Runs the resizable display ETS sequence (@goldfish_test//ets/resizable:resizable) locally on
# gLinux or macOS: boots a Resizable (Experimental) AVD, runs ResizableDisplayTest (mode changes,
# fold/unfold, runtime snapshot save/load), shuts down in DESKTOP mode and verifies the warm boot
# restores it.
#
# Pick the API level with API=<34|35|36|37> (default: all four, one after the other), e.g.:
#   API=36 ./third_party/adt-infra/goldfish_test/ets/resizable/run_local.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../../../../.." && pwd)"

case "$(uname -s)" in
  Linux*)
    BAZEL="${REPO_ROOT}/prebuilts/bazel/linux-x86_64/bazel"
    BUILD_CONFIG="--config=remote"
    ;;
  Darwin*)
    BAZEL="${REPO_ROOT}/prebuilts/bazel/darwin-x86_64/bazel"
    BUILD_CONFIG="--config=rcache"
    ;;
  *)
    echo "Unsupported OS for run_local.sh: $(uname -s)." >&2
    exit 1
    ;;
esac

if [[ -n "${API:-}" ]]; then
  TARGETS=("@goldfish_test//ets/resizable:resizable_api_${API}")
else
  TARGETS=("@goldfish_test//ets/resizable:resizable_api_34_to_37")
fi

cd "${REPO_ROOT}"
exec "${BAZEL}" test \
  "${BUILD_CONFIG}" \
  --strategy=TestRunner=local \
  --nocache_test_results \
  --config=sponge \
  "${TARGETS[@]}" \
  "$@"
