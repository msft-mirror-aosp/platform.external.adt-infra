# Regenerating `memtest_vulkan.zip`

[`prepare.py`](prepare.py) clones [`GpuZelenograd/memtest_vulkan`](https://github.com/GpuZelenograd/memtest_vulkan),
applies [`android.patch`](android.patch), cross-compiles `arm64-v8a` and `x86_64` Android binaries
(with 16 KiB ELF page alignment), and packages `memtest_vulkan.zip` for the `@memtest_vulkan` GCS
archive under `gs://emu-next-bazel/apps/memtest_vulkan/`.

> [!IMPORTANT]
> Run with `--work-dir` pointing **outside** the `emu-main-next` checkout so build artifacts are
> never written into the source tree.

## Prerequisites

- Rust toolchain (`cargo` / `rustup` >= 1.89); `prepare.py` automatically installs the
  `aarch64-linux-android` and `x86_64-linux-android` targets via `rustup` if missing.
- Android NDK (r25+ with API 29 LLVM clang linkers) via `--ndk-dir`, `$ANDROID_NDK_HOME`, or
  `$ANDROID_HOME/ndk/<version>`.
- `gcloud auth login` to upload the generated archive to `gs://emu-next-bazel`.

## Workflow

From the root of the `emu-main-next` checkout:

1. Build `arm64-v8a` and `x86_64` binaries and package `$WORK_DIR/memtest_vulkan.zip`:

   ```bash
   WORK_DIR=$HOME/memtest_vulkan_work
   SCRIPTS=$PWD/third_party/adt-infra/goldfish_test/ets/java/com/android/tools/e2etests/memtestvulkan/scripts

   "$SCRIPTS/prepare.py" --work-dir "$WORK_DIR"
   ```

2. Upload `memtest_vulkan.zip` to GCS using the `gcloud storage cp` command printed by `prepare.py`,
   update the `memtest_vulkan` `gcs_archive` (`url` and `sha256`) in
   `build/bazel/registry/modules/goldfish_test/<version>/MODULE.bazel`, and verify the ETS target:

   ```bash
   bazel test --test_output=streamed @goldfish_test//ets/java/com/android/tools/e2etests/memtestvulkan:external_memtest_vulkan
   ```

## What `android.patch` Changes

- **`src/ram.rs`**: Enables `/proc/meminfo` (`MemAvailable`) RAM budget detection on
  `target_os = "android"` in addition to Linux.
- **`src/main.rs`**:
  - Always consults `ram::budget()` on Android devices/emulators regardless of reported
    `VkPhysicalDeviceType`.
  - Caps per-window buffer size to `maxStorageBufferRange` (aligned to `TEST_WINDOW_SIZE_GRANULARITY`)
    for drivers such as Lavapipe/Gfxstream whose `maxStorageBufferRange` is smaller than the desktop
    default window size.
  - Retries with a smaller memory allocation when the worker subprocess is terminated by signal
    (e.g. Android OOM / `lmkd` `SIGKILL`) instead of aborting immediately.
