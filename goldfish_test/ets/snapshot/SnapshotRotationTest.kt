package com.android.tools.e2etests.snapshot

import com.android.emulator.control.EmulatorControllerGrpc
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.emulator.control.ParameterValue
import com.android.emulator.control.PhysicalModelValue
import com.android.emulator.control.Rotation.SkinRotation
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

/**
 * End-to-end host tests verifying that display rotation and screenshot aspect ratio remain
 * consistent across snapshot save/load and warm-boot relaunches (b/476026968):
 * 1. [runtimeSnapshotPreservesRotatedScreenshot]: Rotates the device 90 degrees (`LANDSCAPE`),
 *    saves a named snapshot, rotates back to 0 degrees (`PORTRAIT`), loads the snapshot, and
 *    verifies that `getScreenshot` reports `LANDSCAPE` (`90°`) with rotated dimensions (`h0 x w0`).
 * 2. [warmBootRelaunchPreservesRotatedScreenshot]: Across `--snapshot_relaunch_rounds`, rotates the
 *    device 90 degrees (`LANDSCAPE`) in `cold_boot` before shutdown saves `default_boot`, then in
 *    `load_1` verifies that consecutive `getScreenshot` calls after warm boot keep `LANDSCAPE`
 *    (`90°`) and rotated dimensions (`h0 x w0`) consistent.
 */
@RunWith(DeviceJUnit4ClassRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SnapshotRotationTest : BaseHostJUnit4Test() {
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

  private lateinit var discovery: Discovery
  private lateinit var avdDir: File
  private lateinit var channel: ManagedChannel
  private lateinit var controller: EmulatorControllerGrpc.EmulatorControllerBlockingStub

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
    Assert.assertNotNull(
      "Could not find discovery file for emulator ${device.serialNumber}",
      found,
    )
    discovery = found!!
    val avdDirPath = discovery.discoveryIni["avd.dir"]
    Assert.assertTrue("avd.dir is missing in discovery file", !avdDirPath.isNullOrEmpty())
    avdDir = File(avdDirPath!!)
    channel = getHostGrpcChannel(discovery)
    controller =
      EmulatorControllerGrpc.newBlockingStub(channel).withMaxInboundMessageSize(64 * 1024 * 1024)
  }

  @After
  fun tearDown() {
    stopVideoRecording()
    channel.shutdownNow()
    channel.awaitTermination(5, TimeUnit.SECONDS)
  }

  @Test
  fun runtimeSnapshotPreservesRotatedScreenshot() {
    // Only run the runtime save/restore round-trip during cold_boot so load_1 immediately inspects
    // the warm-booted default_boot state saved at the end of cold_boot.
    Assume.assumeTrue("Runtime snapshot round-trip runs in $COLD_BOOT", phase == COLD_BOOT)
    Assume.assumeFalse("Snapshots are disabled on this emulator", snapshotsDisabled())
    startVideoRecording("runtime")

    ensureVisibleForegroundApp()
    setRotation(0f)
    val unrotated = waitForScreenshotRotation(SkinRotation.PORTRAIT)
    attachScreenshot("runtime_0_deg_initial", unrotated)
    val w0 = unrotated.format.width
    val h0 = unrotated.format.height
    Assert.assertTrue(
      "Expected non-square display dimensions, got ${w0}x${h0}",
      w0 > 0 && h0 > 0 && w0 != h0,
    )

    setRotation(90f)
    val rotated =
      waitForScreenshotRotation(SkinRotation.LANDSCAPE, expectedW = h0, expectedH = w0)
    attachScreenshot("runtime_90_deg_before_save", rotated)
    Assert.assertEquals(h0, rotated.format.width)
    Assert.assertEquals(w0, rotated.format.height)

    assertEmuSnapshotOk("save", emuSnapshot("save", RUNTIME_SNAPSHOT))
    try {
      // Rotate back to 0 degrees (PORTRAIT) and verify dimensions revert to w0 x h0.
      setRotation(0f)
      val backToPortrait =
        waitForScreenshotRotation(SkinRotation.PORTRAIT, expectedW = w0, expectedH = h0)
      attachScreenshot("runtime_0_deg_before_load", backToPortrait)
      Assert.assertEquals(w0, backToPortrait.format.width)
      Assert.assertEquals(h0, backToPortrait.format.height)

      // Load the rotated snapshot and verify screenshots immediately and consistently report
      // LANDSCAPE (90 degrees) with swapped dimensions h0 x w0.
      assertEmuSnapshotOk("load", emuSnapshot("load", RUNTIME_SNAPSHOT))
      assertConsecutiveRotatedScreenshots("runtime_load", expectedW = h0, expectedH = w0)
    } finally {
      runCatching { emuSnapshot("del", RUNTIME_SNAPSHOT) }
      if (avdDir.resolve(STATE_FILE).isFile) {
        // If Tradefed retried this test after warmBootRelaunchPreservesRotatedScreenshot already
        // ran in cold_boot, ensure the device remains at 90 degrees (LANDSCAPE) before shutdown
        // saves default_boot.
        runCatching {
          setRotation(90f)
          waitForScreenshotRotation(SkinRotation.LANDSCAPE)
        }
      }
    }
  }

  @Test
  fun warmBootRelaunchPreservesRotatedScreenshot() {
    Assume.assumeTrue("Not in a snapshot relaunch sequence", mSnapshotPhase.isNotEmpty())

    val stateFile = avdDir.resolve(STATE_FILE)
    when (phase) {
      COLD_BOOT -> {
        Assume.assumeFalse("Snapshots are disabled on this emulator", snapshotsDisabled())
        startVideoRecording("warm_boot")
        ensureVisibleForegroundApp()
        setRotation(0f)
        val unrotated = waitForScreenshotRotation(SkinRotation.PORTRAIT)
        attachScreenshot("cold_boot_0_deg", unrotated)
        val w0 = unrotated.format.width
        val h0 = unrotated.format.height
        Assert.assertTrue(
          "Expected non-square display dimensions, got ${w0}x${h0}",
          w0 > 0 && h0 > 0 && w0 != h0,
        )

        // Rotate left (90 degrees -> LANDSCAPE) and leave rotated so CloseEmulatorTest saves
        // default_boot in this orientation on shutdown.
        setRotation(90f)
        val rotated =
          waitForScreenshotRotation(SkinRotation.LANDSCAPE, expectedW = h0, expectedH = w0)
        attachScreenshot("cold_boot_90_deg_before_shutdown", rotated)
        Assert.assertEquals(h0, rotated.format.width)
        Assert.assertEquals(w0, rotated.format.height)

        val currentBootId = bootId()
        Assert.assertTrue("Guest boot_id must not be empty", currentBootId.isNotEmpty())
        stateFile.writeText("$currentBootId,$w0,$h0")
        CLog.i(
          "%s: [cold_boot] Rotated %dx%d -> %dx%d at 90 deg (boot_id=%s)",
          TAG,
          w0,
          h0,
          rotated.format.width,
          rotated.format.height,
          currentBootId,
        )
      }
      else -> {
        startVideoRecording("warm_boot")
        Assert.assertTrue("Expected ${stateFile.path} from $COLD_BOOT", stateFile.isFile)
        val parts = stateFile.readText().trim().split(",")
        Assert.assertEquals("Invalid state file contents: ${stateFile.readText()}", 3, parts.size)
        val expectedBootId = parts[0]
        val w0 = parts[1].toInt()
        val h0 = parts[2].toInt()

        val currentBootId = bootId()
        Assert.assertEquals(
          "Emulator cold booted instead of warm booting from default_boot snapshot",
          expectedBootId,
          currentBootId,
        )

        assertConsecutiveRotatedScreenshots(phase, expectedW = h0, expectedH = w0)
      }
    }
  }

  private fun assertConsecutiveRotatedScreenshots(
    label: String,
    expectedW: Int,
    expectedH: Int,
  ) {
    repeat(4) { idx ->
      val shot = getScreenshot()
      attachScreenshot("${label}_shot_$idx", shot)
      val fmt = shot.format
      CLog.i(
        "%s: [%s] screenshot #%d: %dx%d rotation=%s (x=%.2f y=%.2f z=%.2f)",
        TAG,
        label,
        idx,
        fmt.width,
        fmt.height,
        fmt.rotation.rotation,
        fmt.rotation.getXAxis(),
        fmt.rotation.getYAxis(),
        fmt.rotation.getZAxis(),
      )
      Assert.assertEquals(
        "[$label] Screenshot #$idx rotation mismatch (got ${fmt.width}x${fmt.height} ${fmt.rotation.rotation})",
        SkinRotation.LANDSCAPE,
        fmt.rotation.rotation,
      )
      Assert.assertEquals(
        "[$label] Screenshot #$idx width must match rotated width ($expectedW), got ${fmt.width}x${fmt.height} with rotation=${fmt.rotation.rotation}",
        expectedW,
        fmt.width,
      )
      Assert.assertEquals(
        "[$label] Screenshot #$idx height must match rotated height ($expectedH), got ${fmt.width}x${fmt.height} with rotation=${fmt.rotation.rotation}",
        expectedH,
        fmt.height,
      )
      Thread.sleep(250)
    }
  }

  private fun ensureVisibleForegroundApp() {
    device.executeShellCommand("input keyevent KEYCODE_WAKEUP")
    device.executeShellCommand("wm dismiss-keyguard")
    device.executeShellCommand("svc power stayon true")
    device.executeShellCommand("settings put system accelerometer_rotation 1")
    device.executeShellCommand("am start -W -a android.settings.SETTINGS")
    Thread.sleep(1_000)
  }

  private fun attachScreenshot(tag: String, image: Image) {
    val bytes = image.image.toByteArray()
    if (bytes.isNotEmpty()) {
      mLogs.addTestLog(
        "snapshot_rotation_${phase}_$tag",
        LogDataType.PNG,
        ByteArrayInputStreamSource(bytes),
      )
    }
  }

  // --- full-test MP4 video recording ------------------------------------------------------------

  private fun findFfmpegBinary(): File? {
    val osName = System.getProperty("os.name", "")
    val names =
      when {
        osName.contains("Win", ignoreCase = true) ->
          listOf("ffmpeg_win64.exe", "ffmpeg_win64", "ffmpeg.exe", "ffmpeg")
        osName.contains("Linux", ignoreCase = true) -> listOf("ffmpeg")
        else -> listOf("ffmpeg_mac64", "ffmpeg")
      }
    val candidates = mutableListOf<File>()
    if (mDisplayDir.isNotEmpty()) {
      names.forEach { candidates.add(File(mDisplayDir, it)) }
    }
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
          val proc =
            ProcessBuilder(ffmpegPath, "-hide_banner", "-encoders")
              .redirectErrorStream(true)
              .start()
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
   * Records a full-test MP4 video by piping `EmulatorController.getScreenshot` frames into ffmpeg
   * letterboxed onto a fixed [VIDEO_CANVAS_WIDTH]x[VIDEO_CANVAS_HEIGHT] canvas. We use
   * `getScreenshot` rather than the incubating `ScreenRecording` gRPC service because:
   * 1. `ScreenRecording` is no longer hosted by the `emu-main-dev` emulator (b/511540723), and
   * 2. In `emu-main-next`, `ScreenRecordingFrameGenerator` captures unrotated (`kRotation0`) guest
   *    frames at fixed dimensions rather than `getScreenshot`'s physically rotated output whose
   *    dimensions swap between `w0 x h0` and `h0 x w0`.
   */
  private fun startVideoRecording(testTag: String) {
    val ffmpegBin = findFfmpegBinary()
    if (ffmpegBin == null) {
      CLog.w(
        "%s: ffmpeg binary not found (display_dir=%s), skipping video recording",
        TAG,
        mDisplayDir,
      )
      return
    }
    mVideoTag = testTag
    val videoFile =
      Files.createTempFile("snapshot_rotation_${phase}_${testTag}_video_", ".mp4").toFile()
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
      cmd.addAll(
        listOf(
          "-preset",
          "ultrafast",
          "-crf",
          "23",
          "-x264-params",
          "threads=2:lookahead_threads=1",
        )
      )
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
            val fmt =
              ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).setDisplay(0).build()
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
                    val canvas =
                      BufferedImage(
                        VIDEO_CANVAS_WIDTH,
                        VIDEO_CANVAS_HEIGHT,
                        BufferedImage.TYPE_INT_RGB,
                      )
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
                    val x = ((VIDEO_CANVAS_WIDTH - drawW) / 2).coerceAtLeast(0)
                    val y = ((VIDEO_CANVAS_HEIGHT - drawH) / 2).coerceAtLeast(0)
                    g.drawImage(src, x, y, drawW, drawH, null)
                    g.dispose()
                    val pngBuf = ByteArrayOutputStream()
                    ImageIO.write(canvas, "PNG", pngBuf)
                    out.write(pngBuf.toByteArray())
                    out.flush()
                  }
                }
              }
              val sleepMs = 200L - (System.currentTimeMillis() - startMs)
              if (sleepMs > 10L && mVideoRunning) {
                runCatching { Thread.sleep(sleepMs) }
              }
            }
          },
          "snapshot-rotation-video-recorder",
        )
        .apply {
          isDaemon = true
          start()
        }
  }

  private fun stopVideoRecording() {
    mVideoRunning = false
    mVideoThread?.let { t ->
      runCatching { t.join(5_000) }
    }
    mVideoThread = null
    mFfmpeg?.let { proc ->
      runCatching { proc.outputStream.close() }
      runCatching {
        if (!proc.waitFor(15, TimeUnit.SECONDS)) {
          proc.destroyForcibly()
        }
      }
    }
    mFfmpeg = null
    val suffix = if (mVideoTag.isNotEmpty()) "_$mVideoTag" else ""
    mFfmpegLog?.let { f ->
      if (f.exists()) {
        mLogs.addTestLog(
          "ffmpeg_log_${phase}$suffix",
          LogDataType.TEXT,
          ByteArrayInputStreamSource(f.readBytes()),
        )
        f.delete()
      }
    }
    mFfmpegLog = null
    mVideoFile?.let { f ->
      if (f.exists() && f.length() > 0) {
        mLogs.addTestLog(
          "snapshot_rotation_${phase}${suffix}_video",
          LogDataType.MP4,
          ByteArrayInputStreamSource(f.readBytes()),
        )
      }
      f.delete()
    }
    mVideoFile = null
    mVideoTag = ""
  }

  // --- gRPC & adb helpers -----------------------------------------------------------------------

  private fun setRotation(zDegrees: Float) {
    val req =
      PhysicalModelValue.newBuilder()
        .setTarget(PhysicalModelValue.PhysicalType.ROTATION)
        .setValue(ParameterValue.newBuilder().addAllData(listOf(0f, 0f, zDegrees)))
        .build()
    var lastError: Throwable? = null
    for (attempt in 1..10) {
      try {
        controller.withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS).setPhysicalModel(req)
        lastError = null
        break
      } catch (e: StatusRuntimeException) {
        lastError = e
        Thread.sleep(200)
      }
    }
    if (lastError != null) {
      throw lastError
    }

    val query =
      PhysicalModelValue.newBuilder()
        .setTarget(PhysicalModelValue.PhysicalType.ROTATION)
        .build()
    for (attempt in 1..20) {
      val settled =
        runCatching {
            val resp =
              controller
                .withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS)
                .getPhysicalModel(query)
            resp.value.dataCount >= 3 && abs(resp.value.getData(2) - zDegrees) <= 1.0f
          }
          .getOrDefault(false)
      if (settled) break
      Thread.sleep(100)
    }
  }

  private fun getScreenshot(): Image {
    val req = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).setDisplay(0).build()
    var lastError: StatusRuntimeException? = null
    var lastImg: Image? = null
    for (attempt in 1..60) {
      try {
        val img =
          controller.withDeadlineAfter(RPC_DEADLINE_SEC, TimeUnit.SECONDS).getScreenshot(req)
        lastImg = img
        if (img.format.width > 0 && img.format.height > 0 && !img.image.isEmpty) {
          return img
        }
        CLog.w(
          "%s: getScreenshot attempt %d returned empty/0x0 frame (%dx%d, bytes=%d), retrying...",
          TAG,
          attempt,
          img.format.width,
          img.format.height,
          img.image.size(),
        )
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
        CLog.w(
          "%s: getScreenshot attempt %d transient gRPC status %s (%s), retrying...",
          TAG,
          attempt,
          code,
          e.status.description,
        )
      }
      Thread.sleep(250)
    }
    if (lastError != null) {
      throw lastError
    }
    return lastImg!!
  }

  private fun waitForScreenshotRotation(
    expectedRotation: SkinRotation,
    expectedW: Int? = null,
    expectedH: Int? = null,
  ): Image {
    var last: Image? = null
    var consecutiveMatches = 0
    var prevW = -1
    var prevH = -1
    for (attempt in 1..80) {
      val img = getScreenshot()
      last = img
      val fmt = img.format
      val validNonSquare = fmt.width > 0 && fmt.height > 0 && fmt.width != fmt.height
      val dimsMatch =
        validNonSquare &&
          (expectedW == null || fmt.width == expectedW) &&
          (expectedH == null || fmt.height == expectedH)
      if (fmt.rotation.rotation == expectedRotation && dimsMatch) {
        if (consecutiveMatches == 0 || (fmt.width == prevW && fmt.height == prevH)) {
          consecutiveMatches++
        } else {
          consecutiveMatches = 1
        }
        prevW = fmt.width
        prevH = fmt.height
        if (consecutiveMatches >= 2) {
          return img
        }
      } else {
        consecutiveMatches = 0
      }
      Thread.sleep(250)
    }
    last?.let { attachScreenshot("timeout_${expectedRotation}", it) }
    Assert.fail(
      "Timed out waiting for screenshot rotation=$expectedRotation " +
        "(${expectedW ?: "*"}x${expectedH ?: "*"}), last=${last?.format?.rotation?.rotation} " +
        "(${last?.format?.width}x${last?.format?.height})"
    )
    return last!!
  }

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
        CLog.w(
          "%s: adb emu avd snapshot %s attempt %d returned %s, retrying...",
          TAG,
          args.joinToString(" "),
          attempt,
          out,
        )
        Thread.sleep(500)
      }
      Assert.assertNotNull(
        "adb emu avd snapshot ${args.joinToString(" ")} produced no output",
        lastOut,
      )
      return lastOut!!
    } finally {
      mSnapshotInFlight = false
    }
  }

  private fun assertEmuSnapshotOk(what: String, out: String) {
    Assert.assertTrue(
      "$what failed: $out",
      out.lines().last().trim() == "OK" && !out.contains("KO:"),
    )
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
      val id = (device.executeShellCommand("cat /proc/sys/kernel/random/boot_id") ?: "").trim()
      if (id.isNotEmpty() && !id.contains("No such file", ignoreCase = true)) {
        return id
      }
      Thread.sleep(500)
    }
    return ""
  }

  companion object {
    private const val TAG = "SnapshotRotationTest"
    private const val COLD_BOOT = "cold_boot"
    private const val RUNTIME_SNAPSHOT = "ets_rotation_snap"
    private const val PROBE_SNAPSHOT = "ets_rotation_probe"
    private const val STATE_FILE = "ets_snapshot_rotation_state.txt"
    private const val RPC_DEADLINE_SEC = 30L
    private const val ADB_TIMEOUT_MS = 300_000L

    @Volatile private var probedSnapshotsDisabled: Boolean? = null
  }
}
