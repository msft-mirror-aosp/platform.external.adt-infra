#!/bin/bash
# Runs ResizableDisplayTest locally against an already-running Resizable (Experimental) AVD on
# gLinux or macOS. Without a relaunch only the mode change, fold/unfold and runtime snapshot
# save/load tests run (warmBootRelaunchRestoresDisplayMode is skipped).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../../../../.." && pwd)"

case "$(uname -s)" in
  Linux*)  BAZEL="${REPO_ROOT}/prebuilts/bazel/linux-x86_64/bazel" ;;
  Darwin*) BAZEL="${REPO_ROOT}/prebuilts/bazel/darwin-x86_64/bazel" ;;
  *)       echo "Unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac

cd "${REPO_ROOT}"
exec "${BAZEL}" test \
  --config=remote \
  --nocache_test_results \
  --config=sponge \
  @goldfish_test//ets/resizable:external_resizable \
  "$@"
