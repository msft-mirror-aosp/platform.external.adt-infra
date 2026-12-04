# Regenerating `angle_traces.zip`

Helper scripts to build [ANGLE restricted traces](https://chromium.googlesource.com/angle/angle/+/HEAD/src/tests/restricted_traces/README.md)
and package `angle_traces.zip` for the `@angle_traces` GCS archive used by
[`AngleTracesTest`](../README.md).

> [!IMPORTANT]
> Use a scratch directory **outside** the `qemu-next` source tree (`WORK_DIR`): the ANGLE checkout
> is ~20 GB and the restricted trace assets contain third-party IP that must not be checked into
> git.

## Prerequisites

- Chromium [`depot_tools`](https://commondatastorage.googleapis.com/chrome-infra-docs/flat/depot_tools/docs/html/depot_tools_tutorial.html#_setting_up)
  on `PATH` (or passed via `--depot-tools` / `$DEPOT_TOOLS`), with CIPD access to ANGLE restricted
  traces (`cipd auth-login`).
- `gcloud auth login` to upload the generated archive to `gs://emu-next-bazel`.

## Workflow

Run from the root of the `qemu-next` checkout:

1. Build ANGLE `angle_trace_tests` and populate `$WORK_DIR/prebuilts/`:

   ```bash
   WORK_DIR=$HOME/angle_traces_work
   SCRIPTS=$PWD/third_party/adt-infra/goldfish_test/ets/java/com/android/tools/e2etests/angletraces/scripts

   "$SCRIPTS/prepare.py" --work-dir "$WORK_DIR"
   # Or with a custom trace list:
   "$SCRIPTS/prepare.py" --work-dir "$WORK_DIR" --traces among_us badland
   ```

2. Capture golden screenshots into `$WORK_DIR/golden/` by running `AngleTracesTest` on the
   reference software renderer (`-gpu lavapipe`), then visually inspect the PNGs in
   `$WORK_DIR/golden/`:

   ```bash
   bazel test --strategy=TestRunner=local --test_output=streamed \
     --test_arg=--angle_traces_dir="$WORK_DIR" \
     --test_arg=--emulator_args=-gpu,lavapipe \
     --test_arg=--skip_snapshot_relaunch \
     --test_arg=--tradefed_args="--include-filter,AngleTracesTest,--module-arg,AngleTracesTest:set-option:screenshot_output_dir:$WORK_DIR/golden" \
     @goldfish_test//ets/java/com/android/tools/e2etests/angletraces:angle_traces
   ```

   *(If an emulator with `-gpu lavapipe` is already running, you can run `:external_angle_traces`
   instead and omit `--emulator_args` / `--skip_snapshot_relaunch`.)*

3. Validate `$WORK_DIR/prebuilts/` + `$WORK_DIR/golden/` and create `$WORK_DIR/angle_traces.zip`:

   ```bash
   "$SCRIPTS/package.py" --work-dir "$WORK_DIR"
   ```

4. Upload `angle_traces.zip` to GCS using the `gcloud storage cp` command printed by `package.py`,
   update the `angle_traces` `gcs_archive` (`url` and `sha256`) in
   `build/bazel/registry/modules/goldfish_test/<version>/MODULE.bazel`, and verify the ETS target:

   ```bash
   bazel test --test_output=streamed @goldfish_test//ets/java/com/android/tools/e2etests/angletraces:angle_traces
   ```

## Script Options

- `prepare.py`, `package.py`: `--work-dir <dir>` (default: `$ANGLE_TRACES_WORK_DIR` or `$PWD`).
- `prepare.py`: `--traces <trace>...`, `--target-cpu <cpu>...` (default: `x64 arm64`),
  `--angle-revision <rev>`, `--depot-tools <dir>`, `--sync` (force `gclient sync`), `--skip-build`
  (re-copy existing build outputs).
- `package.py`: `-o` / `--output <zip_path>` (default: `<work-dir>/angle_traces.zip`).
