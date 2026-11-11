# `memtest_vulkan` ETS Test

This directory contains the end-to-end host test ([`MemtestVulkanTest.kt`](MemtestVulkanTest.kt))
that runs [`GpuZelenograd/memtest_vulkan`](https://github.com/GpuZelenograd/memtest_vulkan) on the
Android Emulator for 60 seconds and verifies that it neither crashes nor reports any memory/GPU
compute errors.

> [!NOTE]
> Prebuilt Android binaries (`arm64-v8a` and `x86_64`) are stored in GCS under
> `gs://emu-next-bazel/apps/memtest_vulkan/` and supplied via the `memtest_vulkan_dir` test option
> (`@memtest_vulkan` in Bazel). This test is excluded from presubmit plans initially.

## Testing Process

1. **Setup**: `MemtestVulkanTest` checks `apiLevel >= 31`, detects the device's primary supported
   ABI (`x86_64` or `arm64-v8a`), pushes `<memtest_vulkan_dir>/<abi>/memtest_vulkan` to
   `/data/local/tmp/memtest_vulkan/memtest_vulkan`, and clears `logcat`.
2. **Execution**: Runs `timeout -s INT -k 10 <duration_seconds> ./memtest_vulkan` (60 seconds by
   default). When `timeout` sends `SIGINT` at 60 seconds, `memtest_vulkan` stops its compute loop
   and prints its final status summary.
3. **Verification**: Attaches process output (`memtest_vulkan_output`) and log file
   (`memtest_vulkan_log`) to Tradefed test logs, checks `logcat` crash buffers for native
   tombstones, ensures no error markers appear in the output, verifies `memtest_vulkan` ran for the
   full duration without premature exit, and checks for `"NO ERRORS"` and
   `"memtest_vulkan: no any errors, testing PASSed."`.

## Running the Test

Against an already running emulator instance (for example, an AVD launched locally):

```bash
bazel test --test_output=streamed @goldfish_test//ets/java/com/android/tools/e2etests/memtestvulkan:external_memtest_vulkan
```

With an emulator booted by ETS (pass `--test_arg=--skip_snapshot_relaunch` to run a single cold-boot
pass):

```bash
bazel test --test_output=streamed --test_arg=--skip_snapshot_relaunch @goldfish_test//ets/java/com/android/tools/e2etests/memtestvulkan:memtest_vulkan
```

| Option               | Default | Description                                                  |
| -------------------- | ------- | ------------------------------------------------------------ |
| `duration_seconds`   | `60`    | Duration in seconds to run `memtest_vulkan`                  |
| `memtest_vulkan_dir` |         | Directory containing `<abi>/memtest_vulkan` prebuilt binaries |

## Regenerating Prebuilts

See [`scripts/README.md`](scripts/README.md) for instructions on using [`scripts/prepare.py`](scripts/prepare.py)
and [`scripts/android.patch`](scripts/android.patch) to rebuild `memtest_vulkan.zip` and upload it
to `gs://emu-next-bazel/apps/memtest_vulkan/`.
