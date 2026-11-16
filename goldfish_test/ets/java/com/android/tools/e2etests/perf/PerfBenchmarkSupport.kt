/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.tools.e2etests.perf

import com.android.tools.testlib.emu.findEmulator
import com.android.tools.testlib.perf.HostFootprint
import com.android.tools.testlib.perf.HostFootprintSampler
import com.android.tools.testlib.perf.PerfParsers
import com.android.tradefed.device.ITestDevice
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestLogData
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestMetrics
import com.android.tradefed.util.CommandStatus
import java.io.IOException
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
import org.junit.Assert

internal object PerfBenchmarkSupport {
  // TODO(b/534743356): Serve a bundled static copy of WebGL Aquarium locally via SimpleFileServer.
  const val DEFAULT_AQUARIUM_URL = "https://webglsamples.org/aquarium/aquarium.html?numFish={fish}"
  const val DEFAULT_CHROME_PACKAGE = "com.android.chrome"

  fun appFilesDir(packageName: String): String =
    "/storage/emulated/0/Android/data/$packageName/files"

  fun resolveBundleDir(optionValue: String): Path {
    val explicit =
      optionValue.trim().ifEmpty {
        System.getenv("PERF_BUNDLE_DIR")?.trim()?.takeIf { it.isNotEmpty() }
          ?: System.getenv("EMU_PERF_BUNDLE_DIR")?.trim()?.takeIf { it.isNotEmpty() }
          ?: Paths.get(System.getProperty("user.home"), "builds", "apps").toString()
      }
    return Paths.get(explicit)
  }

  fun hostOsLabel(): String {
    val osName = (System.getProperty("os.name") ?: "").lowercase(Locale.US)
    return when {
      "mac" in osName || "darwin" in osName -> "darwin"
      "win" in osName -> "windows"
      else -> "linux"
    }
  }

  /**
   * Prepares the emulator device before running benchmarks:
   * raises Tradefed's adb command timeout for multi-GB bundle pushes, marks Setup Wizard complete,
   * disables background Play Store / ConfigUpdater auto-updates so Dynamite module updates
   * (`measurement.dynamite`) do not force-restart benchmark apps mid-run, suppresses
   * system/ANR/error dialogs, and enables 16KB compatibility properties.
   */
  fun prepareDevice(device: ITestDevice) {
    device.options.adbCommandTimeout =
      maxOf(device.options.adbCommandTimeout, TimeUnit.MINUTES.toMillis(15))
    val cmds =
      listOf(
        "settings put global device_provisioned 1",
        "settings put secure user_setup_complete 1",
        "pm disable-user --user 0 com.android.vending",
        "pm disable-user --user 0 com.google.android.configupdater",
        "am force-stop com.android.vending",
        "am force-stop com.google.android.configupdater",
        "settings put global hide_error_dialogs 1",
        "settings put secure anr_show_background 0",
        "settings put global policy_control immersive.full=*",
        "setprop persist.sys.compat.enable_16kb 1",
      )
    for (cmd in cmds) {
      runCatching { shellQuiet(device, cmd, timeoutSec = 15) }
    }
  }

  private fun probeShell(device: ITestDevice, command: String, timeoutSec: Long = 15): String? {
    val res =
      runCatching { device.executeShellV2Command(command, timeoutSec, TimeUnit.SECONDS, 0) }
        .onFailure { err ->
          CLog.w("Guest GPU health probe '%s' threw exception: %s", command, err.message)
        }
        .getOrNull() ?: return null
    if (res.status != CommandStatus.SUCCESS) {
      CLog.w(
        "Guest GPU health probe '%s' inconclusive (status=%s, rc=%s)",
        command,
        res.status,
        res.exitCode,
      )
      return null
    }
    return res.stdout ?: ""
  }

  /**
   * Probes whether the guest `system_server` and `SurfaceFlinger` GLES/Vulkan stack are alive.
   *
   * Retries once after 3s if the first attempt is inconclusive or reports an unhealthy state, and
   * only returns a failure reason when the second attempt succeeds and still reports unhealthy.
   */
  fun checkGuestGpuHealthy(device: ITestDevice): String? {
    for (attempt in 1..2) {
      val bootCompleted = probeShell(device, "getprop sys.boot_completed")
      val systemServerPid = probeShell(device, "pidof system_server || true")
      val sfOut =
        probeShell(
          device,
          "dumpsys SurfaceFlinger | grep -E 'GLES:|Vulkan device initialized:' || true",
        )
      if (bootCompleted != null && systemServerPid != null && sfOut != null) {
        val preliminary =
          PerfParsers.evaluateGuestGpuHealth(
            bootCompleted = bootCompleted,
            systemServerPidOut = systemServerPid,
            surfaceFlingerGlesOut = sfOut,
          )
        if (preliminary == null) return null
        if (attempt == 2) {
          val angleErrors =
            probeShell(
              device,
              "logcat -d -s libEGL:E ANGLE:E | grep -c 'Display::initialize error' || true",
            ) ?: ""
          return PerfParsers.evaluateGuestGpuHealth(
            bootCompleted = bootCompleted,
            systemServerPidOut = systemServerPid,
            surfaceFlingerGlesOut = sfOut,
            angleInitErrorCountOut = angleErrors,
          )
        }
        CLog.w(
          "Guest GPU health probe attempt 1 reported unhealthy (%s); re-probing in 3s...",
          preliminary,
        )
      } else if (attempt == 1) {
        CLog.w("Guest GPU health probe attempt 1 was inconclusive; retrying in 3s...")
      }
      if (attempt == 1) {
        Thread.sleep(3_000L)
      }
    }
    CLog.w("Guest GPU health probes were inconclusive after retry; proceeding as healthy.")
    return null
  }

  fun shellQuiet(device: ITestDevice, command: String, timeoutSec: Long = 60): String {
    val res = device.executeShellV2Command(command, timeoutSec, TimeUnit.SECONDS, 0)
    return res.stdout ?: ""
  }

  fun shellChecked(device: ITestDevice, command: String, timeoutSec: Long = 60): String {
    val res = device.executeShellV2Command(command, timeoutSec, TimeUnit.SECONDS, 0)
    if (res.status != CommandStatus.SUCCESS || (res.exitCode ?: -1) != 0) {
      val detail = (res.stderr ?: "").ifBlank { res.stdout ?: "" }.takeLast(500)
      throw RuntimeException(
        "adb shell '$command' failed (status=${res.status}, rc=${res.exitCode}): $detail"
      )
    }
    return res.stdout ?: ""
  }

  fun isPackageInstalled(device: ITestDevice, packageName: String): Boolean {
    val out = shellQuiet(device, "pm path '$packageName'", 20)
    return out.lines().any { it.trim().startsWith("package:") }
  }

  fun grantManageExternalStorage(device: ITestDevice, packageName: String) {
    runCatching {
      shellQuiet(device, "appops set --uid $packageName MANAGE_EXTERNAL_STORAGE allow", 20)
    }
  }

  fun requireFreeSpace(device: ITestDevice, minGb: Double, mount: String = "/data") {
    val out = shellQuiet(device, "df $mount", 30)
    val availKb = PerfParsers.parseDfAvailableKb(out, mount)
    if (availKb == null) {
      CLog.w("Could not determine free space on %s, continuing.", mount)
      return
    }
    val requiredKb = minGb * 1024.0 * 1024.0
    if (availKb < requiredKb) {
      val availGb = availKb / (1024.0 * 1024.0)
      throw RuntimeException(
        String.format(
          Locale.US,
          "Not enough free space on %s: %.1f GB available, %.1f GB required. Use a bigger userdata partition (-partition-size) or a fresh AVD.",
          mount,
          availGb,
          minGb,
        )
      )
    }
  }

  fun pushTreeDereferenced(
    device: ITestDevice,
    source: Path,
    destParent: String,
  ) {
    val remoteTarget = "$destParent/${source.fileName}"
    shellChecked(device, "rm -rf '$remoteTarget' && mkdir -p '$destParent'", timeoutSec = 60)
    val hasSymlinks =
      Files.walk(source).use { stream -> stream.anyMatch { Files.isSymbolicLink(it) } }
    // Note: adb's do_sync_push copies a source directory as a child of an existing destination
    // directory (`<dst>/<src.fileName>`). Because precreateRemoteDirs creates `remoteTarget`
    // (`$destParent/${source.fileName}`) ahead of time, we pass `destParent` to device.pushFile
    // so adb writes directly into `remoteTarget` rather than nesting `remoteTarget/${source.fileName}`.
    if (!hasSymlinks) {
      precreateRemoteDirs(device, source, remoteTarget)
      CLog.i("Pushing directory %s -> %s (via parent %s)", source, remoteTarget, destParent)
      Assert.assertTrue(
        "Failed to push $source -> $remoteTarget (destParent=$destParent)",
        device.pushFile(source.toFile(), destParent),
      )
      return
    }

    val tmpStage = Files.createTempDirectory("perf_push_")
    try {
      val staged = tmpStage.resolve(source.fileName)
      CLog.i("Copying %s -> %s (resolving symlinks) before pushing", source, staged)
      copyTreeDereferenced(source, staged)
      precreateRemoteDirs(device, staged, remoteTarget)
      CLog.i("Pushing staged directory %s -> %s (via parent %s)", staged, remoteTarget, destParent)
      Assert.assertTrue(
        "Failed to push $staged -> $remoteTarget (destParent=$destParent)",
        device.pushFile(staged.toFile(), destParent),
      )
    } finally {
      tmpStage.toFile().deleteRecursively()
    }
  }

  private fun precreateRemoteDirs(device: ITestDevice, localRoot: Path, remoteTarget: String) {
    val dirs = PerfParsers.remoteDirsForTree(localRoot, remoteTarget)
    val cmds = PerfParsers.chunkShellMkdirCommands(dirs)
    CLog.i(
      "Pre-creating %d remote directories under %s (%d mkdir batch(es))",
      dirs.size,
      remoteTarget,
      cmds.size,
    )
    for (cmd in cmds) {
      shellChecked(device, cmd, timeoutSec = 60)
    }
  }

  private fun copyTreeDereferenced(source: Path, dest: Path) {
    Files.walkFileTree(
      source,
      setOf(java.nio.file.FileVisitOption.FOLLOW_LINKS),
      Int.MAX_VALUE,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
          val rel = source.relativize(dir)
          Files.createDirectories(dest.resolve(rel))
          return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          val rel = source.relativize(file)
          val target = dest.resolve(rel)
          Files.createDirectories(target.parent)
          Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
          throw exc
        }
      },
    )
  }

  fun fixAppDataPerms(device: ITestDevice, packageName: String, relative: String = "data") {
    val base = appFilesDir(packageName)
    val target = if (relative.isBlank()) base else "$base/$relative"
    shellChecked(
      device,
      "chown -R \$(stat -c %U '$base'):ext_data_rw '$target' 2>/dev/null || true; " +
        "chmod -R a+rwX '$target' 2>/dev/null || true",
      timeoutSec = 600,
    )
    verifyAppDataPerms(device, target)
  }

  fun verifyAppDataPerms(device: ITestDevice, target: String) {
    val fmt = PerfParsers.STAT_FORMAT
    val out =
      shellQuiet(
        device,
        "stat -c '$fmt' '$target'; " +
          "if [ -d '$target' ]; then f=\$(find '$target' -type f 2>/dev/null | head -n 1); " +
          "[ -n \"\$f\" ] && stat -c '$fmt' \"\$f\"; fi",
        timeoutSec = 120,
      )
    val entries = PerfParsers.parseStatLines(out)
    CLog.i("Pushed data permissions under %s: %s", target, out.trim().replace("\n", " | "))
    if (entries.isEmpty()) {
      throw RuntimeException("Could not stat pushed data at $target: ${out.trim()}")
    }
    val problems = PerfParsers.insufficientAppPerms(entries)
    if (problems.isNotEmpty()) {
      throw RuntimeException(
        "Pushed data under $target is not accessible for the app: ${problems.joinToString("; ")}. " +
          "The app needs group/other rw (rwx for directories) since files are owned by shell."
      )
    }
  }

  fun prepareLogcat(device: ITestDevice, size: String = "16M") {
    shellQuiet(device, "logcat -c", timeoutSec = 30)
    shellQuiet(device, "logcat -G $size", timeoutSec = 30)
  }

  /** Runs `adb logcat -d` quietly (never echoing contents to Tradefed host logs). */
  fun logcatDumpQuiet(
    device: ITestDevice,
    tags: List<String>? = null,
    timeoutSec: Long = 60,
  ): String {
    val args = mutableListOf("logcat", "-d")
    if (!tags.isNullOrEmpty()) {
      args.add("-s")
      for (tag in tags) {
        args.add("$tag:*")
      }
    }
    val res = device.executeAdbV2Command(timeoutSec * 1000L, *args.toTypedArray())
    return res.stdout ?: ""
  }

  fun logcatContains(
    device: ITestDevice,
    needle: String,
    tags: List<String>? = null,
  ): Boolean {
    val dump = logcatDumpQuiet(device, tags = tags)
    return PerfParsers.logcatHasMarker(dump, needle, tags)
  }

  fun waitForFocus(
    device: ITestDevice,
    packageName: String,
    timeoutSec: Long = 90L,
    pollMs: Long = 2_000L,
  ): Boolean {
    val deadline = System.currentTimeMillis() + timeoutSec * 1000L
    var lastFocus = ""
    while (System.currentTimeMillis() < deadline) {
      lastFocus = shellQuiet(device, "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", 20)
      if (packageName in lastFocus) return true
      Thread.sleep(pollMs)
    }
    CLog.w("%s did not gain focus within %ds; last focus: %s", packageName, timeoutSec, lastFocus)
    return false
  }

  fun sampleGuestState(device: ITestDevice): HostFootprint.GuestSample {
    val meminfo = shellQuiet(device, "cat /proc/meminfo", timeoutSec = 10)
    val memMb = PerfParsers.parseMeminfoAvailableMb(meminfo)
    return HostFootprint.GuestSample(memAvailableMb = memMb, surfaceflingerFds = null)
  }

  fun captureScreenshot(device: ITestDevice, logs: TestLogData, tag: String) {
    runCatching {
        val shot = device.getScreenshot()
        if (shot != null) {
          logs.addTestLog("${tag}_screenshot", LogDataType.PNG, shot)
        }
      }
      .onFailure { err -> CLog.w("Screenshot '%s' failed: %s", tag, err.message) }
  }

  fun hostName(): String {
    return runCatching {
        InetAddress.getLocalHost()
          .hostName
          ?.trim()
          ?.lowercase(Locale.US)
          ?.takeIf { it.isNotEmpty() }
          ?: "unknown"
      }
      .getOrDefault("unknown")
  }

  /**
   * Collects `result_Info*` tags for Tradefed metrics and `perf_metrics.json`. Note that
   * `result_InfoGuestRenderer` may embed driver versions, so `result_InfoHostGpu` is the stable
   * key for splitting series by GPU. `result_InfoHostEmulatorVersion` and
   * `result_InfoHostEmulatorBuildId` come from the discovery ini of the emulator matching the
   * device serial and are omitted when it (or the key) is missing.
   */
  fun collectInfoTags(device: ITestDevice, matrixRow: String): Map<String, String> {
    val tags = linkedMapOf<String, String>()
    val osVersion = (System.getProperty("os.version") ?: "unknown").trim().ifEmpty { "unknown" }
    val guestBuild =
      runCatching {
          device.getProperty("ro.build.display.id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: device.buildId?.trim()?.takeIf { it.isNotEmpty() }
            ?: "unknown"
        }
        .getOrDefault("unknown")
    val guestFingerprint =
      runCatching { device.getProperty("ro.build.fingerprint")?.trim().orEmpty() }
        .getOrDefault("")
    val guestApi = runCatching { device.apiLevel.toString() }.getOrDefault("unknown")
    val guestRenderer =
      runCatching {
          val sf =
            shellQuiet(
              device,
              "dumpsys SurfaceFlinger | grep -E 'GLES:|Vulkan device initialized:'",
              timeoutSec = 15,
            )
          PerfParsers.parseGuestRenderer(sf).take(200).ifEmpty { "unknown" }
        }
        .getOrDefault("unknown")
    val emuInfo =
      runCatching {
          findEmulator(device.serialNumber)?.let {
            PerfParsers.emulatorVersionInfoFromDiscovery(it.discoveryIni)
          }
        }
        .getOrNull()

    tags["result_InfoHostOs"] = hostOsLabel()
    tags["result_InfoHostBuild"] = osVersion
    tags["result_InfoHostName"] = hostName()
    tags["result_InfoHostGpu"] = HostFootprint.sampleHostGpu().take(200).ifEmpty { "unknown" }
    if (emuInfo != null) {
      if (emuInfo.version.isNotEmpty()) {
        tags["result_InfoHostEmulatorVersion"] = emuInfo.version
      }
      if (emuInfo.buildId.isNotEmpty()) {
        tags["result_InfoHostEmulatorBuildId"] = emuInfo.buildId
      }
    }
    tags["result_InfoGuestBuild"] = guestBuild
    if (guestFingerprint.isNotEmpty()) {
      tags["result_InfoGuestFingerprint"] = guestFingerprint
    }
    tags["result_InfoGuestApi"] = guestApi
    tags["result_InfoGuestRenderer"] = guestRenderer
    tags["result_InfoMatrixRow"] = matrixRow.trim().ifEmpty { "local" }

    // Retain HostGpuRenderer in perf_metrics.json info block for backward compatibility.
    if (guestRenderer != "unknown") {
      tags["HostGpuRenderer"] = guestRenderer
    }
    return tags
  }

  fun formatMetricValue(value: Any): String {
    return when (value) {
      is Double -> {
        if (value == value.roundToLong().toDouble() && kotlin.math.abs(value) < 1e15) {
          value.roundToLong().toString()
        } else {
          String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
        }
      }
      is Float -> formatMetricValue(value.toDouble())
      else -> value.toString()
    }
  }

  /**
   * Executes [block] wrapped with quiescent baseline, 2s background peak footprint sampling,
   * guest `/proc/meminfo`, `result_Info*` emission, and `perf_metrics.json` attachment. Emits
   * collected metrics and logs in `finally` before returning or rethrowing so Tradefed receives
   * metrics even on assertion failure.
   */
  fun runWithTelemetry(
    device: ITestDevice,
    metricsRule: TestMetrics,
    logsRule: TestLogData,
    prefix: String,
    slug: String,
    perfLabel: String,
    secretToRedact: String = "",
    cleanup: () -> Unit = {},
    block: () -> Map<String, Number>,
  ) {
    val qemuPid = findEmulator(device.serialNumber)!!.pid.toInt()
    val allTags = collectInfoTags(device, perfLabel)
    val sampler =
      HostFootprintSampler(
        pid = qemuPid,
        intervalMs = 2_000L,
        guestSampler = { sampleGuestState(device) },
      )

    sampler.baseline()
    sampler.startPeakSampling()
    val startedMs = System.currentTimeMillis()
    val numericMetrics = linkedMapOf<String, Any?>()
    var wallS: Double? = null
    try {
      val benchMetrics = block()
      wallS = (System.currentTimeMillis() - startedMs) / 1000.0
      numericMetrics.putAll(benchMetrics)
    } finally {
      sampler.stopPeakSampling()
      runCatching { cleanup() }.onFailure { err ->
        CLog.w("Cleanup for %s skipped (%s)", prefix, err.message)
      }
      runCatching {
        sampler.postClose()
        numericMetrics.putAll(sampler.metrics(prefix))
      }.onFailure { err ->
        CLog.w("Post-close footprint failed for %s: %s", prefix, err.message)
      }

      val docMetrics = linkedMapOf<String, Any?>()
      docMetrics.putAll(numericMetrics)
      val infoOnly = linkedMapOf<String, String>()
      for ((k, v) in allTags) {
        if (k.startsWith(PerfParsers.INFO_PREFIX)) {
          docMetrics[k] = v
        } else {
          infoOnly[k] = v
        }
      }

      // Emit validated metrics + Info tags to Tradefed TestMetrics.
      for ((k, v) in TreeMap(docMetrics)) {
        runCatching {
          val validated = PerfParsers.validateMetric(k, v)
          metricsRule.addTestMetric(k, formatMetricValue(validated))
        }.onFailure { err ->
          CLog.w("Skipping invalid metric %s=%s: %s", k, v, err.message)
        }
      }

      // Attach perf_metrics.json artifact.
      runCatching {
        val doc =
          PerfParsers.buildMetricsDocument(
            test = prefix,
            platform = allTags["result_InfoHostOs"] ?: hostOsLabel(),
            hostBuild = allTags["result_InfoHostBuild"] ?: "unknown",
            guestBuild = allTags["result_InfoGuestBuild"] ?: "unknown",
            metrics = docMetrics,
            info = infoOnly,
            durationS = wallS,
          )
        val json = PerfParsers.perfMetricsToJson(doc)
        val scrubbed = PerfParsers.redactSecret(json, secretToRedact)
        logsRule.addTestLog(
          "${slug}_perf_metrics",
          LogDataType.TEXT,
          ByteArrayInputStreamSource(scrubbed.toByteArray(StandardCharsets.UTF_8)),
        )
      }.onFailure { err ->
        CLog.w("Could not build perf_metrics.json for %s: %s", prefix, err.message)
      }
    }

    // Verify emulator is still online after the benchmark finishes cleanly.
    val echo = runCatching { shellQuiet(device, "echo alive", timeoutSec = 15).trim() }.getOrDefault("")
    Assert.assertTrue("The emulator became unresponsive during $prefix", "alive" in echo)
  }
}
