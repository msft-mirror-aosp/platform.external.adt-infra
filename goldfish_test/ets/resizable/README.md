# Resizable Display E2E Tests (`//ets/resizable`)

End-to-end host tests for resizable AVDs (`hw.resizable.configs`) on **API 34, 35, 36 and 37**. API 34-36 boot on the legacy `goldfish_pipe` GPU path (`trampoline.force_version=10`, inherited from `//sequence:api_level.bzl`), API 37 on `virtio-gpu`. The AVD is the Android Studio "Resizable (Experimental)" device: display 0 has 4 modes and the `FOLDABLE` mode folds to a `1080x2092` outer display. `DESKTOP` only exists on API 37+: API 34-36 images (built against the classic emulator) only know `PHONE`/`FOLDABLE`/`TABLET`, the emulator drops the desktop config for them and `setDisplayMode(DESKTOP)` is rejected with `INVALID_ARGUMENT`.

| Mode | `DisplayModeValue` | Display 0 |
|------|--------------------|-----------|
| phone | `PHONE` (0) | 1080x2400 @420 |
| foldable | `FOLDABLE` (1) | 2208x1840 @420 (folded: 1080x2092) |
| tablet | `TABLET` (2) | 1920x1200 @240 |
| desktop | `DESKTOP` (3) | 1920x1080 @160 (API 37+ only) |

- **[`ResizableDisplayTest.kt`](ResizableDisplayTest.kt)** (`ets_host_test`): Tradefed host test driving `EmulatorController.setDisplayMode` / `getDisplayMode` over gRPC. For every mode it verifies that the host (`getScreenshot` width/height/`displayMode`, `getDisplayConfigurations` display 0) and the guest (`wm size`) agree on the display size, and that host `PNG` / `RGBA8888` and guest screenshots are rendered (not black):
  1. **`modeChangesResizeDisplay`** (`cold_boot`): `PHONE` -> `FOLDABLE` -> `TABLET` -> `DESKTOP` (API 37+) -> `PHONE`; below API 37 it also checks `DESKTOP` is rejected.
  2. **`foldableModeFoldsToOuterDisplay`** (`cold_boot`): in `FOLDABLE` mode folds (`hinge_angle0 = 15°`) to the outer display, unfolds (`180°`), and switches to `PHONE` while folded (which must unfold and resize display 0).
  3. **`runtimeSnapshotRestoresDisplayMode`** (`cold_boot`): saves a named snapshot (`adb emu avd snapshot save`) in `TABLET` mode, switches to `PHONE`, loads it and verifies the emulator comes back in `TABLET` mode **without any `setDisplayMode` from the host** (and again for `FOLDABLE` saved -> `DESKTOP` (`TABLET` below API 37) -> loaded), then verifies mode changes still work after the load.
  4. **`warmBootRelaunchRestoresDisplayMode`** (`--snapshot_relaunch_rounds 1`): leaves the device in the last supported mode (`DESKTOP`, `TABLET` below API 37) in `cold_boot` so the shutdown saves `default_boot` in that mode; `load_1` checks the guest `boot_id` is unchanged (a warm boot), that the display configuration is that mode right away, and that mode changes keep working afterwards.
  5. **Artifacts**: per-step host (`PNG`, `RGBA8888`) and guest screenshots plus a full-test `.mp4` per test (`resizable_display_<phase>_<test>_video`).

## Running the Tests

### 1. Run on Linux RBE for API 34-37 (`run_rbe.sh`)
```bash
./third_party/adt-infra/goldfish_test/ets/resizable/run_rbe.sh          # all of 34, 35, 36, 37
API=36 ./third_party/adt-infra/goldfish_test/ets/resizable/run_rbe.sh   # a single API level
```

### 2. Run Full Sequence Locally (`run_local.sh`)
```bash
./third_party/adt-infra/goldfish_test/ets/resizable/run_local.sh
API=34 ./third_party/adt-infra/goldfish_test/ets/resizable/run_local.sh
```
The Bazel targets are `@goldfish_test//ets/resizable:resizable_api_{34,35,36,37}` (grouped in `:resizable_api_34_to_37`), `:resizable` for the default API level, and `:local_resizable` for a locally built emulator / system image (`@local//goldfish`, `@local//image`).

### 3. Run Against an Already-Running Resizable Emulator (`run_external.sh`)
```bash
./third_party/adt-infra/goldfish_test/ets/resizable/run_external.sh
```
Start the AVD with `-qt-hide-window` and `hw.resizable.configs` as above (e.g. Studio's "Resizable (Experimental)"). Without a relaunch, `warmBootRelaunchRestoresDisplayMode` is skipped.
