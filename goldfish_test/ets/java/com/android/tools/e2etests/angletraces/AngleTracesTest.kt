package com.android.tools.e2etests.angletraces

import com.android.ddmlib.Log.LogLevel
import com.android.tools.testlib.image.FuzzyImageComparator
import com.android.tradefed.config.Option
import com.android.tradefed.device.DeviceNotAvailableException
import com.android.tradefed.device.ITestDevice
import com.android.tradefed.invoker.TestInformation
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestLogData
import com.android.tradefed.testtype.junit4.AfterClassWithInfo
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test
import com.android.tradefed.testtype.junit4.BeforeClassWithInfo
import com.android.tradefed.util.CommandStatus
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Replays ANGLE restricted traces with the prebuilt `angle_trace_tests` APK and compares the
 * screenshot of each trace with its golden image using [FuzzyImageComparator].
 *
 * Every trace replays a single frame into an offscreen framebuffer of the trace's own surface
 * size, so the screenshots don't depend on the emulator display size and have no animation. Each
 * trace is a separate JUnit `@Test` method so Tradefed retries only individual failed traces while
 * installing and uninstalling the APK once per test class run.
 */
@RunWith(DeviceJUnit4ClassRunner::class)
public class AngleTracesTest : BaseHostJUnit4Test() {
  @Option(
    name = "traces",
    description = "Traces to run, repeated or comma separated. Defaults to all of trace_list.json.",
  )
  private var traces: MutableList<String> = ArrayList()

  @Option(
    name = "angle_traces_dir",
    description = "Directory containing prebuilts/ and golden/ for ANGLE trace replay",
  )
  private var angleTracesDir: String = ""

  @Option(name = "trace_timeout", description = "Timeout in seconds for replaying one trace")
  private var traceTimeout: Long = 300

  @Option(
    name = "pixel_delta_threshold",
    description = "Largest difference (0-255) of any channel of a matching pixel",
  )
  private var pixelDeltaThreshold: Int = FuzzyImageComparator.DEFAULT_PIXEL_DELTA_THRESHOLD

  @Option(
    name = "neighborhood_radius",
    description = "Distance in pixels to search for a matching pixel, to tolerate moved edges",
  )
  private var neighborhoodRadius: Int = FuzzyImageComparator.DEFAULT_NEIGHBORHOOD_RADIUS

  @Option(
    name = "max_different_pixels_percent",
    description = "Largest percentage of differing pixels in a matching screenshot",
  )
  private var maxDifferentPixelsPercent: Double =
    FuzzyImageComparator.DEFAULT_MAX_DIFFERENT_PIXELS_PERCENT

  @Option(
    name = "block_size",
    description = "Size in pixels of the square blocks checked for localized differences",
  )
  private var blockSize: Int = FuzzyImageComparator.DEFAULT_BLOCK_SIZE

  @Option(
    name = "max_block_different_pixels_percent",
    description = "Largest percentage of differing pixels in any block of a matching screenshot",
  )
  private var maxBlockDifferentPixelsPercent: Double =
    FuzzyImageComparator.DEFAULT_MAX_BLOCK_DIFFERENT_PIXELS_PERCENT

  @Option(
    name = "screenshot_output_dir",
    description = "Host directory to also save the screenshots to, named like the golden images",
  )
  private var screenshotOutputDir: String = ""

  @get:Rule public var logs: TestLogData = TestLogData()

  private enum class Status {
    PASS,
    FAIL,
    CRASH,
    ERROR,
  }

  private class TraceResult(
    val trace: String,
    val status: Status,
    val details: String,
    val size: String = "",
    val comparison: FuzzyImageComparator.Result? = null,
    val seconds: Double = 0.0,
    val renderer: String? = null,
  )

  companion object {
    private const val PACKAGE = "com.android.angle.test"
    private const val RUNNER = "org.chromium.build.gtest_apk.NativeTestInstrumentationTestRunner"
    private const val ACTIVITY = "com.android.angle.test.AngleUnitTestActivity"
    private const val APK_NAME = "angle_trace_tests-debug.apk"
    private const val TRACE_LIST = "trace_list.json"
    private const val EXPECTATIONS = "angle_trace_tests_expectations.txt"
    // angle_trace_tests reads its data from here.
    private const val DEVICE_ROOT = "/sdcard/chromium_tests_root"
    private const val DEVICE_SCREENSHOT_DIR = "$DEVICE_ROOT/screenshots"
    private const val DEVICE_STDOUT = "$DEVICE_ROOT/out.txt"
    private const val GTEST_PASSED = "[  PASSED  ] 1 test."
    private val SUPPORTED_ABIS = setOf("x86_64", "arm64-v8a")
    private val PERMISSIONS =
      listOf(
        "android.permission.CAMERA",
        "android.permission.CHANGE_CONFIGURATION",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.RECORD_AUDIO",
        "android.permission.WRITE_EXTERNAL_STORAGE",
      )
    private val RENDERER_REGEX = Regex("GL_RENDERER: (.+)")
    private val TIME_FORMATTER =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    private var preparedDeviceSerial: String? = null
    private var previousStayOn: String = "0"
    private var deviceLost: Boolean = false
    private var suiteStart: Instant? = null
    private var deviceAbiList: String = ""
    private var comparisonConfig: String = ""
    private val results: MutableMap<String, TraceResult> = LinkedHashMap()

    @BeforeClassWithInfo
    @JvmStatic
    fun setUpClass(testInfo: TestInformation) {
      preparedDeviceSerial = null
      previousStayOn = "0"
      deviceLost = false
      suiteStart = Instant.now()
      deviceAbiList = ""
      comparisonConfig = ""
      results.clear()
    }

    @AfterClassWithInfo
    @JvmStatic
    fun tearDownClass(testInfo: TestInformation) {
      val device = testInfo.device
      if (results.isNotEmpty()) {
        val summary =
          summarize(
            results.values.toList(),
            suiteStart ?: Instant.now(),
            device?.serialNumber ?: "unknown",
            deviceAbiList,
            comparisonConfig,
          )
        CLog.logAndDisplay(LogLevel.INFO, "\n%s", summary)
      }
      if (preparedDeviceSerial != null && !deviceLost && device != null) {
        cleanUpDevice(device, previousStayOn)
      }
      preparedDeviceSerial = null
    }

    private fun cleanUpDevice(device: ITestDevice, stayOn: String) {
      runCatching { device.executeShellCommand("rm -rf $DEVICE_ROOT") }
      runCatching { device.uninstallPackage(PACKAGE) }
      // Restore the stay awake setting changed by "svc power stayon true".
      val previous = stayOn.toIntOrNull() ?: 0
      runCatching {
        device.executeShellCommand("settings put global stay_on_while_plugged_in $previous")
      }
    }

    private fun summarize(
      results: List<TraceResult>,
      start: Instant,
      deviceSerial: String,
      abiList: String,
      comparisonDesc: String,
    ): String {
      val end = Instant.now()
      val summary = StringBuilder()
      summary.appendLine("========================================")
      summary.appendLine("        ANGLE TRACES TEST SUMMARY       ")
      summary.appendLine("========================================")
      summary.appendLine(String.format("%-12s: %s", "Start Time", TIME_FORMATTER.format(start)))
      summary.appendLine(String.format("%-12s: %s", "End Time", TIME_FORMATTER.format(end)))
      summary.appendLine(
        String.format(
          Locale.US,
          "%-12s: %.2fs",
          "Duration",
          (end.toEpochMilli() - start.toEpochMilli()) / 1000.0,
        )
      )
      summary.appendLine(String.format("%-12s: %s (ABIs: %s)", "Device", deviceSerial, abiList))
      summary.appendLine(
        String.format(
          "%-12s: %s",
          "GL_RENDERER",
          results.firstNotNullOfOrNull { it.renderer } ?: "unknown",
        )
      )
      if (comparisonDesc.isNotEmpty()) {
        summary.appendLine(String.format("%-12s: %s", "Comparison", comparisonDesc))
      }
      summary.appendLine("----------------------------------------")
      for (status in Status.entries) {
        val label = status.name.lowercase().replaceFirstChar { it.titlecase() }
        summary.appendLine(
          String.format("%-12s: %d", label, results.count { it.status == status })
        )
      }
      summary.appendLine("========================================")
      summary.appendLine()
      summary.appendLine(
        String.format(
          "%-30s %-6s %-10s %10s %7s %9s %8s",
          "Trace",
          "Status",
          "Size",
          "Different",
          "Block",
          "PSNR",
          "Time",
        )
      )
      for (r in results) {
        val c = r.comparison
        summary.appendLine(
          String.format(
            Locale.US,
            "%-30s %-6s %-10s %10s %7s %9s %7.1fs",
            r.trace,
            r.status,
            r.size.ifEmpty { "-" },
            c?.let { String.format(Locale.US, "%.3f%%", it.differentPixelsPercent) } ?: "-",
            c?.let { String.format(Locale.US, "%.1f%%", it.worstBlockPercent) } ?: "-",
            c?.let {
              if (it.psnr.isInfinite()) "inf" else String.format(Locale.US, "%.1fdB", it.psnr)
            } ?: "-",
            r.seconds,
          )
        )
      }
      summary.appendLine()
      summary.appendLine("Failures:")
      summary.appendLine("----------------------------------")
      val failures = results.filter { it.status != Status.PASS }
      if (failures.isEmpty()) {
        summary.appendLine("None, all traces match their golden images.")
      }
      for (r in failures) {
        summary.appendLine("${r.trace} (${r.status}): ${r.details}")
        summary.appendLine()
      }
      return summary.toString()
    }
  }

  @Test fun among_us() = testTrace("among_us")

  @Test fun bricks_breaker_quest() = testTrace("bricks_breaker_quest")

  @Test fun words_with_friends_2() = testTrace("words_with_friends_2")

  @Test fun messenger_lite() = testTrace("messenger_lite")

  @Test fun block_blast() = testTrace("block_blast")

  @Test fun worms_zone_io() = testTrace("worms_zone_io")

  @Test fun badland() = testTrace("badland")

  @Test fun disney_tsum_tsum() = testTrace("disney_tsum_tsum")

  @Test fun subway_surfers() = testTrace("subway_surfers")

  @Test fun klondike_adventures() = testTrace("klondike_adventures")

  private fun testTrace(trace: String) {
    val apiLevel = getDevice().apiLevel
    Assume.assumeTrue(
      "Skipping AngleTracesTest on API $apiLevel: Vulkan on goldfish_gpu requires API >= 31",
      apiLevel >= 31,
    )

    val abiList =
      deviceAbiList.ifEmpty {
        shell("getprop ro.product.cpu.abilist").trim().also { deviceAbiList = it }
      }
    val deviceAbis = abiList.split(",").map { it.trim() }
    Assume.assumeTrue(
      "The prebuilt angle_trace_tests APK supports $SUPPORTED_ABIS; the device supports $abiList",
      deviceAbis.any { it in SUPPORTED_ABIS },
    )

    Assert.assertTrue(
      "The traces directory was not provided via " +
        "--module-arg AngleTracesTest:set-option:angle_traces_dir:<dir>",
      angleTracesDir.isNotEmpty(),
    )
    val root = File(angleTracesDir)
    val prebuilts = File(root, "prebuilts")
    val golden = File(root, "golden")
    Assert.assertTrue(
      "Missing ${File(prebuilts, APK_NAME).absolutePath}",
      File(prebuilts, APK_NAME).isFile,
    )
    if (screenshotOutputDir.isEmpty()) {
      Assert.assertTrue("Missing ${golden.absolutePath}", golden.isDirectory)
    }
    val selectedTraces = selectTraces(prebuilts)
    Assume.assumeTrue(
      "Skipping $trace: not in selected traces $selectedTraces",
      trace in selectedTraces,
    )

    ensureDevicePrepared(prebuilts)

    val comparator =
      FuzzyImageComparator(
        pixelDeltaThreshold,
        neighborhoodRadius,
        maxDifferentPixelsPercent,
        blockSize,
        maxBlockDifferentPixelsPercent,
      )
    comparisonConfig =
      String.format(
        Locale.US,
        "pixel delta %d, radius %d, max %.3f%% of pixels, max %.1f%% of a %dx%d block",
        pixelDeltaThreshold,
        neighborhoodRadius,
        maxDifferentPixelsPercent,
        maxBlockDifferentPixelsPercent,
        blockSize,
        blockSize,
      )

    CLog.logAndDisplay(LogLevel.INFO, "Running %s", trace)
    val result =
      try {
        runTrace(trace, prebuilts, golden, comparator)
      } catch (e: DeviceNotAvailableException) {
        deviceLost = true
        results[trace] =
          TraceResult(trace, Status.CRASH, "The device became unavailable: ${e.message}")
        throw e
      } catch (e: Exception) {
        TraceResult(trace, Status.ERROR, "Unexpected exception: $e")
      }
    results[trace] = result
    CLog.logAndDisplay(
      LogLevel.INFO,
      "%s: %s, %s",
      trace,
      result.status,
      result.details.lineSequence().first(),
    )
    Assert.assertEquals(
      "${result.trace} (${result.status}): ${result.details}",
      Status.PASS,
      result.status,
    )
  }

  private fun ensureDevicePrepared(prebuilts: File) {
    val serial = getDevice().serialNumber
    if (preparedDeviceSerial == serial) return
    if (suiteStart == null) {
      suiteStart = Instant.now()
    }
    previousStayOn = shell("settings get global stay_on_while_plugged_in").trim()
    prepareDevice(prebuilts)
    preparedDeviceSerial = serial
  }

  private fun selectTraces(prebuilts: File): List<String> {
    val traceList = File(prebuilts, TRACE_LIST)
    Assert.assertTrue("Missing ${traceList.absolutePath}", traceList.isFile)
    val array = JSONArray(traceList.readText())
    val available = (0 until array.length()).map { array.getString(it) }
    val requested = traces.flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }
    val unknown = requested.filterNot { it in available }
    Assert.assertTrue("Unknown traces $unknown, available: $available", unknown.isEmpty())
    val selected = if (requested.isEmpty()) available else available.filter { it in requested }
    Assert.assertTrue("No traces to run", selected.isNotEmpty())
    return selected
  }

  private fun prepareDevice(prebuilts: File) {
    wakeUp()
    shell("svc power stayon true")

    val apk = File(prebuilts, APK_NAME)
    CLog.logAndDisplay(LogLevel.INFO, "Installing %s", apk.absolutePath)
    val installError = getDevice().installPackage(apk, true, "-t", "-g")
    Assert.assertNull("Failed to install ${apk.absolutePath}: $installError", installError)
    for (permission in PERMISSIONS) {
      shell("pm grant $PACKAGE $permission")
    }
    shell("appops set $PACKAGE MANAGE_EXTERNAL_STORAGE allow")

    shell("rm -rf $DEVICE_ROOT")
    shell("mkdir -p $DEVICE_ROOT/gen $DEVICE_ROOT/src/tests/perf_tests")
    for ((local, remote) in
      listOf(
        File(prebuilts, TRACE_LIST) to "$DEVICE_ROOT/gen/$TRACE_LIST",
        File(prebuilts, EXPECTATIONS) to "$DEVICE_ROOT/src/tests/perf_tests/$EXPECTATIONS",
      )) {
      Assert.assertTrue(
        "Failed to push ${local.absolutePath} to $remote",
        getDevice().pushFile(local, remote),
      )
    }
  }

  /** The trace replays in an activity, whose window needs an awake and unlocked screen. */
  private fun wakeUp() {
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
  }

  private fun runTrace(
    trace: String,
    prebuilts: File,
    golden: File,
    comparator: FuzzyImageComparator,
  ): TraceResult {
    val startNanos = System.nanoTime()
    var size = ""
    var renderer: String? = null
    fun result(
      status: Status,
      details: String,
      comparison: FuzzyImageComparator.Result? = null,
    ): TraceResult =
      TraceResult(
        trace,
        status,
        details,
        size,
        comparison,
        (System.nanoTime() - startNanos) / 1e9,
        renderer,
      )

    val traceDir = File(prebuilts, "restricted_traces/$trace")
    val traceJson = File(traceDir, "$trace.json")
    val traceData = File(traceDir, "$trace.angledata.gz")
    val goldenPng = File(golden, "angle_vulkan_$trace.png")
    val requiredBeforeReplay =
      if (screenshotOutputDir.isEmpty()) listOf(traceJson, traceData, goldenPng)
      else listOf(traceJson, traceData)
    for (file in requiredBeforeReplay) {
      if (!file.isFile) return result(Status.ERROR, "Missing ${file.absolutePath}")
    }
    val metadata = JSONObject(traceJson.readText()).getJSONObject("TraceMetadata")
    val width = metadata.getInt("DrawSurfaceWidth")
    val height = metadata.getInt("DrawSurfaceHeight")
    size = "${width}x$height"

    val deviceTraceDir = "$DEVICE_ROOT/src/tests/restricted_traces/$trace"
    shell("rm -rf $DEVICE_SCREENSHOT_DIR $DEVICE_STDOUT")
    shell("mkdir -p $deviceTraceDir $DEVICE_SCREENSHOT_DIR")
    try {
      for (file in listOf(traceJson, traceData)) {
        if (!getDevice().pushFile(file, "$deviceTraceDir/${file.name}")) {
          return result(Status.ERROR, "Failed to push ${file.absolutePath} to $deviceTraceDir")
        }
      }

      wakeUp()
      val command = instrumentCommand(trace)
      val run = getDevice().executeShellV2Command(command, traceTimeout, TimeUnit.SECONDS, 0)
      addTextLog(
        "${trace}_instrumentation",
        "$ $command\n\nstdout:\n${run.stdout.orEmpty()}\nstderr:\n${run.stderr.orEmpty()}",
      )
      val stdout = getDevice().pullFileContents(DEVICE_STDOUT) ?: ""
      addTextLog("${trace}_stdout", stdout)
      renderer = RENDERER_REGEX.find(stdout)?.groupValues?.get(1)?.trim()
      val output =
        listOf(tail(run.stdout), tail(run.stderr), tail(stdout))
          .filter { it.isNotEmpty() }
          .joinToString("\n")
      if (run.status != CommandStatus.SUCCESS) {
        shell("am force-stop $PACKAGE")
        val reason =
          if (run.status == CommandStatus.TIMED_OUT) "Timed out after ${traceTimeout}s"
          else "am instrument ${run.status} (exit code ${run.exitCode})"
        return result(Status.CRASH, "$reason\n$output")
      }
      if (!stdout.contains(GTEST_PASSED)) {
        return when {
          stdout.contains("[  SKIPPED ]") -> result(Status.ERROR, "The trace was skipped\n$output")
          stdout.isBlank() ->
            result(Status.CRASH, "The replay produced no output, it likely crashed\n$output")
          else -> result(Status.CRASH, "The replay failed\n$output")
        }
      }

      val screenshot =
        getDevice().pullFile("$DEVICE_SCREENSHOT_DIR/angle_vulkan_offscreen_$trace.png")
          ?: return result(Status.ERROR, "The replay passed but saved no screenshot")
      try {
        addPngLog("${trace}_actual", screenshot.readBytes())
        val actual =
          ImageIO.read(screenshot) ?: return result(Status.ERROR, "Unreadable screenshot")
        if (actual.width != width || actual.height != height) {
          return result(
            Status.FAIL,
            "The screenshot is ${actual.width}x${actual.height} instead of the trace size $size",
          )
        }
        if (screenshotOutputDir.isNotEmpty()) {
          val outputDir = File(screenshotOutputDir)
          outputDir.mkdirs()
          screenshot.copyTo(File(outputDir, goldenPng.name), overwrite = true)
        }
        if (!goldenPng.isFile) {
          return result(Status.ERROR, "Missing ${goldenPng.absolutePath}")
        }
        val expected =
          ImageIO.read(goldenPng)
            ?: return result(Status.ERROR, "Unreadable golden image ${goldenPng.absolutePath}")
        if (expected.width != width || expected.height != height) {
          return result(
            Status.ERROR,
            "The golden image is ${expected.width}x${expected.height} " +
              "instead of the trace size $size",
          )
        }
        val comparison = comparator.compare(actual, expected)
        if (comparison.differentPixels > 0) {
          addPngLog("${trace}_diff", encodePng(comparator.diffImage(expected, comparison)))
        }
        if (!comparison.passed) {
          addPngLog("${trace}_golden", goldenPng.readBytes())
          return result(Status.FAIL, "${comparison.failure}: $comparison", comparison)
        }
        return result(Status.PASS, comparison.toString(), comparison)
      } finally {
        screenshot.delete()
      }
    } finally {
      shell("rm -rf $deviceTraceDir")
    }
  }

  private fun instrumentCommand(trace: String): String {
    val flags =
      listOf(
          "--gtest_filter=TraceTest.$trace",
          "--use-angle=vulkan",
          // Replay a single frame into an offscreen framebuffer of the trace's own size, so the
          // screenshot neither depends on the display size nor has any animation.
          "--offscreen",
          "--max-steps-performed 1",
          "--screenshot-frame 1",
          "--screenshot-dir $DEVICE_SCREENSHOT_DIR",
          "--verbose",
        )
        .joinToString(" ")
    // Single quotes: executeShellV2Command tokenizes the command and strips double quotes before
    // adb joins the arguments again, which would pass each flag to `am` as a separate option.
    return "am instrument -w " +
      "-e org.chromium.native_test.NativeTest.CommandLineFlags '$flags' " +
      "-e org.chromium.native_test.NativeTestInstrumentationTestRunner.ShardNanoTimeout " +
      "${TimeUnit.SECONDS.toNanos(traceTimeout)} " +
      "-e org.chromium.native_test.NativeTestInstrumentationTestRunner.NativeTestActivity " +
      "$ACTIVITY " +
      "-e org.chromium.native_test.NativeTestInstrumentationTestRunner.StdoutFile " +
      "$DEVICE_STDOUT " +
      "$PACKAGE/$RUNNER"
  }

  private fun shell(command: String): String = getDevice().executeShellCommand(command)

  private fun tail(text: String?, lines: Int = 20): String =
    text.orEmpty().trim().lines().takeLast(lines).joinToString("\n")

  private fun encodePng(image: BufferedImage): ByteArray =
    ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()

  private fun addPngLog(name: String, png: ByteArray) {
    logs.addTestLog(name, LogDataType.PNG, ByteArrayInputStreamSource(png))
  }

  private fun addTextLog(name: String, content: String) {
    if (content.isNotEmpty()) {
      logs.addTestLog(
        name,
        LogDataType.TEXT,
        ByteArrayInputStreamSource(content.toByteArray(Charsets.UTF_8)),
      )
    }
  }
}
