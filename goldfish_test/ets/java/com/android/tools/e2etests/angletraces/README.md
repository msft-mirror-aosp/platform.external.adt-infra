# ANGLE Trace ETS Tests

This directory contains the end-to-end host test ([`AngleTracesTest.kt`](AngleTracesTest.kt)) that
replays [ANGLE restricted traces](https://chromium.googlesource.com/angle/angle/+/HEAD/src/tests/restricted_traces/README.md)
on the Android Emulator and compares a screenshot of each trace with a golden image to detect
rendering errors in the emulator's graphics stack.

> [!NOTE]
> Restricted trace binaries and golden images are not checked into this repository and are supplied
> externally via the `angle_traces_dir` test option (`@angle_traces` in Bazel).

## Testing Process

1. **Setup**: Once per test class run, `AngleTracesTest` installs
   `prebuilts/angle_trace_tests-debug.apk` (the ANGLE `angle_trace_tests` suite with ANGLE and the
   trace libraries bundled), grants its permissions, and pushes `trace_list.json` and the test
   expectations to `/sdcard/chromium_tests_root` on the device.

2. **Replay**: Each trace in `prebuilts/trace_list.json` is an individual JUnit `@Test` method so
   Tradefed retries only failed traces. For each trace, it pushes the trace data (`<trace>.json`,
   `<trace>.angledata.gz`) and runs `TraceTest.<trace>` through `am instrument` with
   `--use-angle=vulkan --offscreen --max-steps-performed 1 --screenshot-frame 1`. A single frame is
   replayed into an offscreen framebuffer of the trace's own surface size, so the screenshot doesn't
   depend on the emulator display size and has no animation.

3. **Comparison**: [`FuzzyImageComparator`](../../../../../../../testlib/java/com/android/tools/testlib/image/FuzzyImageComparator.kt)
   compares the screenshot with `golden/angle_vulkan_<trace>.png`. It tolerates the differences
   expected between GPU drivers and driver versions, but not missing, extra or miscolored content:
   - A pixel matches if no channel differs by more than 16 (of 255), or if its color is found
     within 1 pixel in the golden image and the golden color is found within 1 pixel in the
     screenshot (anti-aliased edges moved by a pixel).
   - The screenshot fails if more than 1% of all pixels, or more than 25% of the pixels of any
     32x32 block (e.g. a missing sprite), differ.

4. **Results**: For each trace `@Test` method, the test attaches the `am instrument` command and
   output (`<trace>_instrumentation`), the replay output (`<trace>_stdout`), and the screenshot
   (`<trace>_actual`) to the Tradefed results. For screenshots with differing pixels it also
   attaches a diff image (`<trace>_diff`, the golden image dimmed to gray with the differing pixels
   in red), and for mismatches the golden image (`<trace>_golden`). At class teardown, it logs a
   summary table across all executed traces and uninstalls the APK.

## Running the Test

`AngleTracesTest` runs in presubmits (`@goldfish_test//ets:presubmit`), with `ets_plan`
passing the extracted `@angle_traces` directory via `angle_traces_dir` on Linux. To run only
`AngleTracesTest` against a running emulator instance:

```bash
bazel test --test_output=streamed @goldfish_test//ets/java/com/android/tools/e2etests/angletraces:external_angle_traces
```

To run with a booted emulator via ETS:

```bash
bazel test --test_output=streamed @goldfish_test//ets/java/com/android/tools/e2etests/angletraces:angle_traces
```

Options are passed with `--module-arg,AngleTracesTest:set-option:<name>:<value>` in
`--tradefed_args` (repeating `--include-filter,AngleTracesTest` since `--tradefed_args` overrides
the target defaults):

```bash
bazel test --test_output=streamed --test_arg=--tradefed_args="--include-filter,AngleTracesTest,--module-arg,AngleTracesTest:set-option:traces:<trace>" @goldfish_test//ets/java/com/android/tools/e2etests/angletraces:external_angle_traces
```

| Option                               | Default | Description                                                |
| ------------------------------------ | ------- | ---------------------------------------------------------- |
| `traces`                             | All     | Traces to run, repeated or comma separated                 |
| `pixel_delta_threshold`              | 16      | Largest difference (0-255) of any channel of a matching pixel |
| `neighborhood_radius`                | 1       | Distance in pixels to search for a matching pixel          |
| `max_different_pixels_percent`       | 1.0     | Largest percentage of differing pixels                     |
| `block_size`                         | 32      | Size of the blocks checked for localized differences       |
| `max_block_different_pixels_percent` | 25.0    | Largest percentage of differing pixels in any block        |
| `trace_timeout`                      | 300     | Timeout in seconds for replaying one trace                 |
| `screenshot_output_dir`              |         | Host directory to also save the screenshots to             |
| `angle_traces_dir`                   |         | Directory containing `prebuilts/` and `golden/`            |

To run the unit tests of the comparator:

```bash
bazel test @goldfish_test//testlib/javatests/com/android/tools/testlib/image:fuzzy_image_comparator_test
```

## Generating Prebuilts and Golden Images

See [`scripts/README.md`](scripts/README.md) for helper scripts that automate building ANGLE,
capturing golden screenshots, and regenerating `angle_traces.zip` for `@angle_traces`.

`angle_traces_dir` expects `prebuilts/` and `golden/` subdirectories structured as follows:

1. Check out ANGLE with the desired traces enabled in `.gclient` `custom_vars`
   (`"checkout_angle_restricted_trace_<trace>": True`), and build `angle_trace_tests` for both
   `x64` (`x86_64`) and `arm64` (`arm64-v8a`) with GN args:

   ```gn
   target_os = "android"
   target_cpu = "x64"  # and "arm64"
   is_component_build = false
   is_debug = false
   angle_assert_always_on = true
   angle_debug_layers_enabled = false
   angle_enable_vulkan = true
   angle_enable_vulkan_validation_layers = false
   angle_enable_vulkan_api_dump_layer = false
   build_angle_trace_perf_tests = true
   angle_restricted_traces = ["<trace> <version>", ...]
   ```

2. Populate `<angle_traces_dir>/prebuilts/`:
   - Multi-ABI (`x86_64` + `arm64-v8a`) `angle_trace_tests-debug.apk` -> `prebuilts/angle_trace_tests-debug.apk`
   - `out/<config>/gen/trace_list.json` -> `prebuilts/trace_list.json`
   - `src/tests/perf_tests/angle_trace_tests_expectations.txt` -> `prebuilts/angle_trace_tests_expectations.txt`
   - `src/tests/restricted_traces/<trace>/<trace>.json` and `<trace>.angledata.gz` -> `prebuilts/restricted_traces/<trace>/`

3. Capture reference screenshots against a known-good software renderer (e.g. `-gpu lavapipe`)
   using `screenshot_output_dir`, verify them visually, and place `angle_vulkan_<trace>.png` under
   `<angle_traces_dir>/golden/`.
