package com.android.tools.e2etests.memtestvulkan

import com.android.ddmlib.Log.LogLevel
import com.android.tradefed.config.Option
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestLogData
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test
import com.android.tradefed.util.CommandStatus
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs GpuZelenograd `memtest_vulkan` on the device for [durationSeconds] (default 60s) and
 * verifies that it completes without crashing or reporting memory/GPU errors.
 */
@RunWith(DeviceJUnit4ClassRunner::class)
public class MemtestVulkanTest : BaseHostJUnit4Test() {
  @Option(
    name = "memtest_vulkan_dir",
    description = "Directory containing <abi>/memtest_vulkan prebuilt binaries",
  )
  private var memtestVulkanDir: String = ""

  @Option(
    name = "duration_seconds",
    description = "Duration in seconds to run memtest_vulkan before interrupting it",
  )
  private var durationSeconds: Long = 60

  @get:Rule public var logs: TestLogData = TestLogData()

  companion object {
    private const val BINARY_NAME = "memtest_vulkan"
    private const val DEVICE_DIR = "/data/local/tmp/memtest_vulkan"
    private const val DEVICE_BIN = "$DEVICE_DIR/$BINARY_NAME"
    private const val DEVICE_LOG = "$DEVICE_DIR/memtest_vulkan.log"
    // Toybox `timeout` exits with 124 when the command runs for the full duration and exits on
    // the timeout signal (SIGINT).
    private const val TIMEOUT_EXIT_CODE = 124
    private const val SHELL_GRACE_SECONDS = 30L
    private val SUPPORTED_ABIS = setOf("x86_64", "arm64-v8a")
    private val FAILURE_MARKERS =
      listOf(
        "Error found.",
        "LAST ERROR",
        "ERRORS FOUND",
        "early exit during init",
        "failed due to runtime error",
        "runtime error occured",
        "Runtime error:",
        "Subprocess testing method failed",
        "Unexpected code",
        "exited for no reason",
        "panicked at",
        "CANNOT LINK EXECUTABLE",
        "Segmentation fault",
        "Aborted",
      )
  }

  @Test
  fun testMemtestVulkan() {
    val apiLevel = getDevice().apiLevel
    Assume.assumeTrue(
      "Skipping MemtestVulkanTest on API $apiLevel: Vulkan on goldfish_gpu requires API >= 31",
      apiLevel >= 31,
    )

    Assert.assertTrue(
      "duration_seconds must be positive, got $durationSeconds",
      durationSeconds > 0,
    )
    Assert.assertTrue(
      "The memtest_vulkan directory was not provided via " +
        "--module-arg MemtestVulkanTest:set-option:memtest_vulkan_dir:<dir>",
      memtestVulkanDir.isNotEmpty(),
    )

    val abiListRaw = shell("getprop ro.product.cpu.abilist").trim()
    val deviceAbis = abiListRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val targetAbi = deviceAbis.firstOrNull { it in SUPPORTED_ABIS }
    Assume.assumeTrue(
      "Skipping MemtestVulkanTest: device ABIs ($abiListRaw) do not include any of $SUPPORTED_ABIS",
      targetAbi != null,
    )

    val rootDir = File(memtestVulkanDir)
    val localBinary = File(File(rootDir, targetAbi!!), BINARY_NAME)
    Assert.assertTrue(
      "Missing prebuilt binary for ABI $targetAbi at ${localBinary.absolutePath}",
      localBinary.isFile,
    )

    shell("rm -rf $DEVICE_DIR && mkdir -p $DEVICE_DIR")
    try {
      Assert.assertTrue(
        "Failed to push ${localBinary.absolutePath} to $DEVICE_BIN",
        getDevice().pushFile(localBinary, DEVICE_BIN),
      )
      shell("chmod 755 $DEVICE_BIN")
      shell("logcat -b all -c")

      // memtest_vulkan runs continuously until interrupted by Ctrl+C (SIGINT). Using toybox
      // `timeout -s INT` runs it in its own process group for durationSeconds and sends SIGINT so
      // both worker and console processes print the final pass/fail summary cleanly.
      val command = "cd $DEVICE_DIR && timeout -s INT -k 10 $durationSeconds ./$BINARY_NAME"
      CLog.logAndDisplay(
        LogLevel.INFO,
        "Running memtest_vulkan (%s) for %ds on %s",
        targetAbi,
        durationSeconds,
        getDevice().serialNumber,
      )
      val startNanos = System.nanoTime()
      val run =
        getDevice()
          .executeShellV2Command(
            command,
            durationSeconds + SHELL_GRACE_SECONDS,
            TimeUnit.SECONDS,
            0,
          )
      val elapsedSeconds = (System.nanoTime() - startNanos) / 1e9

      val stdout = run.stdout.orEmpty()
      val stderr = run.stderr.orEmpty()
      val deviceLog = getDevice().pullFileContents(DEVICE_LOG).orEmpty()
      val crashLog = shell("logcat -d -b crash")
      val fatalLog = shell("logcat -d -s libc:F DEBUG:F")

      addTextLog(
        "memtest_vulkan_output",
        "$ $command\nexitCode=${run.exitCode} status=${run.status} " +
          String.format("elapsed=%.2fs\n\nstdout:\n%s\nstderr:\n%s", elapsedSeconds, stdout, stderr),
      )
      addTextLog("memtest_vulkan_log", deviceLog)
      if (crashLog.contains(BINARY_NAME) || fatalLog.contains(BINARY_NAME)) {
        addTextLog("memtest_vulkan_crash_logcat", "$crashLog\n$fatalLog")
      }

      val combinedOutput =
        listOf(stdout, stderr, deviceLog).filter { it.isNotBlank() }.joinToString("\n")
      CLog.logAndDisplay(LogLevel.INFO, "memtest_vulkan output:\n%s", combinedOutput)

      if (crashLog.contains(BINARY_NAME) || fatalLog.contains(BINARY_NAME)) {
        Assert.fail(
          "memtest_vulkan crashed on device (native tombstone detected):\n" +
            "--- logcat crash ---\n$crashLog\n" +
            "--- logcat fatal ---\n$fatalLog\n" +
            "--- output ---\n$combinedOutput"
        )
      }

      val matchedFailure = FAILURE_MARKERS.firstOrNull { combinedOutput.contains(it) }
      if (matchedFailure != null) {
        Assert.fail(
          "memtest_vulkan reported failure ('$matchedFailure') after " +
            String.format("%.2fs", elapsedSeconds) +
            " (exitCode=${run.exitCode}):\n$combinedOutput"
        )
      }

      if (run.status == CommandStatus.TIMED_OUT || run.status == CommandStatus.EXCEPTION) {
        Assert.fail(
          "Shell command failed to complete cleanly (status=${run.status}, " +
            String.format("elapsed=%.2fs", elapsedSeconds) +
            "):\n$combinedOutput"
        )
      }

      Assert.assertEquals(
        "Expected memtest_vulkan to run for the full ${durationSeconds}s until interrupted by " +
          "timeout (exit code $TIMEOUT_EXIT_CODE), but got exit code ${run.exitCode} after " +
          String.format("%.2fs", elapsedSeconds) +
          ":\n$combinedOutput",
        TIMEOUT_EXIT_CODE,
        run.exitCode ?: -1,
      )

      Assert.assertTrue(
        "memtest_vulkan did not start its standard test loop:\n$combinedOutput",
        combinedOutput.contains("Standard 5-minute test of "),
      )
      Assert.assertTrue(
        "memtest_vulkan did not report 'NO ERRORS' iterations:\n$combinedOutput",
        combinedOutput.contains("NO ERRORS"),
      )
      Assert.assertTrue(
        "memtest_vulkan did not print final PASS summary:\n$combinedOutput",
        combinedOutput.contains("memtest_vulkan: no any errors, testing PASSed."),
      )
    } finally {
      runCatching { shell("rm -rf $DEVICE_DIR") }
    }
  }

  private fun shell(command: String): String = getDevice().executeShellCommand(command)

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
