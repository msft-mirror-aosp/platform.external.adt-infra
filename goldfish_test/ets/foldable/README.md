# Foldable Display E2E Tests (`//ets/foldable`)

End-to-end host tests under `//ets/foldable` for embedded foldable emulator display rendering (`-qt-hide-window`) driven via the Android Device Hub UI (`android-device-hub`) with host-side screen recording (`ffmpeg`) enabled:
- **[`FoldableDisplayTest.kt`](FoldableDisplayTest.kt)** (`ets_host_test`, extends `UiTestBase`): Tradefed host test that launches `android-device-hub` inside `Xvfb`, records a full-session `.mp4` screen recording (`foldable_display_video_*.mp4`, `LogDataType.MP4`), drives the `Fold/Unfold` toolbar menu via Chrome DevTools Protocol (CDP), and verifies display rendering across:
  1. **Unfolded inner display (`Open`, `hinge_angle0 = 180°`)**: Verifies unfolded display dimensions and non-black Android Device Hub `<canvas>`/`<video>`, host gRPC (`PNG`, `RGBA8888`), and guest screenshots.
  2. **Folded outer display (`Closed`, `hinge_angle0 = 0°`), folded touch, & snapshot save**: Selects `Closed` in the Android Device Hub `Fold/Unfold` menu, verifies outer-display rendering (`1080x2364`, `b/571840024`) and folded touch delivery through the Device Hub UI, and saves a runtime snapshot (`HypervisorService.CreateSnapshot`).
  3. **`Half-Open` (`90°`), `Open` (`180°`), and folded snapshot restore**: Drives `Half-Open` and `Open` from the Android Device Hub `Fold/Unfold` toolbar menu, then restores and deletes the folded snapshot (`HypervisorService.RestoreSnapshot` / `DeleteSnapshot`) and verifies outer-display recovery.
  4. **Screen off (`KEYCODE_SLEEP`) and screen on (`KEYCODE_WAKEUP`) while folded (`Closed`, `0°`)**: Verifies that turning the screen off while folded turns the host gRPC `PNG` and `RGBA8888` screenshots completely black across the entire frame with intact opaque alpha (`255`), and that waking the device back up while folded restores non-black rendering on the outer display.
  5. **Unfold (`Open`, `180°`) after folded power cycle**: Selects `Open` in the Android Device Hub `Fold/Unfold` menu and verifies the inner display renders cleanly after unfolding.
  6. **Full-test screen recording & screenshot artifacts**: Records the Android Device Hub UI session to `foldable_display_video_*.mp4` (`LogDataType.MP4`) across all fold/unfold/sleep/wakeup transitions in addition to per-step Device Hub window/canvas, host (`PNG`, `RGBA8888`), and guest screenshot attachments.

## Running the Tests

### 1. Run on Linux RBE (`run_rbe.sh`)
```bash
./third_party/adt-infra/goldfish_test/ets/foldable/run_rbe.sh
```

### 2. Run Full Sequence Locally (`run_local.sh` / `run_local.bat`)
- **gLinux / macOS**:
  ```bash
  ./third_party/adt-infra/goldfish_test/ets/foldable/run_local.sh
  ```
- **Windows (`cmd.exe` / PowerShell)**:
  ```cmd
  third_party\adt-infra\goldfish_test\ets\foldable\run_local.bat
  ```

### 3. Run Against an Already-Running Foldable Emulator (`run_external.sh` / `run_external.bat`)
- **gLinux / macOS / Windows (Git Bash)**:
  ```bash
  ./third_party/adt-infra/goldfish_test/ets/foldable/run_external.sh
  ```
- **Windows (`cmd.exe` / PowerShell)**:
  ```cmd
  third_party\adt-infra\goldfish_test\ets\foldable\run_external.bat
  ```
