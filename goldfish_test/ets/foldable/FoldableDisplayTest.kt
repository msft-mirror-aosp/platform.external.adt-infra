package com.android.tools.e2etests.foldable

import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.v2.CreateSnapshotRequest
import com.android.emulator.v2.DeleteSnapshotRequest
import com.android.emulator.v2.HypervisorServiceGrpc
import com.android.emulator.v2.RestoreSnapshotRequest
import com.android.tools.e2etests.grpc.getHostGrpcChannel
import com.android.tools.e2etests.ui.UiTestBase
import com.android.tools.testlib.emu.findEmulator
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.sqrt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val UNFOLDED_ANGLE = 180f
private const val HALF_OPEN_ANGLE = 90f
private const val FOLDED_ANGLE = 0f
private const val ANGLE_TOLERANCE = 1.0f
private const val FOLDED_WIDTH = 1080
private const val UNFOLDED_MIN_WIDTH = 1800
private const val FOLDED_SNAPSHOT_ID = "foldable_closed_snap"
private const val SNAPSHOT_DEADLINE_SEC = 180L

/**
 * End-to-end host test for foldable emulator display rendering driven via the Android Device Hub UI
 * with host-side screen recording (`foldable_display_video` `.mp4`) enabled.
 *
 * Verifies that the Android Device Hub display stream (`<canvas>` / `<video>`), host gRPC
 * screenshots (`PNG` and `RGBA8888`), touch input, and guest screenshots work properly across:
 * 1. Unfolded inner display (`Open`, `hinge_angle0 = 180°`).
 * 2. Folding to the outer display via the Android Device Hub `Fold/Unfold -> Closed` menu
 *    (`hinge_angle0 = 0°`), verifying outer-display rendering (`1080x2364`, b/571840024), folded
 *    touch delivery through the Device Hub UI, and snapshot save.
 * 3. Transitioning to `Half-Open` (`90°`) and `Open` (`180°`), then restoring the folded snapshot
 *    (or re-selecting `Closed` when snapshots are disabled) through the Android Device Hub UI.
 * 4. Display power off (`KEYCODE_SLEEP`) and power on (`KEYCODE_WAKEUP`) while folded (`Closed`),
 *    verifying that `PNG` and 4-byte `RGBA8888` screenshots turn completely black with opaque alpha
 *    (`255`) and recover cleanly when woken back up (b/571840024).
 * 5. Unfolding back to the inner display (`Open`, `180°`) via the Android Device Hub UI after the
 *    folded power cycle.
 */
@RunWith(DeviceJUnit4ClassRunner::class)
class FoldableDisplayTest : UiTestBase() {
  override val logPrefix: String = "foldable_display"
  private var mChannel: ManagedChannel? = null

  @Before
  fun setUpFoldable() {
    mChannel = openGrpcChannel(getDevice().getSerialNumber())
    clearCrashLog()
    // Disable Always-On Display so KEYCODE_SLEEP transitions display power mode to OFF (0).
    shell("settings put secure doze_always_on 0")
    // Keep display awake across fold transitions and disable window/transition animations
    // (keep animator_duration_scale=1 so DisplayPowerController's ColorFade off-animation draws a
    // black frame before SurfaceFlinger powers off the display).
    shell("settings put system fold_lock_behavior_setting stay_awake_on_fold_key")
    shell("settings put global window_animation_scale 0")
    shell("settings put global transition_animation_scale 0")
    shell("settings put global animator_duration_scale 1")
    shell("locksettings set-disabled true")
    wakeAndUnlock()
    setHingeAngle(UNFOLDED_ANGLE)
  }

  @After
  fun tearDownFoldable() {
    if (mChannel != null) {
      runCatching {
        hypervisorStub()
          .deleteSnapshot(
            DeleteSnapshotRequest.newBuilder().setSnapshotId(FOLDED_SNAPSHOT_ID).build()
          )
      }
      runCatching { setHingeAngle(UNFOLDED_ANGLE) }
    }
    runCatching {
      wakeAndUnlock()
      shell("svc power stayon false")
    }
    mChannel?.let { ch ->
      runCatching {
        ch.shutdown().awaitTermination(5, TimeUnit.SECONDS)
        if (!ch.isTerminated) ch.shutdownNow()
      }
    }
    mChannel = null
  }

  @Test
  fun foldUnfoldAndPowerToggleRendersDisplay() {
    // 1. Start unfolded (Open, 180 degrees) with Settings in the foreground and verify inner display.
    waitForUi("document.querySelector('[aria-label^=\"Fold/Unfold\"]') != null", 15_000)
    waitForDisplayRendered("step1_unfolded", expectedFolded = false)
    verifyRenderedScreenshots("step1_unfolded", expectedFolded = false)

    // 2. Fold the device via Android Device Hub ("Closed", 0 degrees), verify the outer display,
    // verify touch input reaches the folded outer screen, and save a snapshot of the folded state.
    CLog.i("%s: Selecting posture 'Closed' from Android Device Hub toolbar...", TAG)
    selectPostureFromHub("step2_folded", "Closed", FOLDED_ANGLE)
    waitForDisplayRendered("step2_folded", expectedFolded = true)
    verifyRenderedScreenshots("step2_folded", expectedFolded = true)
    verifyFoldedTouchInput("step2_folded")
    val savedFoldedSnapshot = saveSnapshotIfSupported(FOLDED_SNAPSHOT_ID)

    // 3. Transition through "Half-Open" (90°) and "Open" (180°), then restore the folded snapshot
    // (or re-select "Closed" if snapshots are disabled) and verify the outer display recovers.
    CLog.i("%s: Selecting posture 'Half-Open' from Android Device Hub toolbar...", TAG)
    selectPostureFromHub("step3_half_open", "Half-Open", HALF_OPEN_ANGLE)
    waitForDisplayRendered("step3_half_open", expectedFolded = false)
    verifyRenderedScreenshots("step3_half_open", expectedFolded = false)

    CLog.i("%s: Selecting posture 'Open' from Android Device Hub toolbar...", TAG)
    selectPostureFromHub("step3_unfolded", "Open", UNFOLDED_ANGLE)
    waitForDisplayRendered("step3_unfolded", expectedFolded = false)
    verifyRenderedScreenshots("step3_unfolded", expectedFolded = false)

    if (savedFoldedSnapshot) {
      CLog.i("%s: Restoring folded snapshot '%s' from unfolded state...", TAG, FOLDED_SNAPSHOT_ID)
      restoreAndDeleteSnapshot(FOLDED_SNAPSHOT_ID)
      eventually("step3_refolded hinge_angle0 == $FOLDED_ANGLE after snapshot restore") {
        val resp =
          stub()
            .getPhysicalModel(
              PhysicalModelValue.newBuilder()
                .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
                .build()
            )
        resp.value.dataCount >= 1 && abs(resp.value.getData(0) - FOLDED_ANGLE) <= ANGLE_TOLERANCE
      }
    } else {
      CLog.i("%s: Re-selecting posture 'Closed' from Android Device Hub toolbar...", TAG)
      selectPostureFromHub("step3_refolded", "Closed", FOLDED_ANGLE)
    }
    waitForDisplayRendered("step3_refolded", expectedFolded = true)
    verifyRenderedScreenshots("step3_refolded", expectedFolded = true)

    // 4. Turn screen OFF (KEYCODE_SLEEP) while folded and verify host PNG & RGBA8888 are black
    // across the full frame (testing rcSetDisplayPowerMode HWC 1 -> host 6 and 4-byte GL_RGBA
    // color transform stride), then wake up (KEYCODE_WAKEUP) and verify outer display recovers.
    CLog.i("%s: Putting folded display to sleep (KEYCODE_SLEEP)...", TAG)
    shell("svc power stayon false")
    shell("input keyevent KEYCODE_SLEEP")
    var sleepPollCount = 0
    eventually("folded outer display turns black after KEYCODE_SLEEP", timeoutMs = 15_000) {
      sleepPollCount++
      val (_, pngImg) = hostPngScreenshot("step4_folded_sleep_poll", attach = false)
      if (regionLuma(pngImg, Region.FULL).isBlack()) {
        true
      } else {
        if (sleepPollCount % 10 == 0) {
          shell("input keyevent KEYCODE_WAKEUP")
          Thread.sleep(300)
          shell("input keyevent KEYCODE_SLEEP")
        }
        false
      }
    }
    val (sleepPngProto, sleepPngImg) = hostPngScreenshot("step4_folded_sleep_png")
    assertDisplayDimensions("step4_folded_sleep_png", sleepPngProto, expectedFolded = true)
    assertBlack("step4_folded_sleep_png", sleepPngImg, Region.FULL)

    val (sleepRgbaProto, sleepRgbaImg) = hostRgbaScreenshot("step4_folded_sleep_rgba")
    assertDisplayDimensions("step4_folded_sleep_rgba", sleepRgbaProto, expectedFolded = true)
    assertBlack("step4_folded_sleep_rgba", sleepRgbaImg, Region.FULL)
    assertRgbaBlackWithOpaqueAlpha("step4_folded_sleep_rgba", sleepRgbaProto)
    attachScreenshot("step4_folded_sleep_hub_window")

    CLog.i("%s: Waking folded display back up (KEYCODE_WAKEUP)...", TAG)
    wakeAndUnlock()
    waitForDisplayRendered("step4_folded_wakeup", expectedFolded = true)
    verifyRenderedScreenshots("step4_folded_wakeup", expectedFolded = true)

    // 5. Unfold back to Open (180 degrees) via Android Device Hub and verify inner display renders.
    CLog.i("%s: Selecting posture 'Open' from Android Device Hub after folded power cycle...", TAG)
    selectPostureFromHub("step5_unfolded_final", "Open", UNFOLDED_ANGLE)
    waitForDisplayRendered("step5_unfolded_final", expectedFolded = false)
    verifyRenderedScreenshots("step5_unfolded_final", expectedFolded = false)

    assertNoCrash("com.android.settings")
  }

  // --- Android Device Hub UI helpers ------------------------------------------------------------

  private fun selectPostureFromHub(step: String, postureName: String, expectedAngle: Float) {
    selectToolbarMenuItem(
      step = step,
      triggerLabelPrefix = "Fold/Unfold",
      popupLabel = "Fold/Unfold",
      itemName = postureName,
    )
    eventually("$step hinge_angle0 == $expectedAngle after selecting '$postureName' in Device Hub") {
      val resp =
        stub()
          .getPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
              .build()
          )
      resp.value.dataCount >= 1 && abs(resp.value.getData(0) - expectedAngle) <= ANGLE_TOLERANCE
    }
  }

  private fun selectToolbarMenuItem(
    step: String,
    triggerLabelPrefix: String,
    popupLabel: String,
    itemName: String,
  ) {
    waitForUi(
      "(() => { const b = document.querySelector('[aria-label^=\"$triggerLabelPrefix\"]'); return b != null && !b.disabled; })()",
      15_000,
    )
    val triggerRect =
      cdp().eval(
        "(() => { const b = document.querySelector('[aria-label^=\"$triggerLabelPrefix\"]'); if (!b) return null;" +
          " const r = b.getBoundingClientRect(); return JSON.stringify({x: r.x + r.width / 2, y: r.y + r.height / 2}); })()"
      ) as? String
    Assert.assertNotNull("Toolbar menu button '$triggerLabelPrefix' not found", triggerRect)
    val triggerPos = JSONObject(triggerRect!!)
    val tx = triggerPos.getDouble("x")
    val ty = triggerPos.getDouble("y")
    dispatchMouse("mouseMoved", tx, ty)
    dispatchMouse("mousePressed", tx, ty)
    Thread.sleep(50)
    dispatchMouse("mouseReleased", tx, ty)

    val popupCheckJs =
      "(() => { const p = document.querySelector('[aria-label=\"$popupLabel\"]');" +
        " if (!p) return false;" +
        " return [...p.querySelectorAll('.popup-item')].some(i => i.textContent.trim() === '$itemName'); })()"
    if (!runCatching { cdp().eval(popupCheckJs) == true }.getOrDefault(false)) {
      Thread.sleep(150)
      if (!runCatching { cdp().eval(popupCheckJs) == true }.getOrDefault(false)) {
        cdp().eval("document.querySelector('[aria-label^=\"$triggerLabelPrefix\"]')?.click()")
      }
    }
    waitForUi(popupCheckJs, 10_000)
    Thread.sleep(250)
    attachScreenshot("${step}_menu_${itemName.lowercase().replace(Regex("\\W+"), "_")}")

    val itemRect =
      cdp().eval(
        "(() => { const p = document.querySelector('[aria-label=\"$popupLabel\"]'); if (!p) return null;" +
          " const item = [...p.querySelectorAll('.popup-item')].find(i => i.textContent.trim() === '$itemName');" +
          " if (!item) return null;" +
          " const r = item.getBoundingClientRect();" +
          " return JSON.stringify({x: r.x + r.width / 2, y: r.y + r.height / 2}); })()"
      ) as? String
    Assert.assertNotNull("Menu item '$itemName' not found in '$popupLabel' popup", itemRect)
    val itemPos = JSONObject(itemRect!!)
    val ix = itemPos.getDouble("x")
    val iy = itemPos.getDouble("y")
    dispatchMouse("mouseMoved", ix, iy)
    Thread.sleep(100)
    dispatchMouse("mousePressed", ix, iy)
    Thread.sleep(50)
    dispatchMouse("mouseReleased", ix, iy)

    Thread.sleep(300)
    if (
      runCatching {
          cdp().eval("document.querySelector('[aria-label=\"$popupLabel\"]') != null") == true
        }
        .getOrDefault(false)
    ) {
      cdp().eval(
        "(() => { const p = document.querySelector('[aria-label=\"$popupLabel\"]'); if (!p) return;" +
          " const item = [...p.querySelectorAll('.popup-item')].find(i => i.textContent.trim() === '$itemName');" +
          " item?.click(); })()"
      )
    }
    waitForUi(
      "document.querySelector('[aria-label=\"$triggerLabelPrefix (currently $itemName)\"]') != null",
      15_000,
    )
  }

  private fun hubCanvasDimensions(): Pair<Int, Int>? {
    val raw =
      cdp().eval(
        "(() => {" +
          " const c = [...document.querySelectorAll('canvas')].find(e => !e.classList.contains('hidden'));" +
          " if (c) return JSON.stringify({w: c.width, h: c.height});" +
          " const v = [...document.querySelectorAll('video')].find(e => !e.classList.contains('hidden'));" +
          " if (v && v.videoWidth > 0 && v.videoHeight > 0) return JSON.stringify({w: v.videoWidth, h: v.videoHeight});" +
          " return null; })()"
      ) as? String ?: return null
    val obj = JSONObject(raw)
    return obj.getInt("w") to obj.getInt("h")
  }

  private fun hubCanvasScreenshot(tag: String, attach: Boolean = true): BufferedImage {
    val dataUrl =
      cdp().eval(
        "(() => {" +
          " const c = [...document.querySelectorAll('canvas')].find(e => !e.classList.contains('hidden'));" +
          " if (c) return c.toDataURL('image/png');" +
          " const v = [...document.querySelectorAll('video')].find(e => !e.classList.contains('hidden'));" +
          " if (!v || v.videoWidth <= 0 || v.videoHeight <= 0) return null;" +
          " const off = document.createElement('canvas');" +
          " off.width = v.videoWidth; off.height = v.videoHeight;" +
          " off.getContext('2d').drawImage(v, 0, 0);" +
          " return off.toDataURL('image/png'); })()"
      ) as? String
    Assert.assertNotNull("Visible canvas/video not found in Android Device Hub for $tag", dataUrl)
    val bytes = Base64.getDecoder().decode(dataUrl!!.substringAfter("base64,"))
    if (attach) attachPng(tag, bytes)
    return decodePng(bytes, tag)
  }

  private fun verifyFoldedTouchInput(stage: String) {
    val baselineInput = shell("dumpsys input")
    swipeScreen(0.5, 0.75, 0.5, 0.25)
    Thread.sleep(250)
    tapScreen(0.5, 0.5)
    attachScreenshot("${stage}_after_touch")
    eventually("$stage folded touch MotionEvents delivered to guest InputDispatcher") {
      val currentInput = shell("dumpsys input")
      currentInput != baselineInput &&
        currentInput.contains("MotionEvent") &&
        currentInput.contains("action=DOWN") &&
        currentInput.contains("action=UP")
    }
  }

  // --- foldable & gRPC helpers ------------------------------------------------------------------

  private fun stub(): EmulatorControllerGrpc.EmulatorControllerBlockingStub =
    EmulatorControllerGrpc.newBlockingStub(mChannel!!)
      .withMaxInboundMessageSize(64 * 1024 * 1024)
      .withDeadlineAfter(30, TimeUnit.SECONDS)

  private fun hypervisorStub(): HypervisorServiceGrpc.HypervisorServiceBlockingStub =
    HypervisorServiceGrpc.newBlockingStub(mChannel!!)
      .withDeadlineAfter(SNAPSHOT_DEADLINE_SEC, TimeUnit.SECONDS)

  private fun saveSnapshotIfSupported(snapshotId: String): Boolean {
    val op =
      hypervisorStub()
        .createSnapshot(CreateSnapshotRequest.newBuilder().setSnapshotId(snapshotId).build())
    Assert.assertTrue("CreateSnapshot($snapshotId) not done: $op", op.done)
    if (op.hasError() && op.error.message.contains("-no-snapshot")) {
      CLog.i("%s: Snapshots disabled (-no-snapshot); skipping runtime snapshot step", TAG)
      return false
    }
    Assert.assertFalse("CreateSnapshot($snapshotId) failed: ${op.error}", op.hasError())
    return true
  }

  private fun restoreAndDeleteSnapshot(snapshotId: String) {
    val restoreOp =
      hypervisorStub()
        .restoreSnapshot(RestoreSnapshotRequest.newBuilder().setSnapshotId(snapshotId).build())
    Assert.assertTrue("RestoreSnapshot($snapshotId) not done: $restoreOp", restoreOp.done)
    Assert.assertFalse(
      "RestoreSnapshot($snapshotId) failed: ${restoreOp.error}",
      restoreOp.hasError(),
    )
    hypervisorStub()
      .deleteSnapshot(DeleteSnapshotRequest.newBuilder().setSnapshotId(snapshotId).build())
  }

  private fun openGrpcChannel(serial: String): ManagedChannel {
    findEmulator(serial)?.let { return getHostGrpcChannel(it) }
    val port = grpcPortFromDiscovery(serial)
    Assert.assertNotNull("Could not find gRPC port in discovery file for $serial", port)
    return Grpc.newChannelBuilder("localhost:$port", InsecureChannelCredentials.create())
      .maxInboundMessageSize(64 * 1024 * 1024)
      .build()
  }

  /** Fallback lookup of gRPC port via UiTestBase's cross-platform discovery scanner. */
  private fun grpcPortFromDiscovery(serial: String): String? {
    val file = findDiscoveryFile(serial) ?: return null
    return readDiscoveryMap(file)["grpc.port"]?.takeIf { it.isNotEmpty() }
  }

  private fun setHingeAngle(degrees: Float) {
    stub()
      .setPhysicalModel(
        PhysicalModelValue.newBuilder()
          .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
          .setValue(ParameterValue.newBuilder().addData(degrees))
          .build()
      )
    eventually("hinge_angle0 == $degrees") {
      val resp =
        stub()
          .getPhysicalModel(
            PhysicalModelValue.newBuilder()
              .setTarget(PhysicalModelValue.PhysicalType.HINGE_ANGLE0)
              .build()
          )
      resp.value.dataCount >= 1 && abs(resp.value.getData(0) - degrees) <= ANGLE_TOLERANCE
    }
  }

  private fun waitForDisplayRendered(stage: String, expectedFolded: Boolean) {
    val label = if (expectedFolded) "folded outer" else "unfolded inner"
    eventually("$stage $label display format", timeoutMs = 15_000) {
      val (proto, _) = hostPngScreenshot("${stage}_fmt_poll", attach = false)
      val dims = hubCanvasDimensions()
      val hubOk =
        dims != null &&
          if (expectedFolded) dims.first == FOLDED_WIDTH && dims.second > 0
          else dims.first >= UNFOLDED_MIN_WIDTH && dims.second > 0
      val hostOk = if (expectedFolded) isFoldedFormat(proto) else isUnfoldedFormat(proto)
      hostOk && hubOk
    }
    ensureSettingsInForeground()
    var consecutiveRendered = 0
    eventually("$stage $label display rendered", timeoutMs = 20_000) {
      val (proto, img) = hostPngScreenshot("${stage}_poll", attach = false)
      val hubImg = hubCanvasScreenshot("${stage}_hub_poll", attach = false)
      val formatOk = if (expectedFolded) isFoldedFormat(proto) else isUnfoldedFormat(proto)
      val hubWidthOk =
        if (expectedFolded) hubImg.width == FOLDED_WIDTH else hubImg.width >= UNFOLDED_MIN_WIDTH
      if (formatOk && hubWidthOk && centerLuma(img).looksRendered() && centerLuma(hubImg).looksRendered()) {
        consecutiveRendered++
        consecutiveRendered >= 2
      } else {
        consecutiveRendered = 0
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        false
      }
    }
  }

  private fun isUnfoldedFormat(image: Image): Boolean {
    val fmt = image.format
    return fmt.foldedDisplay.width == 0 &&
      fmt.foldedDisplay.height == 0 &&
      fmt.width >= UNFOLDED_MIN_WIDTH &&
      fmt.height > 0
  }

  private fun isFoldedFormat(image: Image): Boolean {
    val fmt = image.format
    return fmt.foldedDisplay.width == FOLDED_WIDTH &&
      fmt.foldedDisplay.height > 0 &&
      fmt.width == FOLDED_WIDTH &&
      fmt.height == fmt.foldedDisplay.height
  }

  private fun assertDisplayDimensions(what: String, image: Image, expectedFolded: Boolean) {
    val fmt = image.format
    if (expectedFolded) {
      Assert.assertTrue(
        "$what expected folded display (${FOLDED_WIDTH}x<h>), got ${fmt.width}x${fmt.height} " +
          "(foldedDisplay=${fmt.foldedDisplay.width}x${fmt.foldedDisplay.height})",
        isFoldedFormat(image),
      )
    } else {
      Assert.assertTrue(
        "$what expected unfolded display (>=${UNFOLDED_MIN_WIDTH}x<h>), got ${fmt.width}x${fmt.height} " +
          "(foldedDisplay=${fmt.foldedDisplay.width}x${fmt.foldedDisplay.height})",
        isUnfoldedFormat(image),
      )
    }
  }

  private fun verifyRenderedScreenshots(stage: String, expectedFolded: Boolean) {
    attachScreenshot("${stage}_hub_window")

    val hubCanvasImg = hubCanvasScreenshot("${stage}_hub_canvas")
    if (expectedFolded) {
      Assert.assertEquals("${stage}_hub_canvas width", FOLDED_WIDTH, hubCanvasImg.width)
    } else {
      Assert.assertTrue(
        "${stage}_hub_canvas expected width >= $UNFOLDED_MIN_WIDTH, got ${hubCanvasImg.width}",
        hubCanvasImg.width >= UNFOLDED_MIN_WIDTH,
      )
    }
    assertNotBlack("${stage}_hub_canvas", hubCanvasImg)

    val (pngProto, pngImg) = hostPngScreenshot("${stage}_host_png")
    assertDisplayDimensions("${stage}_host_png", pngProto, expectedFolded)
    assertNotBlack("${stage}_host_png", pngImg)

    val (rgbaProto, rgbaImg) = hostRgbaScreenshot("${stage}_host_rgba")
    assertDisplayDimensions("${stage}_host_rgba", rgbaProto, expectedFolded)
    assertNotBlack("${stage}_host_rgba", rgbaImg)

    val guestImg = deviceScreenshot("${stage}_guest")
    assertNotBlack("${stage}_guest", guestImg)
  }

  // --- device & shell helpers -------------------------------------------------------------------

  private fun shell(cmd: String): String = getDevice().executeShellCommand(cmd) ?: ""

  private fun wakeAndUnlock() {
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    shell("svc power stayon true")
  }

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

  // --- screenshots & image analysis (following //ets/ui/RenderingUiTestBase.kt) -----------------

  private fun hostPngScreenshot(tag: String, attach: Boolean = true): Pair<Image, BufferedImage> {
    val resp =
      stub().getScreenshot(ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).build())
    val bytes = resp.image.toByteArray()
    if (attach) attachPng(tag, bytes)
    return resp to decodePng(bytes, tag)
  }

  private fun hostRgbaScreenshot(tag: String, attach: Boolean = true): Pair<Image, BufferedImage> {
    val resp =
      stub()
        .getScreenshot(ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.RGBA8888).build())
    val img = rgbaToBufferedImage(resp)
    if (attach) {
      val out = ByteArrayOutputStream()
      ImageIO.write(img, "PNG", out)
      attachPng(tag, out.toByteArray())
    }
    return resp to img
  }

  private fun deviceScreenshot(tag: String): BufferedImage {
    val bytes = getDevice().getScreenshot().createInputStream().use { it.readBytes() }
    attachPng(tag, bytes)
    return decodePng(bytes, tag)
  }

  private fun attachPng(tag: String, png: ByteArray) {
    mLogs.addTestLog("${logPrefix}_$tag", LogDataType.PNG, ByteArrayInputStreamSource(png))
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

  /**
   * Verifies that a powered-off RGBA8888 screenshot has R=0, G=0, B=0 and opaque A=255 across the
   * entire buffer (including the bottom quarter of rows, catching 3-byte vs 4-byte pixel stride
   * bugs in ColorBufferGl::readPixelsScaled).
   */
  private fun assertRgbaBlackWithOpaqueAlpha(what: String, image: Image) {
    val w = image.format.width
    val h = image.format.height
    val raw = image.image
    for (y in 0 until h step 4) {
      for (x in 0 until w step 4) {
        val idx = (y * w + x) * 4
        val r = raw.byteAt(idx).toInt() and 0xff
        val g = raw.byteAt(idx + 1).toInt() and 0xff
        val b = raw.byteAt(idx + 2).toInt() and 0xff
        val a = raw.byteAt(idx + 3).toInt() and 0xff
        Assert.assertTrue(
          "$what pixel ($x, $y) expected RGBA=(0,0,0,255), got ($r,$g,$b,$a)",
          r == 0 && g == 0 && b == 0 && a == 255,
        )
      }
    }
  }

  data class Luma(
    val mean: Double,
    val stdDev: Double,
    val darkFraction: Double,
    val colors: Int,
  ) {
    /** Not black, not a single flat color, and with some color detail. */
    fun looksRendered(): Boolean = mean >= 20 && darkFraction <= 0.9 && stdDev >= 6 && colors >= 16

    /** Completely black display (e.g. when display power mode is OFF). */
    fun isBlack(): Boolean = mean < 1.0 && darkFraction >= 0.999 && colors <= 1
  }

  data class Region(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    fun xs(image: BufferedImage): IntProgression =
      (image.width * left).toInt() until (image.width * right).toInt() step 2

    fun ys(image: BufferedImage): IntProgression =
      (image.height * top).toInt() until (image.height * bottom).toInt() step 2

    companion object {
      val CENTER = Region(0.25, 0.25, 0.75, 0.75)
      val FULL = Region(0.05, 0.05, 0.95, 0.95)
    }
  }

  private fun centerLuma(image: BufferedImage): Luma = regionLuma(image, Region.CENTER)

  private fun regionLuma(image: BufferedImage, region: Region): Luma {
    var n = 0
    var sum = 0.0
    var sumSq = 0.0
    var dark = 0
    val colors = HashSet<Int>()
    for (y in region.ys(image)) {
      for (x in region.xs(image)) {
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

  private fun assertNotBlack(
    what: String,
    image: BufferedImage,
    region: Region = Region.CENTER,
  ) {
    val luma = regionLuma(image, region)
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

  private fun assertBlack(
    what: String,
    image: BufferedImage,
    region: Region = Region.FULL,
  ) {
    val luma = regionLuma(image, region)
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
    Assert.assertTrue("$what expected black screen when display is OFF, got: $luma", luma.isBlack())
  }
}
