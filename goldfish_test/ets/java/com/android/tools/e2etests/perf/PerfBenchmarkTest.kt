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

import com.android.tools.testlib.cdp.Cdp
import com.android.tools.testlib.perf.PerfParsers
import com.android.tradefed.config.Option
import com.android.tradefed.log.LogUtil.CLog
import com.android.tradefed.result.ByteArrayInputStreamSource
import com.android.tradefed.result.LogDataType
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestLogData
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner.TestMetrics
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Host-driven graphics performance benchmark suite for the Android Emulator.
 *
 * Replaces the deprecated pytest perf benchmarks with native ETS Tradefed tests:
 * - 3DMark Wild Life / Wild Life Unlimited
 * - GFXBench 5 Vulkan (High, High Offscreen, Normal, Normal Offscreen)
 * - WebGL Aquarium (Chrome 1k and 10k fish via Chrome DevTools Protocol)
 *
 * Every test captures host RSS/FD footprint, guest MemAvailable/SurfaceFlinger FDs,
 * `result_Info*` tags, and attaches `perf_metrics.json`. Pass
 * `--module-arg PerfBenchmarkTest:set-option:benchmark_timeout_scale:4.0` to scale benchmark
 * run and focus timeouts when running on software rendering (`-gpu lavapipe`).
 */
@RunWith(DeviceJUnit4ClassRunner::class)
class PerfBenchmarkTest : BaseHostJUnit4Test() {

  @get:Rule val metricsRule = TestMetrics()
  @get:Rule val logsRule = TestLogData()

  @Option(
    name = "perf_bundle_dir",
    description =
      "Directory containing 3dmark/ and gfxbench/ benchmark bundles. Defaults to \$PERF_BUNDLE_DIR or \$EMU_PERF_BUNDLE_DIR.",
  )
  private var mPerfBundleDir: String = ""

  @Option(
    name = "perf_label",
    description = "Matrix row identifier emitted as result_InfoMatrixRow.",
  )
  private var mPerfLabel: String = "local"

  @Option(
    name = "aquarium_url",
    description = "WebGL Aquarium URL template containing {fish} placeholder.",
  )
  private var mAquariumUrl: String = PerfBenchmarkSupport.DEFAULT_AQUARIUM_URL

  @Option(
    name = "chrome_package",
    description = "Chrome package name used for WebGL Aquarium.",
  )
  private var mChromePackage: String = PerfBenchmarkSupport.DEFAULT_CHROME_PACKAGE

  @Option(
    name = "benchmark_timeout_scale",
    description =
      "Multiplier applied to benchmark run/focus timeouts (e.g. 4.0 for lavapipe software rendering).",
  )
  private var mTimeoutScale: Double = 1.0

  private fun scaled(seconds: Long): Long =
    (seconds * mTimeoutScale).toLong().coerceIn(seconds, seconds * 100L)

  @Before
  fun setUpDevice() {
    PerfBenchmarkSupport.prepareDevice(device)
    val cacheKey = "${device.serialNumber}|$mPerfLabel"
    val health =
      sHealthByDeviceLabel.computeIfAbsent(cacheKey) {
        val reason = PerfBenchmarkSupport.checkGuestGpuHealthy(device)
        val tags =
          if (reason != null) {
            runCatching { PerfBenchmarkSupport.collectInfoTags(device, mPerfLabel) }
              .getOrDefault(emptyMap())
          } else {
            emptyMap()
          }
        GpuHealth(reason = reason, infoTags = tags)
      }
    if (health.reason != null) {
      for ((k, v) in health.infoTags) {
        if (k.startsWith(PerfParsers.INFO_PREFIX)) {
          runCatching {
              val validated = PerfParsers.validateMetric(k, v)
              metricsRule.addTestMetric(k, PerfBenchmarkSupport.formatMetricValue(validated))
            }
            .onFailure { err ->
              CLog.w("Skipping invalid info metric %s=%s on fail-fast path: %s", k, v, err.message)
            }
        }
      }
      Assert.fail("Guest GPU stack unusable: ${health.reason}; failing benchmarks on this host.")
    }
  }

  // -------------------------------------------------------------------------
  // 3DMark Wild Life benchmarks
  // -------------------------------------------------------------------------

  @Test
  fun test3dMarkWildLife() {
    run3dMarkBenchmark(scene = "WildLife", xmlFileName = "benchmark_WildLife.xml")
  }

  @Test
  fun test3dMarkWildLifeUnlimited() {
    run3dMarkBenchmark(
      scene = "WildLifeUnlimited",
      xmlFileName = "benchmark_WildLifeUnlimited.xml",
    )
  }

  private fun find3dmarkLicenseKey(bundleDir: Path): String {
    val envKey = System.getenv(THREEDMARK_LICENSE_ENV)?.trim().orEmpty()
    if (envKey.isNotEmpty()) {
      CLog.i("3DMark license key taken from \$%s", THREEDMARK_LICENSE_ENV)
      return envKey
    }
    val candidates =
      listOf(
        bundleDir.resolve("3dmark").resolve("key.txt"),
        Paths.get(System.getProperty("user.home"), "emu-perf-bundle", "3dmark", "key.txt"),
      )
    for (candidate in candidates) {
      if (Files.isRegularFile(candidate)) {
        val text = Files.readString(candidate, StandardCharsets.UTF_8).trim()
        if (text.isNotEmpty()) {
          CLog.i("3DMark license key taken from %s", candidate)
          return text
        }
      }
    }
    return ""
  }

  private fun ensure3dMarkReady(bundleDir: Path): Boolean {
    val threedmarkDir = bundleDir.resolve("3dmark")
    val apkPath = threedmarkDir.resolve(THREEDMARK_APK)
    val dlcPath = threedmarkDir.resolve(THREEDMARK_DLC)

    if (!PerfBenchmarkSupport.isPackageInstalled(device, THREEDMARK_PACKAGE)) {
      Assume.assumeTrue("3DMark APK not found at $apkPath", Files.isRegularFile(apkPath))
      CLog.i("Installing 3DMark APK from %s", apkPath)
      val err = device.installPackage(apkPath.toFile(), true, "-t", "-g")
      Assert.assertNull("Failed to install 3DMark APK: $err", err)
    }
    PerfBenchmarkSupport.grantManageExternalStorage(device, THREEDMARK_PACKAGE)

    val filesDir = PerfBenchmarkSupport.appFilesDir(THREEDMARK_PACKAGE)
    val remoteDlc = "$filesDir/$THREEDMARK_DLC"
    val dlcMarker = "$filesDir/$DLC_MARKER_NAME"
    if (device.doesFileExist(dlcMarker)) {
      CLog.i("3DMark DLC already installed on device; skipping re-push.")
      if (device.doesFileExist(remoteDlc)) {
        PerfBenchmarkSupport.fixAppDataPerms(device, THREEDMARK_PACKAGE, THREEDMARK_DLC)
      }
      return true
    }

    Assume.assumeTrue("3DMark DLC not found at $dlcPath", Files.isRegularFile(dlcPath))
    PerfBenchmarkSupport.requireFreeSpace(device, THREEDMARK_REQUIRED_FREE_GB)
    PerfBenchmarkSupport.shellChecked(device, "mkdir -p '$filesDir'", timeoutSec = 30)
    val remoteDlcTmp = "$remoteDlc.tmp"
    if (!device.doesFileExist(remoteDlc)) {
      PerfBenchmarkSupport.shellQuiet(device, "rm -f '$remoteDlcTmp'", timeoutSec = 30)
      try {
        CLog.i("Pushing 3DMark DLC %s -> %s", dlcPath, remoteDlcTmp)
        Assert.assertTrue(
          "Failed to push $dlcPath -> $remoteDlcTmp",
          device.pushFile(dlcPath.toFile(), remoteDlcTmp),
        )
        PerfBenchmarkSupport.shellChecked(
          device,
          "mv '$remoteDlcTmp' '$remoteDlc'",
          timeoutSec = 60,
        )
      } catch (t: Throwable) {
        runCatching { PerfBenchmarkSupport.shellQuiet(device, "rm -f '$remoteDlcTmp'", 30) }
        throw t
      }
    }
    PerfBenchmarkSupport.fixAppDataPerms(device, THREEDMARK_PACKAGE, THREEDMARK_DLC)
    return false
  }

  private fun run3dMarkBenchmark(scene: String, xmlFileName: String) {
    val bundleDir = PerfBenchmarkSupport.resolveBundleDir(mPerfBundleDir)
    val xmlPath =
      bundleDir
        .resolve("3dmark")
        .resolve("3DMark_ADB_Automation_v27")
        .resolve("WildLife")
        .resolve(xmlFileName)
    Assume.assumeTrue("3DMark automation xml not found at $xmlPath", Files.isRegularFile(xmlPath))

    val licenseKey = find3dmarkLicenseKey(bundleDir)
    Assume.assumeTrue(
      "No 3DMark license key: set \$$THREEDMARK_LICENSE_ENV or provide ${bundleDir.resolve("3dmark/key.txt")}",
      licenseKey.isNotEmpty(),
    )

    val dlcInstalled = ensure3dMarkReady(bundleDir)
    val filesDir = PerfBenchmarkSupport.appFilesDir(THREEDMARK_PACKAGE)
    val remoteXml = "$filesDir/benchmark_run.xml"
    val dlcMarker = "$filesDir/$DLC_MARKER_NAME"
    val prefix = PerfParsers.camelCase("3DMark_$scene")
    val slug = "3dmark_${scene.lowercase(Locale.US)}"

    PerfBenchmarkSupport.runWithTelemetry(
      device = device,
      metricsRule = metricsRule,
      logsRule = logsRule,
      prefix = prefix,
      slug = slug,
      perfLabel = mPerfLabel,
      secretToRedact = licenseKey,
      cleanup = {
        PerfBenchmarkSupport.shellQuiet(device, "rm -f '$remoteXml'", timeoutSec = 20)
        PerfBenchmarkSupport.shellQuiet(device, "am force-stop $THREEDMARK_PACKAGE", timeoutSec = 20)
      },
    ) {
      PerfBenchmarkSupport.shellQuiet(device, "am force-stop $THREEDMARK_PACKAGE", 20)
      PerfBenchmarkSupport.shellQuiet(
        device,
        "rm -f $filesDir/3DMarkAndroid/dma-result-*.zip $filesDir/result.zip",
        30,
      )

      val tmpDir = Files.createTempDirectory("3dmark_xml_")
      try {
        val localXml = tmpDir.resolve("benchmark_run.xml")
        val rawTemplate = Files.readString(xmlPath, StandardCharsets.UTF_8)
        val injectedXml = PerfParsers.injectLicenseKey(rawTemplate, licenseKey)
        Files.writeString(localXml, injectedXml, StandardCharsets.UTF_8)
        Assert.assertTrue(
          "Failed to push $localXml -> $remoteXml",
          device.pushFile(localXml.toFile(), remoteXml),
        )
      } finally {
        tmpDir.toFile().deleteRecursively()
      }
      PerfBenchmarkSupport.fixAppDataPerms(device, THREEDMARK_PACKAGE, "benchmark_run.xml")

      // Pause Tradefed's background logcat stream while 3DMark runs because
      // BenchmarkLauncherPresenter logs benchmark_run.xml (including the license key) to logcat.
      runCatching { device.stopLogcat() }
      runCatching { device.clearLogcat() }
      PerfBenchmarkSupport.prepareLogcat(device, "16M")

      val params = buildString {
        if (!dlcInstalled) {
          append("-e com.futuremark.android.InstallDLC true ")
        }
        append("-e com.futuremark.android.BenchmarkFilePath '").append(remoteXml).append('\'')
      }

      val parsed =
        try {
          // Suppress INFO/DEBUG/VERBOSE logd writes (including BenchmarkLauncherPresenter's
          // truncated XML dump of benchmark_run.xml) so module-level LogcatOnFailureCollector
          // never observes the license key, while keeping BmRunStateHelper license refusal
          // errors loggable.
          PerfBenchmarkSupport.shellQuiet(
            device,
            "setprop log.tag WARN; setprop log.tag.BmRunStateHelper VERBOSE; setprop log.tag.BenchmarkLauncherPresenter SUPPRESS",
            15,
          )
          PerfBenchmarkSupport.shellChecked(
            device,
            "am start -n $THREEDMARK_ACTIVITY $params",
            timeoutSec = 60,
          )

          val resultZip = waitFor3dMarkResult(filesDir, scaled(THREEDMARK_RUN_TIMEOUT_S))
          PerfBenchmarkSupport.shellQuiet(device, "touch '$dlcMarker'", 20)
          PerfBenchmarkSupport.captureScreenshot(device, logsRule, slug)

          val resDir = Files.createTempDirectory("3dmark_res_")
          try {
            val zipName = resultZip.substringAfterLast('/')
            val localZip = resDir.resolve(zipName)
            Assert.assertTrue(
              "Failed to pull $resultZip -> $localZip",
              device.pullFile(resultZip, localZip.toFile()),
            )
            extractAndParse3dmarkZip(localZip, slug, licenseKey)
          } finally {
            resDir.toFile().deleteRecursively()
          }
        } finally {
          runCatching {
            PerfBenchmarkSupport.shellQuiet(device, "am force-stop $THREEDMARK_PACKAGE", 20)
          }
          runCatching {
            PerfBenchmarkSupport.shellQuiet(device, "rm -f '$remoteXml'", 20)
          }
          runCatching {
            PerfBenchmarkSupport.shellQuiet(
              device,
              "setprop log.tag ''; setprop log.tag.BmRunStateHelper ''; setprop log.tag.BenchmarkLauncherPresenter ''",
              15,
            )
          }
          runCatching {
            val scrubbedLogcat =
              PerfParsers.redactSecret(PerfBenchmarkSupport.logcatDumpQuiet(device), licenseKey)
            logsRule.addTestLog(
              "${slug}_logcat",
              LogDataType.TEXT,
              ByteArrayInputStreamSource(scrubbedLogcat.toByteArray(StandardCharsets.UTF_8)),
            )
          }
          runCatching {
            PerfBenchmarkSupport.shellQuiet(device, "logcat -b all -c || logcat -c", 20)
          }
          runCatching { device.clearLogcat() }
          runCatching { device.startLogcat() }
        }

      Assert.assertTrue(
        "3DMark '$scene' reported failed results: ${parsed.failed} (${parsed.status})",
        parsed.failed.isEmpty(),
      )
      val benchMetrics = PerfParsers.threeDMarkMetrics(parsed, scene)
      Assert.assertTrue(
        "3DMark '$scene' result contained no numeric metrics",
        benchMetrics.isNotEmpty(),
      )
      benchMetrics
    }
  }

  private fun waitFor3dMarkResult(filesDir: String, timeoutSec: Long): String {
    val deadline = System.currentTimeMillis() + timeoutSec * 1000L
    while (System.currentTimeMillis() < deadline) {
      val lsOut =
        PerfBenchmarkSupport.shellQuiet(
          device,
          "ls -1 $filesDir/3DMarkAndroid/dma-result-*.zip $filesDir/result.zip 2>/dev/null",
          timeoutSec = 20,
        )
      val found =
        lsOut
          .lineSequence()
          .map { it.trim() }
          .firstOrNull { it.endsWith(".zip") && "No such file" !in it }
      if (found != null) {
        Thread.sleep(3_000L) // allow writer to flush zip
        return found
      }
      if (
        PerfBenchmarkSupport.logcatContains(
          device,
          PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT,
          THREEDMARK_LICENSE_LOG_TAGS,
        )
      ) {
        Assert.fail(
          "3DMark refused the run: '${PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT}'. " +
            "The license key does not permit automated runs."
        )
      }
      Thread.sleep(5_000L)
    }
    Assert.fail("3DMark did not produce a result within ${timeoutSec}s")
    throw AssertionError("unreachable")
  }

  private fun extractAndParse3dmarkZip(
    localZip: Path,
    slug: String,
    licenseKey: String,
  ): PerfParsers.ThreeDMarkResult {
    val docs = linkedMapOf<String, PerfParsers.ThreeDMarkResult>()
    ZipInputStream(Files.newInputStream(localZip)).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        val name = entry.name
        if (!entry.isDirectory) {
          val baseName = name.substringAfterLast('/')
          val rawBytes = zis.readBytes()
          val lower = baseName.lowercase(Locale.US)
          if (lower == "arielle.xml" || lower == "result.xml") {
            val rawText = String(rawBytes, StandardCharsets.UTF_8)
            val scrubbed = PerfParsers.redactSecret(rawText, licenseKey)
            logsRule.addTestLog(
              "${slug}_${baseName.substringBeforeLast('.')}",
              LogDataType.XML,
              ByteArrayInputStreamSource(scrubbed.toByteArray(StandardCharsets.UTF_8)),
            )
            runCatching {
                val canonicalKey =
                  if (lower == "arielle.xml") "Arielle.xml" else "Result.xml"
                docs[canonicalKey] = PerfParsers.parse3dmarkResultXml(scrubbed)
              }
              .onFailure { err ->
                CLog.w("Could not parse %s: %s", baseName, err.message)
              }
          }
        }
        zis.closeEntry()
        entry = zis.nextEntry
      }
    }
    Assert.assertTrue("No parseable Arielle.xml or Result.xml in ${localZip.fileName}", docs.isNotEmpty())
    return PerfParsers.merge3dmarkResults(docs["Arielle.xml"], docs["Result.xml"])
  }

  // -------------------------------------------------------------------------
  // GFXBench 5 Vulkan benchmarks
  // -------------------------------------------------------------------------

  @Test
  fun testGfxbenchVulkan5High() {
    runGfxbenchBenchmark("vulkan_5_high")
  }

  @Test
  fun testGfxbenchVulkan5HighOff() {
    runGfxbenchBenchmark("vulkan_5_high_off")
  }

  @Test
  fun testGfxbenchVulkan5Normal() {
    runGfxbenchBenchmark("vulkan_5_normal")
  }

  @Test
  fun testGfxbenchVulkan5NormalOff() {
    runGfxbenchBenchmark("vulkan_5_normal_off")
  }

  private fun ensureGfxbenchReady(bundleDir: Path) {
    val gfxDir = bundleDir.resolve("gfxbench")
    val apkPath = gfxDir.resolve(GFXBENCH_APK)
    val assetsDir = gfxDir.resolve(GFXBENCH_DATA_DIR)

    if (!PerfBenchmarkSupport.isPackageInstalled(device, GFXBENCH_PACKAGE)) {
      Assume.assumeTrue("GFXBench APK not found at $apkPath", Files.isRegularFile(apkPath))
      CLog.i("Installing GFXBench APK from %s", apkPath)
      val err = device.installPackage(apkPath.toFile(), true, "-t", "-g")
      Assert.assertNull("Failed to install GFXBench APK: $err", err)
    }
    PerfBenchmarkSupport.grantManageExternalStorage(device, GFXBENCH_PACKAGE)

    val filesDir = PerfBenchmarkSupport.appFilesDir(GFXBENCH_PACKAGE)
    val deviceDataDir = "$filesDir/$GFXBENCH_DATA_DIR"
    if (device.doesFileExist("$deviceDataDir/gfx")) {
      CLog.i("GFXBench assets already present on device; verifying permissions.")
      PerfBenchmarkSupport.fixAppDataPerms(device, GFXBENCH_PACKAGE, GFXBENCH_DATA_DIR)
    } else {
      Assume.assumeTrue("GFXBench assets not found at $assetsDir", Files.isDirectory(assetsDir))
      PerfBenchmarkSupport.requireFreeSpace(device, GFXBENCH_REQUIRED_FREE_GB)
      PerfBenchmarkSupport.shellChecked(device, "mkdir -p '$filesDir'", timeoutSec = 30)
      PerfBenchmarkSupport.pushTreeDereferenced(device, assetsDir, filesDir)
      PerfBenchmarkSupport.fixAppDataPerms(device, GFXBENCH_PACKAGE, GFXBENCH_DATA_DIR)
    }

    for (sceneXml in GFXBENCH_SCENE_XMLS) {
      Assert.assertTrue(
        "GFXBench assets incomplete: $deviceDataDir/$sceneXml is missing",
        device.doesFileExist("$deviceDataDir/$sceneXml"),
      )
    }
    if (Files.isDirectory(assetsDir)) {
      val hostCount = Files.walk(assetsDir).use { stream ->
        stream.filter { Files.isRegularFile(it) }.count()
      }
      val countOut =
        PerfBenchmarkSupport.shellQuiet(device, "find '$deviceDataDir' -type f | wc -l", 300)
      val deviceCount =
        countOut.trim().lines().lastOrNull()?.trim()?.toLongOrNull()
      CLog.i("GFXBench asset files: host=%d device=%s", hostCount, deviceCount)
      Assert.assertTrue(
        "GFXBench assets incomplete: $deviceCount files on device under $deviceDataDir, $hostCount in $assetsDir",
        deviceCount != null && deviceCount >= hostCount,
      )
    }
  }

  private fun runGfxbenchBenchmark(testId: String) {
    val bundleDir = PerfBenchmarkSupport.resolveBundleDir(mPerfBundleDir)
    ensureGfxbenchReady(bundleDir)

    val filesDir = PerfBenchmarkSupport.appFilesDir(GFXBENCH_PACKAGE)
    val resultsDir = "$filesDir/results"
    val prefix = PerfParsers.camelCase("gfxbench_$testId")
    val slug = "gfxbench_$testId"

    PerfBenchmarkSupport.runWithTelemetry(
      device = device,
      metricsRule = metricsRule,
      logsRule = logsRule,
      prefix = prefix,
      slug = slug,
      perfLabel = mPerfLabel,
      cleanup = {
        PerfBenchmarkSupport.shellQuiet(device, "am force-stop $GFXBENCH_PACKAGE", 20)
      },
    ) {
      PerfBenchmarkSupport.shellQuiet(device, "am force-stop $GFXBENCH_PACKAGE", 20)
      PerfBenchmarkSupport.shellQuiet(device, "rm -rf '$resultsDir'", 30)
      PerfBenchmarkSupport.prepareLogcat(device, "16M")

      PerfBenchmarkSupport.shellChecked(device, "am start -n $GFXBENCH_MAIN_ACTIVITY", 60)
      Assert.assertTrue(
        "GFXBench MainActivity did not come to foreground",
        PerfBenchmarkSupport.waitForFocus(device, GFXBENCH_PACKAGE, timeoutSec = scaled(90L)),
      )
      Thread.sleep(3_000L)

      val broadcastCmd =
        "am broadcast -a $GFXBENCH_RUN_ACTION -c $GFXBENCH_PACKAGE " +
          "-n $GFXBENCH_RECEIVER --es test_ids $testId"
      CLog.i("Starting GFXBench: %s", broadcastCmd)
      PerfBenchmarkSupport.shellChecked(device, broadcastCmd, timeoutSec = 30)

      val source = waitForGfxbenchCompletion(resultsDir, testId, scaled(GFXBENCH_RUN_TIMEOUT_S))
      PerfBenchmarkSupport.captureScreenshot(device, logsRule, slug)

      val logcat = PerfBenchmarkSupport.logcatDumpQuiet(device)
      logsRule.addTestLog(
        "${slug}_logcat",
        LogDataType.TEXT,
        ByteArrayInputStreamSource(logcat.toByteArray(StandardCharsets.UTF_8)),
      )

      val parsedResults = collectGfxbenchResults(resultsDir, testId, source, logcat, slug)
      val sceneMetrics = PerfParsers.gfxbenchMetrics(parsedResults, testId)
      Assert.assertTrue(
        "GFXBench '$testId' contained no numeric metrics",
        sceneMetrics.isNotEmpty(),
      )
      sceneMetrics
    }
  }

  private fun findGfxbenchResultJson(resultsDir: String, testId: String): String? {
    val out =
      PerfBenchmarkSupport.shellQuiet(
        device,
        "ls -1 $resultsDir/*/$testId.json 2>/dev/null",
        timeoutSec = 20,
      )
    return out
      .lineSequence()
      .map { it.trim() }
      .firstOrNull { it.endsWith("/$testId.json") && "No such file" !in it }
  }

  private fun waitForGfxbenchCompletion(
    resultsDir: String,
    testId: String,
    timeoutSec: Long,
  ): String {
    val deadline = System.currentTimeMillis() + timeoutSec * 1000L
    while (System.currentTimeMillis() < deadline) {
      findGfxbenchResultJson(resultsDir, testId)?.let { return it }
      if (
        PerfBenchmarkSupport.logcatContains(
          device,
          PerfParsers.TFW_RESULT_ACTION,
          GFXBENCH_RESULT_LOG_TAGS,
        )
      ) {
        Thread.sleep(5_000L)
        return findGfxbenchResultJson(resultsDir, testId) ?: "logcat"
      }
      Assert.assertTrue(
        "GFXBench disappeared from device while running",
        PerfBenchmarkSupport.isPackageInstalled(device, GFXBENCH_PACKAGE),
      )
      Thread.sleep(5_000L)
    }
    Assert.fail("GFXBench '$testId' did not finish within ${timeoutSec}s")
    throw AssertionError("unreachable")
  }

  private fun collectGfxbenchResults(
    resultsDir: String,
    testId: String,
    source: String,
    logcat: String,
    slug: String,
  ): List<PerfParsers.GfxbenchResult> {
    if (source != "logcat") {
      val tmpDir = Files.createTempDirectory("gfxbench_res_")
      try {
        val localJson = tmpDir.resolve("$testId.json")
        runCatching {
            Assert.assertTrue(
              "Failed to pull $source -> $localJson",
              device.pullFile(source, localJson.toFile()),
            )
            if (Files.isRegularFile(localJson)) {
              val jsonText = Files.readString(localJson, StandardCharsets.UTF_8)
              logsRule.addTestLog(
                "${slug}_results",
                LogDataType.TEXT,
                ByteArrayInputStreamSource(jsonText.toByteArray(StandardCharsets.UTF_8)),
              )
              return PerfParsers.parseGfxbenchResults(jsonText)
            }
          }
          .onFailure { err ->
            CLog.w("Failed pulling/parsing %s (%s); falling back to logcat", source, err.message)
          }
      } finally {
        tmpDir.toFile().deleteRecursively()
      }
    }
    return PerfParsers.parseGfxbenchLogcat(logcat)
  }

  // -------------------------------------------------------------------------
  // WebGL Aquarium (Chrome CDP) benchmark
  // -------------------------------------------------------------------------

  @Test
  fun testWebGlAquarium() {
    Assume.assumeTrue(
      "$mChromePackage is not installed on this image (requires google_apis_playstore)",
      PerfBenchmarkSupport.isPackageInstalled(device, mChromePackage),
    )

    val forwardPort = ServerSocket(0).use { it.localPort }
    var chromeSetupDone = false

    PerfBenchmarkSupport.runWithTelemetry(
      device = device,
      metricsRule = metricsRule,
      logsRule = logsRule,
      prefix = "WebGlAquarium",
      slug = "webgl_aquarium",
      perfLabel = mPerfLabel,
      cleanup = {
        runCatching { PerfBenchmarkSupport.shellQuiet(device, "am force-stop $mChromePackage", 20) }
        if (chromeSetupDone) {
          runCatching {
            device.executeAdbV2Command(10_000L, "forward", "--remove", "tcp:$forwardPort")
          }
          runCatching { PerfBenchmarkSupport.shellQuiet(device, "am clear-debug-app", 15) }
          runCatching {
            PerfBenchmarkSupport.shellQuiet(device, "rm -f $CHROME_COMMAND_LINE_FILE", 15)
          }
        }
      },
    ) {
      PerfBenchmarkSupport.shellQuiet(device, "am force-stop $mChromePackage", 20)
      PerfBenchmarkSupport.shellQuiet(
        device,
        "pm grant $mChromePackage android.permission.POST_NOTIFICATIONS",
        20,
      )
      PerfBenchmarkSupport.shellChecked(
        device,
        "echo '$CHROME_FLAGS' > $CHROME_COMMAND_LINE_FILE && chmod 777 $CHROME_COMMAND_LINE_FILE",
        20,
      )
      PerfBenchmarkSupport.shellChecked(device, "am set-debug-app --persistent $mChromePackage", 20)
      chromeSetupDone = true

      val fwdRes =
        device.executeAdbV2Command(
          15_000L,
          "forward",
          "tcp:$forwardPort",
          "localabstract:chrome_devtools_remote",
        )
      Assert.assertEquals(
        "adb forward failed: ${fwdRes.stderr ?: fwdRes.stdout}",
        0,
        fwdRes.exitCode ?: -1,
      )

      PerfBenchmarkSupport.prepareLogcat(device, "16M")
      openAquariumUrl(1000)

      val metricsOut = linkedMapOf<String, Number>()
      val fpsByLabel = linkedMapOf<String, List<Double>>()

      val cdp =
        try {
          Cdp.connect(port = forwardPort, timeoutMs = scaled(90L) * 1000L) { target ->
            target.optString("type") == "page" &&
              target.optString("url").contains("aquarium", ignoreCase = true)
          }
        } catch (t: Throwable) {
          Assert.fail("Chrome DevTools endpoint unavailable on port $forwardPort: ${t.message}")
          throw AssertionError("unreachable")
        }

      var gfxinfo = ""
      cdp.use { session ->
        try {
          fpsByLabel["1k"] = sampleAquariumFps(session, expectedFish = 1000, label = "1k")
          PerfBenchmarkSupport.captureScreenshot(device, logsRule, "webgl_1k")

          val url10k = mAquariumUrl.replace("{fish}", "10000")
          runCatching {
              session.call("Page.navigate", JSONObject().put("url", url10k))
            }
            .onFailure { err ->
              CLog.w("CDP Page.navigate failed (%s), falling back to am start", err.message)
              openAquariumUrl(10000)
            }

          fpsByLabel["10k"] = sampleAquariumFps(session, expectedFish = 10000, label = "10k")
          PerfBenchmarkSupport.captureScreenshot(device, logsRule, "webgl_10k")
        } finally {
          // Capture dumpsys gfxinfo while Chrome is still alive and in the foreground.
          gfxinfo =
            PerfBenchmarkSupport.shellQuiet(device, "dumpsys gfxinfo $mChromePackage", timeoutSec = 60)
          logsRule.addTestLog(
            "webgl_aquarium_gfxinfo",
            LogDataType.TEXT,
            ByteArrayInputStreamSource(gfxinfo.toByteArray(StandardCharsets.UTF_8)),
          )
        }
      }
      val logcat = PerfBenchmarkSupport.logcatDumpQuiet(device)
      logsRule.addTestLog(
        "webgl_aquarium_logcat",
        LogDataType.TEXT,
        ByteArrayInputStreamSource(logcat.toByteArray(StandardCharsets.UTF_8)),
      )

      var recorded = false
      for ((label, samples) in fpsByLabel) {
        val med = PerfParsers.median(samples) ?: continue
        metricsOut[PerfParsers.metricName("WebGlAquarium", "${label}Fps")] =
          Math.round(med * 100.0) / 100.0
        metricsOut[PerfParsers.metricName("WebGlAquarium", "${label}FpsMin")] =
          Math.round(samples.min() * 100.0) / 100.0
        metricsOut[PerfParsers.metricName("WebGlAquarium", "${label}Samples")] = samples.size
        recorded = true
      }
      Assert.assertTrue("WebGL aquarium produced no fps samples over DevTools", recorded)

      val hwui = PerfParsers.parseGfxinfo(gfxinfo)
      hwui.totalFrames?.let {
        metricsOut[PerfParsers.metricName("WebGlAquarium", "HwuiFrames")] = it
      }
      hwui.p90Ms?.let {
        metricsOut[PerfParsers.metricName("WebGlAquarium", "HwuiFrameTimeP90Ms")] = it
      }
      hwui.jankPct?.let {
        metricsOut[PerfParsers.metricName("WebGlAquarium", "HwuiJankPct")] = it
      }

      metricsOut
    }
  }

  private fun openAquariumUrl(fish: Int) {
    val url = mAquariumUrl.replace("{fish}", fish.toString())
    PerfBenchmarkSupport.shellChecked(
      device,
      "am start -a android.intent.action.VIEW -d '$url' $mChromePackage",
      timeoutSec = 30,
    )
  }

  private fun sampleAquariumFps(cdp: Cdp, expectedFish: Int, label: String): List<Double> {
    CLog.i("[%s] warming up WebGL Aquarium for %ds", label, AQUARIUM_WARMUP_S)
    Thread.sleep(AQUARIUM_WARMUP_S * 1000L)

    val samples = mutableListOf<Double>()
    val deadline = System.currentTimeMillis() + AQUARIUM_SAMPLE_WINDOW_S * 1000L
    var fishSeen: Long? = null

    while (System.currentTimeMillis() < deadline) {
      runCatching {
          val raw = cdp.eval(FPS_EXPRESSION)?.toString()
          val parsed = raw?.let { PerfParsers.parseWebGlAquariumSample(it) }
          if (parsed != null) {
            val fish = parsed.fish
            val fps = parsed.fps
            if (fish != null && fish > 0) fishSeen = fish
            if (fps != null) samples.add(fps)
            CLog.i("[%s] fps=%s fish=%s", label, fps, fishSeen)
          }
        }
        .onFailure { err -> CLog.w("[%s] fps sample failed: %s", label, err.message) }
      Thread.sleep(AQUARIUM_SAMPLE_INTERVAL_S * 1000L)
    }

    if (fishSeen != null && fishSeen != expectedFish.toLong()) {
      CLog.w("[%s] page reported %s fish, expected %d", label, fishSeen, expectedFish)
    }
    return samples
  }

  companion object {
    private data class GpuHealth(
      val reason: String?,
      val infoTags: Map<String, String>,
    )

    private val sHealthByDeviceLabel = ConcurrentHashMap<String, GpuHealth>()

    private const val THREEDMARK_PACKAGE = "com.futuremark.dmandroid.application"
    private const val THREEDMARK_ACTIVITY =
      "$THREEDMARK_PACKAGE/com.futuremark.dmandroid.application.BenchmarkLauncherActivity"
    private const val THREEDMARK_APK = "3DMarkandroid-v2-7-5093.apk"
    private const val THREEDMARK_DLC =
      "3dmarkandroid-v2-7-5093-wild-life-android-data-v1-1-33-1193.dlc"
    private const val THREEDMARK_LICENSE_ENV = "THREEDMARK_LICENSE_KEY"
    private const val DLC_MARKER_NAME = ".perf_dlc_installed"
    private val THREEDMARK_LICENSE_LOG_TAGS =
      listOf("BmRunStateHelper", "BenchmarkLauncherPresenter", "3DMark")
    private const val THREEDMARK_REQUIRED_FREE_GB = 3.0
    private const val THREEDMARK_RUN_TIMEOUT_S = 20L * 60L

    private const val GFXBENCH_PACKAGE = "net.kishonti.gfxbench.vulkan.v50105.corporate"
    private const val GFXBENCH_MAIN_ACTIVITY = "$GFXBENCH_PACKAGE/net.kishonti.app.MainActivity"
    private const val GFXBENCH_RECEIVER =
      "$GFXBENCH_PACKAGE/net.kishonti.benchui.corporate.CommandLineSession"
    private const val GFXBENCH_RUN_ACTION = "net.kishonti.testfw.ACTION_RUN_TESTS"
    private val GFXBENCH_RESULT_LOG_TAGS =
      listOf("XXX", "TestSession", "ActivityManager", "BroadcastQueue")
    private const val GFXBENCH_APK = "gfxbench_vulkan-5.1.5+corporate.apk"
    private const val GFXBENCH_DATA_DIR = "data"
    private val GFXBENCH_SCENE_XMLS =
      listOf("gfx/scene5_high/scene_5.xml", "gfx/scene5_normal/scene_5.xml")
    private const val GFXBENCH_REQUIRED_FREE_GB = 3.0
    private const val GFXBENCH_RUN_TIMEOUT_S = 15L * 60L

    private const val CHROME_COMMAND_LINE_FILE = "/data/local/tmp/chrome-command-line"
    private const val CHROME_FLAGS =
      "chrome --disable-fre --no-first-run --no-default-browser-check " +
        "--ignore-gpu-blocklist --enable-webgl --remote-debugging-port=9222"
    private const val FPS_EXPRESSION =
      "(() => { const fish = (typeof g_fishTable !== 'undefined' && typeof g !== 'undefined' && g.globals) " +
        "? g_fishTable.reduce((n, f) => n + ((f.num && f.num[g.globals.fishSetting]) || 0), 0) " +
        ": (Array.isArray(window.g_numFish) ? null : Number(window.g_numFish || 0)); " +
        "return JSON.stringify({fps: Number(window.g_fpsTimer && window.g_fpsTimer.averageFPS) || 0, fish}); })()"
    private const val AQUARIUM_WARMUP_S = 15L
    private const val AQUARIUM_SAMPLE_WINDOW_S = 30L
    private const val AQUARIUM_SAMPLE_INTERVAL_S = 2L
  }
}
