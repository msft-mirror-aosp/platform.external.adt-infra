package com.android.tools.e2etests.resizable

import com.android.emulator.control.DisplayMode
import com.android.emulator.control.DisplayModeValue
import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PhysicalModelValue
import com.android.tools.e2etests.grpc.getHostGrpcChannel
import com.android.tools.testlib.emu.Discovery
import com.android.tools.testlib.emu.findEmulator
import com.android.tradefed.config.Option
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestLogData
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test
import com.google.protobuf.Empty
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert
import org.junit.Assume
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

private const val VIDEO_CANVAS_WIDTH = 1280
private const val VIDEO_CANVAS_HEIGHT = 1280
private const val UNFOLDED_ANGLE = 180f
private const val FOLDED_ANGLE = 15f
private const val ANGLE_TOLERANCE = 1.0f

/** One entry of `hw.resizable.configs` (`<name>-<id>-<width>-<height>-<dpi>`). */
data class ResizableMode(val mode: DisplayModeValue, val width: Int, val height: Int, val dpi: Int) {
  override fun toString() = "${mode.name}(${width}x${height}@$dpi)"
}

/**
 * End-to-end host test for resizable AVDs (`hw.resizable.configs`) on API 34 through 37.
 *
 * The AVD is the Studio "Resizable (Experimental)" device: display 0 has 4 modes (`PHONE`
 * 1080x2400, `FOLDABLE` 2208x1840, `TABLET` 1920x1200, `DESKTOP` 1920x1080) and the `FOLDABLE`
 * mode folds to a 1080x2092 outer display (`hw.displayRegion.0.1`). `DESKTOP` only exists on
 * API >= 37: older images (built against the classic emulator) only know the first 3 modes, the
 * emulator drops the desktop config for them and `setDisplayMode(DESKTOP)` is rejected. The tests
 * drive `EmulatorController.setDisplayMode` / `getDisplayMode` over gRPC and verify, for each
 * mode, the host (`getScreenshot`, `getDisplayConfigurations`) and the guest (`wm size`) agree on
 * the new display size and that the display actually renders:
 * 1. [modeChangesResizeDisplay]: cycles through all supported modes and back to `PHONE`.
 * 2. [foldableModeFoldsToOuterDisplay]: in `FOLDABLE` mode, folds to the outer display and unfolds.
 * 3. [runtimeSnapshotRestoresDisplayMode]: saves a named snapshot in `TABLET` mode, switches to
 *    `PHONE`, loads it and verifies the `TABLET` display configuration is restored (and the same
 *    for `FOLDABLE` saved -> `DESKTOP` (`TABLET` below API 37) -> loaded).
 * 4. [warmBootRelaunchRestoresDisplayMode]: across `--snapshot_relaunch_rounds`, leaves the device
 *    in the last supported mode (`DESKTOP`, `TABLET` below API 37) in `cold_boot` (the shutdown
 *    saves `default_boot`) and verifies in `load_1` that the warm-booted emulator is still in
 *    that mode before switching modes once more.
 */
@RunWith(DeviceJUnit4ClassRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ResizableDisplayTest : BaseHostJUnit4Test() {
  @get:Rule val mLogs = TestLogData()

  @Option(
    name = "snapshot_phase",
    description =
      "Phase of the snapshot sequence: cold_boot, or load_<N> after the emulator was shut down " +
        "(saving its snapshot) and relaunched.",
  )
  private var mSnapshotPhase: String = ""

  @Option(
    name = "display_dir",
    description = "Directory containing ffmpeg for recording a full-test MP4 video",
  )
  private var mDisplayDir: String = ""

  private val TAG: String = javaClass.simpleName
  private lateinit var discovery: Discovery
  private lateinit var avdDir: File
  private lateinit var channel: ManagedChannel
  private lateinit var controller: EmulatorControllerGrpc.EmulatorControllerBlockingStub
  private lateinit var modes: Map<DisplayModeValue, ResizableMode>
  private var apiLevel: Int = 0

  /** `DESKTOP` is only offered to API >= 37 images; older ones know PHONE/FOLDABLE/TABLET. */
  private val supportsDesktop: Boolean
    get() = apiLevel >= MIN_DESKTOP_API

  /** The modes the emulator exposes for this image, in `DisplayModeValue` order. */
  private val supportedModes: List<DisplayModeValue>
    get() =
      if (supportsDesktop) {
        listOf(DisplayModeValue.PHONE, DisplayModeValue.FOLDABLE, DisplayModeValue.TABLET, DisplayModeValue.DESKTOP)
      } else {
        listOf(DisplayModeValue.PHONE, DisplayModeValue.FOLDABLE, DisplayModeValue.TABLET)
      }

  /** The mode the warm boot test leaves the device in: the last supported one. */
  private val warmBootMode: DisplayModeValue
    get() = supportedModes.last()

  private var mFfmpeg: Process? = null
  private var mVideoFile: File? = null
  private var mFfmpegLog: File? = null
  private var mVideoEncoder: String? = null
  private var mVideoTag: String = ""
  @Volatile private var mVideoRunning: Boolean = false
  @Volatile private var mSnapshotInFlight: Boolean = false
  private var mVideoThread: Thread? = null

  private val phase: String
    get() = mSnapshotPhase.ifEmpty { COLD_BOOT }

  @Before
  fun setUp() {
    val found = findEmulator(device.serialNumber)
    Assert.assertNotNull("Could not find discovery file for emulator ${device.serialNumber}", found)
    discovery = found!!
    val avdDirPath = discovery.discoveryIni["avd.dir"]
    Assert.assertTrue("avd.dir is missing in discovery file", !avdDirPath.isNullOrEmpty())
    avdDir = File(avdDirPath!!)
    channel = getHostGrpcChannel(discovery)
    controller =
      EmulatorControllerGrpc.newBlockingStub(channel).withMaxInboundMessageSize(64 * 1024 * 1024)

    apiLevel = shell("getprop ro.build.version.sdk").trim().toIntOrNull() ?: 0
    Assume.assumeTrue("Resizable AVDs need API >= 34, got $apiLevel", apiLevel >= 34)
    modes = readResizableModes()
    Assume.assumeTrue("AVD has no hw.resizable.configs in config.ini", modes.isNotEmpty())
    for (m in listOf(DisplayModeValue.PHONE, DisplayModeValue.FOLDABLE, DisplayModeValue.TABLET, DisplayModeValue.DESKTOP)) {
      Assert.assertTrue("hw.resizable.configs is missing mode $m: $modes", modes.containsKey(m))
    }
    CLog.i("%s: [%s] API %d resizable modes: %s (supported: %s)", TAG, phase, apiLevel, modes.values, supportedModes)

    clearCrashLog()
    shell("settings put system fold_lock_behavior_setting stay_awake_on_fold_key")
    shell("settings put global window_animation_scale 0")
    shell("settings put global transition_animation_scale 0")
    shell("settings put global animator_duration_scale 0")
    shell("locksettings set-disabled true")
    wakeAndUnlock()
  }

  @After
  fun tearDown() {
    stopVideoRecording()
    runCatching { shell("svc power stayon false") }
    channel.shutdownNow()
    channel.awaitTermination(5, TimeUnit.SECONDS)
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  fun modeChangesResizeDisplay() {
    Assume.assumeTrue("Mode cycling runs in $COLD_BOOT", phase == COLD_BOOT)
    startVideoRecording("mode_change")
    ensureSettingsInForeground()

    val sequence = supportedModes + DisplayModeValue.PHONE
    try {
      sequence.forEachIndexed { idx, mode ->
        switchDisplayMode(mode)
        verifyDisplayMode("mode_change_${idx}_${mode.name.lowercase()}", mode)
      }
      if (!supportsDesktop) {
        assertDesktopModeRejected("mode_change")
      }
    } finally {
      restoreWarmBootModeIfArmed("mode_change")
    }
    assertNoCrash("com.android.settings")
  }

  @Test
  fun foldableModeFoldsToOuterDisplay() {
    Assume.assumeTrue("Fold/unfold runs in $COLD_BOOT", phase == COLD_BOOT)
    startVideoRecording("fold")
    ensureSettingsInForeground()
    try {
      switchDisplayMode(DisplayModeValue.FOLDABLE)
      verifyDisplayMode("fold_0_unfolded", DisplayModeValue.FOLDABLE)

      CLog.i("%s: Folding device to %.1f degrees...", TAG, FOLDED_ANGLE)
      setHingeAngle(FOLDED_ANGLE)
      waitForFoldedDisplay("fold_1_folded", folded = true)
      verifyRendered("fold_1_folded")

      CLog.i("%s: Unfolding device to %.1f degrees...", TAG, UNFOLDED_ANGLE)
      setHingeAngle(UNFOLDED_ANGLE)
      waitForFoldedDisplay("fold_2_unfolded", folded = false)
      verifyDisplayMode("fold_2_unfolded", DisplayModeValue.FOLDABLE)

      // Leaving FOLDABLE while folded must unfold the device and resize display 0.
      setHingeAngle(FOLDED_ANGLE)
      waitForFoldedDisplay("fold_3_folded", folded = true)
      switchDisplayMode(DisplayModeValue.PHONE)
      verifyDisplayMode("fold_4_phone_after_folded", DisplayModeValue.PHONE)
    } finally {
      runCatching { setHingeAngle(UNFOLDED_ANGLE) }
      restoreWarmBootModeIfArmed("fold")
    }
    assertNoCrash("com.android.settings")
  }

  @Test
  fun runtimeSnapshotRestoresDisplayMode() {
    Assume.assumeTrue("Runtime snapshot round-trip runs in $COLD_BOOT", phase == COLD_BOOT)
    Assume.assumeFalse("Snapshots are disabled on this emulator", snapshotsDisabled())
    startVideoRecording("runtime_snapshot")
    ensureSettingsInForeground()

    // Each round: save in `saved`, switch to `other`, load and expect `saved` back.
    val rounds =
      listOf(
        DisplayModeValue.TABLET to DisplayModeValue.PHONE,
        DisplayModeValue.FOLDABLE to (if (supportsDesktop) DisplayModeValue.DESKTOP else DisplayModeValue.TABLET),
      )
    try {
      rounds.forEachIndexed { idx, (saved, other) ->
        val tag = "runtime_${idx}_${saved.name.lowercase()}"
        switchDisplayMode(saved)
        verifyDisplayMode("${tag}_before_save", saved)
        assertEmuSnapshotOk("save", emuSnapshot("save", RUNTIME_SNAPSHOT))

        switchDisplayMode(other)
        verifyDisplayMode("${tag}_before_load_${other.name.lowercase()}", other)

        assertEmuSnapshotOk("load", emuSnapshot("load", RUNTIME_SNAPSHOT))
        // The loaded snapshot must come back in the mode it was saved in, without any
        // setDisplayMode from the host, and keep reporting it consistently.
        verifyDisplayMode("${tag}_after_load", saved, settleFirst = true)
        assertConsecutiveScreenshots("${tag}_after_load", modes.getValue(saved))

        // The restored emulator can still change modes afterwards.
        switchDisplayMode(other)
        verifyDisplayMode("${tag}_after_load_switch_${other.name.lowercase()}", other)
      }
    } finally {
      runCatching { emuSnapshot("del", RUNTIME_SNAPSHOT) }
      restoreWarmBootModeIfArmed("runtime")
    }
    assertNoCrash("com.android.settings")
  }

  /**
   * Tradefed retries a failed test after the others ran, so a retried cold_boot test can run after
   * [warmBootRelaunchRestoresDisplayMode] left the device in [warmBootMode] for the shutdown
   * snapshot. If that already happened (the state file exists), put the device back.
   */
  private fun restoreWarmBootModeIfArmed(tag: String) {
    if (!avdDir.resolve(STATE_FILE).isFile) return
    runCatching {
      switchDisplayMode(warmBootMode)
      verifyDisplayMode("${tag}_restore_warm_boot_mode", warmBootMode)
    }
  }

  @Test
  fun warmBootRelaunchRestoresDisplayMode() {
    Assume.assumeTrue("Not in a snapshot relaunch sequence", mSnapshotPhase.isNotEmpty())
    val stateFile = avdDir.resolve(STATE_FILE)
    when (phase) {
      COLD_BOOT -> {
        Assume.assumeFalse("Snapshots are disabled on this emulator", snapshotsDisabled())
        // A state file left by an earlier run in a reused AVD directory would make load_1 compare
        // against a stale boot_id (and the other cold_boot tests restore a mode needlessly).
        stateFile.delete()
        startVideoRecording("warm_boot")
        ensureSettingsInForeground()
        // Leave the device in warmBootMode so the shutdown saves default_boot in that mode.
        switchDisplayMode(warmBootMode)
        verifyDisplayMode("cold_boot_${warmBootMode.name.lowercase()}", warmBootMode)

        val currentBootId = bootId()
        Assert.assertTrue("Guest boot_id must not be empty", currentBootId.isNotEmpty())
        stateFile.writeText("$currentBootId,${warmBootMode.number}")
        CLog.i("%s: [cold_boot] left in %s (boot_id=%s)", TAG, modes.getValue(warmBootMode), currentBootId)
      }
      else -> {
        startVideoRecording("warm_boot")
        Assert.assertTrue("Expected ${stateFile.path} from $COLD_BOOT", stateFile.isFile)
        val parts = stateFile.readText().trim().split(",")
        Assert.assertEquals("Invalid state file contents: ${stateFile.readText()}", 2, parts.size)
        val expectedBootId = parts[0]
        val savedMode = DisplayModeValue.forNumber(parts[1].toInt())
        Assert.assertNotNull("Invalid saved display mode ${parts[1]}", savedMode)

        Assert.assertEquals(
          "Emulator cold booted instead of warm booting from default_boot snapshot",
          expectedBootId,
          bootId(),
        )

        // No setDisplayMode here: the warm boot must restore the mode on its own.
        verifyDisplayMode("${phase}_restored", savedMode!!, settleFirst = true)
        assertConsecutiveScreenshots("${phase}_restored", modes.getValue(savedMode))

        // And mode changes keep working after the warm boot.
        ensureSettingsInForeground()
        val next = if (savedMode == DisplayModeValue.PHONE) DisplayModeValue.TABLET else DisplayModeValue.PHONE
        switchDisplayMode(next)
        verifyDisplayMode("${phase}_switch_${next.name.lowercase()}", next)
        switchDisplayMode(savedMode)
        verifyDisplayMode("${phase}_switch_back_${savedMode.name.lowercase()}", savedMode)
        assertNoCrash("com.android.settings")
      }
    }
  }

  // --- display mode helpers ---------------------------------------------------------------------

  /** Parses `hw.resizable.configs` from the AVD's config.ini. */
  private fun readResizableModes(): Map<DisplayModeValue, ResizableMode> {
    val configIni = avdDir.resolve("config.ini")
    if (!configIni.isFile) return emptyMap()
    val line =
      configIni.readLines().firstOrNull { it.trim().startsWith("hw.resizable.configs") } ?: return emptyMap()
    val value = line.substringAfter("=").trim()
    val re = Regex("""(\w+)-(\d+)-(\d+)-(\d+)-(\d+)""")
    return re.findAll(value)
      .mapNotNull { m ->
        val id = m.groupValues[2].toInt()
        val mode = DisplayModeValue.forNumber(id) ?: return@mapNotNull null
        mode to ResizableMode(mode, m.groupValues[3].toInt(), m.groupValues[4].toInt(), m.groupValues[5].toInt())
      }
      .toMap()
  }

  private fun getDisplayMode(): DisplayModeValue =
    controller.withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS).getDisplayMode(Empty.getDefaultInstance()).value

  private fun switchDisplayMode(mode: DisplayModeValue) {
    CLog.i("%s: setDisplayMode(%s) -> %s", TAG, mode, modes.getValue(mode))
    controller
      .withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS)
      .setDisplayMode(DisplayMode.newBuilder().setValue(mode).build())
    eventually("getDisplayMode == $mode", timeoutMs = 10_000) { getDisplayMode() == mode }
  }

  /**
   * Below API [MIN_DESKTOP_API] the emulator drops the desktop config: `setDisplayMode(DESKTOP)`
   * must fail with INVALID_ARGUMENT and leave the current mode alone.
   */
  private fun assertDesktopModeRejected(stage: String) {
    val before = getDisplayMode()
    val status =
      try {
        controller
          .withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS)
          .setDisplayMode(DisplayMode.newBuilder().setValue(DisplayModeValue.DESKTOP).build())
        null
      } catch (e: StatusRuntimeException) {
        e.status
      }
    Assert.assertNotNull("$stage: setDisplayMode(DESKTOP) must be rejected on API $apiLevel", status)
    Assert.assertEquals("$stage: setDisplayMode(DESKTOP) status", Status.Code.INVALID_ARGUMENT, status!!.code)
    Assert.assertEquals("$stage: mode after rejected DESKTOP", before, getDisplayMode())
    CLog.i("%s: [%s] setDisplayMode(DESKTOP) rejected as expected: %s", TAG, stage, status)
  }

  /**
   * Verifies the host and the guest agree that display 0 is in [mode]: `getDisplayMode`, host
   * screenshot dimensions and `displayMode`, `getDisplayConfigurations` for display 0, and the
   * guest's `wm size`. Also verifies the host and guest screenshots are rendered (not black).
   */
  private fun verifyDisplayMode(stage: String, mode: DisplayModeValue, settleFirst: Boolean = false) {
    val expected = modes.getValue(mode)
    if (settleFirst) {
      // After a snapshot load, give the restored guest a moment before polling.
      Thread.sleep(1_000)
    }
    Assert.assertEquals("$stage: getDisplayMode", mode, getDisplayMode())

    var consecutive = 0
    eventually("$stage: display 0 is ${expected}", timeoutMs = 30_000) {
      val (proto, _) = hostPngScreenshot("${stage}_poll", attach = false)
      val fmt = proto.format
      val ok =
        fmt.width == expected.width &&
          fmt.height == expected.height &&
          fmt.displayMode == mode &&
          fmt.foldedDisplay.width == 0 &&
          fmt.foldedDisplay.height == 0
      if (ok) consecutive++ else consecutive = 0
      consecutive >= 2
    }

    // Display 0 is re-activated asynchronously after an unfold, so poll rather than assert once.
    eventually("$stage: getDisplayConfigurations lists display 0 as ${expected.width}x${expected.height}", timeoutMs = 10_000) {
      val cfgs = controller.withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS).getDisplayConfigurations(Empty.getDefaultInstance())
      val d0 = cfgs.displaysList.firstOrNull { it.display == 0 }
      d0 != null && d0.width == expected.width && d0.height == expected.height
    }

    eventually("$stage: guest wm size == ${expected.width}x${expected.height}", timeoutMs = 20_000) {
      guestPhysicalSize() == (expected.width to expected.height)
    }
    // The window density follows the mode (`wm density`, sent over ADB like the classic emulator).
    eventually("$stage: guest wm density == ${expected.dpi}", timeoutMs = 20_000) {
      guestDensity() == expected.dpi
    }

    ensureSettingsInForeground()
    eventually("$stage: display rendered", timeoutMs = 20_000) {
      val (proto, img) = hostPngScreenshot("${stage}_render_poll", attach = false)
      proto.format.width == expected.width && imageLuma(img).looksRendered()
    }
    verifyRendered(stage, expected)
  }

  private fun verifyRendered(stage: String, expected: ResizableMode? = null) {
    val (pngProto, pngImg) = hostPngScreenshot("${stage}_host_png")
    if (expected != null) {
      Assert.assertEquals("$stage png width", expected.width, pngProto.format.width)
      Assert.assertEquals("$stage png height", expected.height, pngProto.format.height)
    }
    assertNotBlack("${stage}_host_png", pngImg)

    val (rgbaProto, rgbaImg) = hostRgbaScreenshot("${stage}_host_rgba")
    if (expected != null) {
      Assert.assertEquals("$stage rgba width", expected.width, rgbaProto.format.width)
      Assert.assertEquals("$stage rgba height", expected.height, rgbaProto.format.height)
    }
    assertNotBlack("${stage}_host_rgba", rgbaImg)

    assertNotBlack("${stage}_guest", deviceScreenshot("${stage}_guest"))
  }

  private fun assertConsecutiveScreenshots(label: String, expected: ResizableMode) {
    repeat(4) { idx ->
      val (shot, _) = hostPngScreenshot("${label}_shot_$idx", attach = idx == 0)
      val fmt = shot.format
      CLog.i("%s: [%s] screenshot #%d: %dx%d mode=%s", TAG, label, idx, fmt.width, fmt.height, fmt.displayMode)
      Assert.assertEquals("[$label] screenshot #$idx width (${fmt.width}x${fmt.height})", expected.width, fmt.width)
      Assert.assertEquals("[$label] screenshot #$idx height (${fmt.width}x${fmt.height})", expected.height, fmt.height)
      Assert.assertEquals("[$label] screenshot #$idx displayMode", expected.mode, fmt.displayMode)
      Thread.sleep(250)
    }
  }

  /** `wm size` -> `Physical size: WxH`; the override size (if any) is ignored. */
  private fun guestPhysicalSize(): Pair<Int, Int>? {
    val out = shell("wm size")
    val m = Regex("""Physical size:\s*(\d+)x(\d+)""").find(out) ?: return null
    return m.groupValues[1].toInt() to m.groupValues[2].toInt()
  }

  /** The effective window density: the override if `wm density` set one, else the physical one. */
  private fun guestDensity(): Int? {
    val out = shell("wm density")
    val override = Regex("""Override density:\s*(\d+)""").find(out)
    val physical = Regex("""Physical density:\s*(\d+)""").find(out)
    return (override ?: physical)?.groupValues?.get(1)?.toInt()
  }

  // --- foldable helpers -------------------------------------------------------------------------

  private fun setHingeAngle(degrees: Float) {
    controller
      .withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS)
      .setPhysicalModel(
        PhysicalModelValue.newBuilder()
          .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
          .setValue(ParameterValue.newBuilder().addData(degrees))
          .build()
      )
    eventually("hinge_angle0 == $degrees") {
      val resp =
        controller
          .withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS)
          .getPhysicalModel(
            PhysicalModelValue.newBuilder().setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0).build()
          )
      resp.value.dataCount >= 1 && abs(resp.value.getData(0) - degrees) <= ANGLE_TOLERANCE
    }
  }

  private fun waitForFoldedDisplay(stage: String, folded: Boolean) {
    val inner = modes.getValue(DisplayModeValue.FOLDABLE)
    var consecutive = 0
    eventually("$stage: ${if (folded) "folded outer" else "unfolded inner"} display", timeoutMs = 30_000) {
      val (proto, img) = hostPngScreenshot("${stage}_poll", attach = false)
      val fmt = proto.format
      val formatOk =
        if (folded) {
          fmt.foldedDisplay.width > 0 &&
            fmt.foldedDisplay.height > 0 &&
            fmt.width == fmt.foldedDisplay.width &&
            fmt.height == fmt.foldedDisplay.height &&
            fmt.width < inner.width
        } else {
          fmt.foldedDisplay.width == 0 && fmt.width == inner.width && fmt.height == inner.height
        }
      if (formatOk && imageLuma(img).looksRendered()) consecutive++
      else {
        consecutive = 0
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
      }
      consecutive >= 2
    }
  }

  // --- snapshot helpers -------------------------------------------------------------------------

  private fun emuSnapshot(vararg args: String): String {
    mSnapshotInFlight = true
    try {
      Thread.sleep(50)
      var lastOut: String? = null
      for (attempt in 1..3) {
        val out: String? = device.executeAdbCommand(ADB_TIMEOUT_MS, "emu", "avd", "snapshot", *args)
        if (out != null) {
          val trimmed = out.trim()
          lastOut = trimmed
          if (trimmed.lines().last().trim() == "OK" || trimmed.contains("-no-snapshot")) {
            return trimmed
          }
        }
        CLog.w("%s: adb emu avd snapshot %s attempt %d returned %s, retrying...", TAG, args.joinToString(" "), attempt, out)
        Thread.sleep(500)
      }
      Assert.assertNotNull("adb emu avd snapshot ${args.joinToString(" ")} produced no output", lastOut)
      return lastOut!!
    } finally {
      mSnapshotInFlight = false
    }
  }

  private fun assertEmuSnapshotOk(what: String, out: String) {
    Assert.assertTrue("$what failed: $out", out.lines().last().trim() == "OK" && !out.contains("KO:"))
  }

  private fun snapshotsDisabled(): Boolean {
    probedSnapshotsDisabled?.let {
      return it
    }
    val out = emuSnapshot("save", PROBE_SNAPSHOT)
    val disabled = out.contains("KO:") && out.contains("-no-snapshot")
    if (!disabled) {
      assertEmuSnapshotOk("save $PROBE_SNAPSHOT", out)
      assertEmuSnapshotOk("del $PROBE_SNAPSHOT", emuSnapshot("del", PROBE_SNAPSHOT))
    }
    probedSnapshotsDisabled = disabled
    return disabled
  }

  private fun bootId(): String {
    for (attempt in 1..30) {
      val id = shell("cat /proc/sys/kernel/random/boot_id").trim()
      if (id.isNotEmpty() && !id.contains("No such file", ignoreCase = true)) return id
      Thread.sleep(500)
    }
    return ""
  }

  // --- device & shell helpers -------------------------------------------------------------------

  private fun shell(cmd: String): String = device.executeShellCommand(cmd) ?: ""

  private fun wakeAndUnlock() {
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    shell("svc power stayon true")
  }

  private fun resumedActivity(): String =
    shell("dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'")

  private fun ensureSettingsInForeground() {
    wakeAndUnlock()
    if (!resumedActivity().contains("settings", ignoreCase = true)) {
      shell("am start -W -a android.settings.SETTINGS")
    }
    eventually("Settings in foreground", timeoutMs = 15_000) {
      val resumed = resumedActivity().contains("settings", ignoreCase = true)
      if (!resumed) {
        wakeAndUnlock()
        shell("am start -W -a android.settings.SETTINGS")
      }
      resumed
    }
  }

  private fun clearCrashLog() {
    shell("logcat -b crash -c")
  }

  private fun assertNoCrash(pkg: String) {
    val crashes = shell("logcat -b crash -d").lines().filter { it.contains(pkg) }
    Assert.assertTrue("$pkg crashed:\n${crashes.joinToString("\n")}", crashes.isEmpty())
  }

  private fun eventually(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    var lastError: Throwable? = null
    while (System.currentTimeMillis() < end) {
      val r = runCatching(cond)
      if (r.getOrDefault(false)) return
      lastError = r.exceptionOrNull()
      Thread.sleep(250)
    }
    runCatching { hostPngScreenshot("timeout_${what.replace(Regex("\\W+"), "_")}") }
    Assert.fail("Timed out after ${timeoutMs}ms waiting for: $what" + (lastError?.let { " (last error: $it)" } ?: ""))
  }

  // --- screenshots & image analysis -------------------------------------------------------------

  private fun screenshot(format: ImageFormat.ImgFormat): Image {
    val req = ImageFormat.newBuilder().setFormat(format).setDisplay(0).build()
    var lastError: StatusRuntimeException? = null
    var lastImg: Image? = null
    for (attempt in 1..40) {
      try {
        val img = controller.withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS).getScreenshot(req)
        lastImg = img
        if (img.format.width > 0 && img.format.height > 0 && !img.image.isEmpty) return img
      } catch (e: StatusRuntimeException) {
        lastError = e
        val code = e.status.code
        if (
          code != Status.Code.UNAVAILABLE &&
            code != Status.Code.FAILED_PRECONDITION &&
            code != Status.Code.DEADLINE_EXCEEDED &&
            code != Status.Code.INTERNAL &&
            code != Status.Code.UNKNOWN
        ) {
          throw e
        }
      }
      Thread.sleep(250)
    }
    if (lastError != null) throw lastError
    return lastImg!!
  }

  private fun hostPngScreenshot(tag: String, attach: Boolean = true): Pair<Image, BufferedImage> {
    val resp = screenshot(ImageFormat.ImgFormat.PNG)
    val bytes = resp.image.toByteArray()
    if (attach) attachPng(tag, bytes)
    return resp to decodePng(bytes, tag)
  }

  private fun hostRgbaScreenshot(tag: String, attach: Boolean = true): Pair<Image, BufferedImage> {
    val resp = screenshot(ImageFormat.ImgFormat.RGBA8888)
    val img = rgbaToBufferedImage(resp)
    if (attach) {
      val out = ByteArrayOutputStream()
      ImageIO.write(img, "PNG", out)
      attachPng(tag, out.toByteArray())
    }
    return resp to img
  }

  private fun deviceScreenshot(tag: String): BufferedImage {
    val bytes = device.getScreenshot().createInputStream().use { it.readBytes() }
    attachPng(tag, bytes)
    return decodePng(bytes, tag)
  }

  private fun attachPng(tag: String, png: ByteArray) {
    mLogs.addTestLog("${LOG_PREFIX}_${phase}_$tag", LogDataType.PNG, ByteArrayInputStreamSource(png))
  }

  private fun decodePng(png: ByteArray, what: String): BufferedImage {
    val image = ImageIO.read(ByteArrayInputStream(png))
    Assert.assertNotNull("Could not decode the $what screenshot", image)
    return image!!
  }

  private fun rgbaToBufferedImage(image: Image): BufferedImage {
    val w = image.format.width
    val h = image.format.height
    val raw = image.image
    Assert.assertEquals("RGBA8888 byte count mismatch for ${w}x${h}", 4 * w * h, raw.size())
    val buffered = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    var idx = 0
    for (y in 0 until h) {
      for (x in 0 until w) {
        val r = raw.byteAt(idx).toInt() and 0xff
        val g = raw.byteAt(idx + 1).toInt() and 0xff
        val b = raw.byteAt(idx + 2).toInt() and 0xff
        val a = raw.byteAt(idx + 3).toInt() and 0xff
        buffered.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
        idx += 4
      }
    }
    return buffered
  }

  data class Luma(val mean: Double, val stdDev: Double, val darkFraction: Double, val colors: Int) {
    /** Not black, not a single flat color, and with some color detail. */
    fun looksRendered(): Boolean = mean >= 20 && darkFraction <= 0.9 && stdDev >= 6 && colors >= 16
  }

  /**
   * Samples the whole image (every 4th pixel per axis): on low-density modes (TABLET at 240 dpi,
   * DESKTOP at 160) the Settings layout leaves the center of the screen plain white, so the
   * center alone is not enough to tell a rendered frame from a blank one.
   */
  private fun imageLuma(image: BufferedImage): Luma {
    var n = 0
    var sum = 0.0
    var sumSq = 0.0
    var dark = 0
    val colors = HashSet<Int>()
    for (y in 0 until image.height step 4) {
      for (x in 0 until image.width step 4) {
        val rgb = image.getRGB(x, y)
        val r = (rgb shr 16) and 0xff
        val g = (rgb shr 8) and 0xff
        val b = rgb and 0xff
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        n++
        sum += luma
        sumSq += luma * luma
        if (luma < 16) dark++
        colors.add(((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4))
      }
    }
    val mean = sum / n
    return Luma(mean, sqrt(maxOf(0.0, sumSq / n - mean * mean)), dark.toDouble() / n, colors.size)
  }

  private fun assertNotBlack(what: String, image: BufferedImage) {
    val luma = imageLuma(image)
    CLog.i(
      "%s: %s (%dx%d): mean luma %.1f, std dev %.1f, %.0f%% dark, %d colors",
      TAG,
      what,
      image.width,
      image.height,
      luma.mean,
      luma.stdDev,
      luma.darkFraction * 100,
      luma.colors,
    )
    Assert.assertTrue("$what is black or blank: $luma", luma.looksRendered())
  }

  // --- full-test MP4 video recording ------------------------------------------------------------

  private fun findFfmpegBinary(): File? {
    val osName = System.getProperty("os.name", "")
    val names =
      when {
        osName.contains("Win", ignoreCase = true) -> listOf("ffmpeg_win64.exe", "ffmpeg_win64", "ffmpeg.exe", "ffmpeg")
        osName.contains("Linux", ignoreCase = true) -> listOf("ffmpeg")
        else -> listOf("ffmpeg_mac64", "ffmpeg")
      }
    val candidates = mutableListOf<File>()
    if (mDisplayDir.isNotEmpty()) names.forEach { candidates.add(File(mDisplayDir, it)) }
    System.getenv("PATH")
      ?.split(File.pathSeparator)
      ?.filter { it.isNotEmpty() }
      ?.forEach { dir -> names.forEach { candidates.add(File(dir, it)) } }
    candidates.add(File("/usr/bin/ffmpeg"))
    return candidates.firstOrNull { it.isFile && it.canExecute() }
  }

  private fun videoEncoder(ffmpegPath: String): String {
    mVideoEncoder?.let { return it }
    val enc =
      runCatching {
          val proc = ProcessBuilder(ffmpegPath, "-hide_banner", "-encoders").redirectErrorStream(true).start()
          val out = proc.inputStream.bufferedReader().readText()
          proc.waitFor(5, TimeUnit.SECONDS)
          when {
            out.contains("libx264") -> "libx264"
            out.contains("libopenh264") -> "libopenh264"
            else -> "mpeg4"
          }
        }
        .getOrDefault("mpeg4")
    mVideoEncoder = enc
    return enc
  }

  /**
   * Records a full-test MP4 video by piping `getScreenshot` frames into ffmpeg, letterboxed onto a
   * fixed square canvas since the frame size changes with every display mode.
   */
  private fun startVideoRecording(testTag: String) {
    val ffmpegBin = findFfmpegBinary()
    if (ffmpegBin == null) {
      CLog.w("%s: ffmpeg binary not found (display_dir=%s), skipping video recording", TAG, mDisplayDir)
      return
    }
    mVideoTag = testTag
    val videoFile = Files.createTempFile("${LOG_PREFIX}_${phase}_${testTag}_video_", ".mp4").toFile()
    val logFile = Files.createTempFile("ffmpeg_log_${phase}_${testTag}_", ".txt").toFile()
    val encoder = videoEncoder(ffmpegBin.absolutePath)
    val cmd =
      mutableListOf(
        ffmpegBin.absolutePath,
        "-y",
        "-nostats",
        "-f",
        "image2pipe",
        "-framerate",
        "5",
        "-c:v",
        "png",
        "-i",
        "-",
        "-threads",
        "2",
        "-c:v",
        encoder,
      )
    if (encoder == "libx264") {
      cmd.addAll(listOf("-preset", "ultrafast", "-crf", "23", "-x264-params", "threads=2:lookahead_threads=1"))
    } else if (encoder == "mpeg4") {
      cmd.addAll(listOf("-q:v", "5"))
    }
    cmd.addAll(listOf("-pix_fmt", "yuv420p", "-movflags", "faststart", videoFile.absolutePath))
    CLog.i("%s: Starting video recording with command: %s", TAG, cmd.joinToString(" "))
    val proc = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(logFile).start()
    mFfmpeg = proc
    mVideoFile = videoFile
    mFfmpegLog = logFile
    mVideoRunning = true
    mVideoThread =
      Thread(
          {
            val out = proc.outputStream
            val fmt = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).setDisplay(0).build()
            while (mVideoRunning) {
              if (mSnapshotInFlight) {
                runCatching { Thread.sleep(100) }
                continue
              }
              val startMs = System.currentTimeMillis()
              runCatching {
                val proto =
                  EmulatorControllerGrpc.newBlockingStub(channel)
                    .withMaxInboundMessageSize(64 * 1024 * 1024)
                    .withDeadlineAfter(5, TimeUnit.SECONDS)
                    .getScreenshot(fmt)
                val rawBytes = proto.image.toByteArray()
                if (rawBytes.isNotEmpty()) {
                  val src = ImageIO.read(ByteArrayInputStream(rawBytes))
                  if (src != null) {
                    val canvas = BufferedImage(VIDEO_CANVAS_WIDTH, VIDEO_CANVAS_HEIGHT, BufferedImage.TYPE_INT_RGB)
                    val g = canvas.createGraphics()
                    g.color = Color(32, 32, 32)
                    g.fillRect(0, 0, VIDEO_CANVAS_WIDTH, VIDEO_CANVAS_HEIGHT)
                    val scale =
                      min(
                        (VIDEO_CANVAS_WIDTH - 40).toDouble() / src.width.coerceAtLeast(1),
                        (VIDEO_CANVAS_HEIGHT - 40).toDouble() / src.height.coerceAtLeast(1),
                      )
                    val drawW = (src.width * scale).toInt().coerceIn(1, VIDEO_CANVAS_WIDTH)
                    val drawH = (src.height * scale).toInt().coerceIn(1, VIDEO_CANVAS_HEIGHT)
                    g.drawImage(src, (VIDEO_CANVAS_WIDTH - drawW) / 2, (VIDEO_CANVAS_HEIGHT - drawH) / 2, drawW, drawH, null)
                    g.dispose()
                    val pngBuf = ByteArrayOutputStream()
                    ImageIO.write(canvas, "PNG", pngBuf)
                    out.write(pngBuf.toByteArray())
                    out.flush()
                  }
                }
              }
              val sleepMs = 200L - (System.currentTimeMillis() - startMs)
              if (sleepMs > 10L && mVideoRunning) runCatching { Thread.sleep(sleepMs) }
            }
          },
          "resizable-video-recorder",
        )
        .apply {
          isDaemon = true
          start()
        }
  }

  private fun stopVideoRecording() {
    mVideoRunning = false
    mVideoThread?.let { t -> runCatching { t.join(5_000) } }
    mVideoThread = null
    mFfmpeg?.let { proc ->
      runCatching { proc.outputStream.close() }
      runCatching { if (!proc.waitFor(15, TimeUnit.SECONDS)) proc.destroyForcibly() }
    }
    mFfmpeg = null
    val suffix = if (mVideoTag.isNotEmpty()) "_$mVideoTag" else ""
    mFfmpegLog?.let { f ->
      if (f.exists()) {
        mLogs.addTestLog("ffmpeg_log_${phase}$suffix", LogDataType.TEXT, ByteArrayInputStreamSource(f.readBytes()))
        f.delete()
      }
    }
    mFfmpegLog = null
    mVideoFile?.let { f ->
      if (f.exists() && f.length() > 0) {
        mLogs.addTestLog("${LOG_PREFIX}_${phase}${suffix}_video", LogDataType.MP4, ByteArrayInputStreamSource(f.readBytes()))
      }
      f.delete()
    }
    mVideoFile = null
    mVideoTag = ""
  }

  companion object {
    private const val LOG_PREFIX = "resizable_display"
    private const val COLD_BOOT = "cold_boot"
    private const val RUNTIME_SNAPSHOT = "ets_resizable_snap"
    private const val PROBE_SNAPSHOT = "ets_resizable_probe"
    private const val STATE_FILE = "ets_resizable_display_state.txt"
    private const val RPC_DEADLINE_SEC = 30L
    private const val ADB_TIMEOUT_MS = 300_000L
    /** First API level whose image supports the DESKTOP resizable mode. */
    private const val MIN_DESKTOP_API = 37

    @Volatile private var probedSnapshotsDisabled: Boolean? = null
  }
}
