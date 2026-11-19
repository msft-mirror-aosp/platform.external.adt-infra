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
package com.android.tools.testlib.perf

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PerfParsersTest {
  @Rule @JvmField val tempFolder = TemporaryFolder()

  private val gfxbenchDoc =
    """
    {
      "results": [
        {
          "test_id": "vulkan_5_high",
          "score": 285.7556519046144,
          "unit": "frames",
          "status": "OK",
          "error_string": "",
          "load_time": 73810,
          "measured_time": 64580,
          "elapsed_time": 64580,
          "gfx_result": {"fps": 4.444100340662744, "frame_count": 287}
        }
      ]
    }
    """
      .trimIndent()

  private val gfxbenchLogcat =
    "--------- beginning of main\n" +
      "11-10 13:01:00.000  1234  1234 I ActivityManager: noise\n" +
      gfxbenchDoc.lines().joinToString("\n") { line ->
        "11-10 13:01:02.345  4321  4321 I _logcat_: $line"
      } +
      "\n11-10 13:01:03.000  4321  4321 I TestSession: net.kishonti.testfw.ACTION_TFW_RESULT\n"

  private val resultXml =
    """
    <?xml version="1.0" encoding="UTF-8"?>
    <benchmark>
      <results>
        <result>
          <mobileSystemInfo_deviceOs_osType>UNKNOWN</mobileSystemInfo_deviceOs_osType>
          <passIndex>-1</passIndex>
          <benchmarkRunId>ecdf9f02-d7ee-4890-83d5-8c59f46c3cd7</benchmarkRunId>
          <WildLifePerformance3DMarkScore>500</WildLifePerformance3DMarkScore>
        </result>
        <result>
          <mobileSystemInfo_deviceOs_osType>UNKNOWN</mobileSystemInfo_deviceOs_osType>
          <benchmarkRunId>ecdf9f02-d7ee-4890-83d5-8c59f46c3cd7</benchmarkRunId>
          <WildLifePerformance3DMarkScoreForPass>500</WildLifePerformance3DMarkScoreForPass>
          <WildLifePerformanceGraphicsTest1>2.99</WildLifePerformanceGraphicsTest1>
        </result>
      </results>
    </benchmark>
    """
      .trimIndent()

  private val arielleXml =
    """
    <?xml version="1.0" encoding="UTF-8"?>
    <benchmark>
      <product>dma</product>
      <sets>
        <set>
          <name>WildLifeGt1P</name>
          <workloads>
            <workload>
              <results>
                <result pass_index="0">
                  <primary_result result_type="WildLifeGt1P" unit="fps">2.994706</primary_result>
                  <status code="0"/>
                </result>
              </results>
            </workload>
          </workloads>
        </set>
      </sets>
      <results>
        <result pass_index="0">
          <name>WildLifeOverallScorePForPass</name>
          <value unit="">500.0</value>
          <status code="0">OK</status>
        </result>
        <result pass_index="-1">
          <name>WildLifeOverallScoreP</name>
          <value unit="">500.0</value>
          <status code="0">OK</status>
        </result>
      </results>
      <execution_state fsm_state="BENCHMARK_COMPLETED"/>
    </benchmark>
    """
      .trimIndent()

  // -------------------------------------------------------------------------
  // Naming & numbers
  // -------------------------------------------------------------------------

  @Test
  fun camelCaseAndMetricName() {
    assertEquals("Vulkan5NormalOff", PerfParsers.camelCase("vulkan_5_normal_off"))
    assertEquals("Gl5Normal", PerfParsers.camelCase("gl_5_normal"))
    assertEquals("Gl5NormalOff", PerfParsers.camelCase("gl_5_normal_off"))
    assertEquals("GfxbenchVulkan5Normal", PerfParsers.camelCase("gfxbench_vulkan_5_normal"))
    assertEquals("GfxbenchVulkan5NormalOff", PerfParsers.camelCase("gfxbench_vulkan_5_normal_off"))
    assertEquals("GfxbenchGl5Normal", PerfParsers.camelCase("gfxbench_gl_5_normal"))
    assertEquals("GfxbenchGl5NormalOff", PerfParsers.camelCase("gfxbench_gl_5_normal_off"))
    assertEquals("WildLife", PerfParsers.camelCase("WildLife"))
    assertEquals("3DMarkWildLife", PerfParsers.camelCase("3DMark_WildLife"))
    assertEquals(
      "result_GfxbenchVulkan5Normal",
      PerfParsers.metricName("gfxbench", "vulkan_5_normal"),
    )
    assertEquals(
      "result_GfxbenchGl5Normal",
      PerfParsers.metricName("gfxbench", "gl_5_normal"),
    )
    assertEquals(
      "result_GfxbenchGl5NormalOff",
      PerfParsers.metricName("gfxbench", "gl_5_normal_off"),
    )
  }

  @Test
  fun toNumberHandlesVariousInputs() {
    assertEquals(1L, PerfParsers.toNumber(true))
    assertEquals(0L, PerfParsers.toNumber(false))
    assertEquals(42L, PerfParsers.toNumber(" 42 "))
    assertEquals(12345L, PerfParsers.toNumber("12,345"))
    assertEquals(3.5, PerfParsers.toNumber("3.5"))
    assertNull(PerfParsers.toNumber(""))
    assertNull(PerfParsers.toNumber("abc"))
    assertNull(PerfParsers.toNumber("NaN"))
    assertNull(PerfParsers.toNumber("Infinity"))
    assertNull(PerfParsers.toNumber(null))
  }

  // -------------------------------------------------------------------------
  // GFXBench
  // -------------------------------------------------------------------------

  @Test
  fun gfxbenchResultsJsonAndMetrics() {
    val jsonFile = tempFolder.newFile("vulkan_5_high.json").toPath()
    Files.writeString(jsonFile, gfxbenchDoc, StandardCharsets.UTF_8)

    val results = PerfParsers.parseGfxbenchResultsJson(jsonFile)
    assertEquals(1, results.size)
    val r = results[0]
    assertEquals("vulkan_5_high", r.testId)
    assertEquals("OK", r.status)
    assertEquals("", r.errorString)
    assertEquals(285.7556519046144, r.score!!.toDouble(), 1e-6)
    assertEquals(4.444100340662744, r.fps!!, 1e-6)
    assertEquals(287L, r.frameCount)
    assertEquals(73810L, r.loadTimeMs)
    assertEquals(64580L, r.measuredTimeMs)
    assertEquals(64580L, r.elapsedTimeMs)

    val metrics = PerfParsers.gfxbenchMetrics(results, "vulkan_5_high")
    assertEquals(
      setOf(
        "result_GfxbenchVulkan5HighFps",
        "result_GfxbenchVulkan5HighLoadTimeMs",
      ),
      metrics.keys,
    )
    assertEquals(4.44, metrics.getValue("result_GfxbenchVulkan5HighFps").toDouble(), 0.01)
    assertEquals(73810L, metrics.getValue("result_GfxbenchVulkan5HighLoadTimeMs"))

    val glDoc =
      """
      {
        "results": [
          {
            "test_id": "gl_5_normal_off",
            "score": 512.5,
            "unit": "frames",
            "status": "OK",
            "error_string": "",
            "load_time": 12000,
            "measured_time": 60000,
            "elapsed_time": 60000,
            "gfx_result": {"fps": 8.0, "frame_count": 512}
          }
        ]
      }
      """
        .trimIndent()
    val glMetrics =
      PerfParsers.gfxbenchMetrics(PerfParsers.parseGfxbenchResults(glDoc), "gl_5_normal_off")
    assertEquals(
      setOf(
        "result_GfxbenchGl5NormalOffFps",
        "result_GfxbenchGl5NormalOffLoadTimeMs",
      ),
      glMetrics.keys,
    )
    assertEquals(8.0, glMetrics.getValue("result_GfxbenchGl5NormalOffFps").toDouble(), 1e-6)
    assertEquals(12000L, glMetrics.getValue("result_GfxbenchGl5NormalOffLoadTimeMs"))
  }

  @Test
  fun gfxbenchLogcatJsonPicksLastCompleteDocument() {
    val truncated =
      "11-10 13:00:00.000 1 1 I _logcat_: {\"results\": [{\"test_id\": \"vulkan_5_high\",\n"
    val results = PerfParsers.parseGfxbenchLogcat(truncated + gfxbenchLogcat)
    assertEquals(1, results.size)
    assertEquals(287L, results[0].frameCount)
  }

  @Test
  fun gfxbenchLogcatWithoutDump() {
    assertNull(PerfParsers.gfxbenchLogcatJson("11-10 I foo: bar\n"))
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.parseGfxbenchLogcat("nothing here")
    }
  }

  @Test
  fun gfxbenchTfwResultActionDetectionAndPayload() {
    val adbdEcho =
      "11-10 14:30:01.000   411   411 I adbd    : adbd service requested " +
        "'shell,v2,raw:logcat -d | grep -F -c net.kishonti.testfw.ACTION_TFW_RESULT'"
    assertFalse(PerfParsers.hasGfxbenchTfwResult(adbdEcho))
    assertTrue(PerfParsers.hasGfxbenchTfwResult("$adbdEcho\n$gfxbenchLogcat"))

    val inlinePayload =
      "11-10 14:33:10.000  5555  5555 I TestSession: ${PerfParsers.TFW_RESULT_ACTION} " +
        """extra={"results":[{"test_id":"vulkan_5_normal","status":"OK","score":410,"load_time":5000,"gfx_result":{"fps":6.2,"frame_count":410}}]}"""
    val parsed = PerfParsers.parseGfxbenchTfwResultLogcat("$adbdEcho\n$inlinePayload")
    assertEquals("vulkan_5_normal", parsed[0].testId)
    assertEquals(410L, parsed[0].score)
    assertEquals(6.2, parsed[0].fps!!, 1e-6)
  }

  @Test
  fun gfxbenchFailedStatusOrInvalidJsonThrows() {
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.parseGfxbenchResults("not json")
    }
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.parseGfxbenchResults("{}")
    }
    val failed =
      PerfParsers.parseGfxbenchResults(
        """{"results":[{"test_id":"vulkan_5_high","status":"FAILED","error_string":"boom"}]}"""
      )
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.gfxbenchMetrics(failed, "vulkan_5_high")
    }
    val errored =
      PerfParsers.parseGfxbenchResults(
        """{"results":[{"test_id":"vulkan_5_high","status":"OK","score":1,"error_string":"init failed"}]}"""
      )
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.gfxbenchMetrics(errored, "vulkan_5_high")
    }
    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.gfxbenchMetrics(emptyList(), "vulkan_5_high")
    }
  }

  // -------------------------------------------------------------------------
  // 3DMark & Secret redaction
  // -------------------------------------------------------------------------

  @Test
  fun threeDMarkResultXmlTagAsNameSchema() {
    val parsed = PerfParsers.parse3dmarkResultXml(resultXml)
    assertEquals(
      mapOf(
        "WildLifePerformance3DMarkScore" to 500L,
        "WildLifePerformance3DMarkScoreForPass" to 500L,
      ),
      parsed.scores,
    )
    assertEquals(mapOf("WildLifePerformanceGraphicsTest1" to 2.99), parsed.fps)
    assertTrue(parsed.failed.isEmpty())
    assertNull(parsed.fsmState)

    val metrics = PerfParsers.threeDMarkMetrics(parsed, "WildLife")
    assertEquals(
      mapOf(
        "result_3DMarkWildLifeScore" to 500L,
        "result_3DMarkWildLifeFps" to 2.99,
      ),
      metrics,
    )
  }

  @Test
  fun threeDMarkArielleXmlAndMerge() {
    val arielle = PerfParsers.parse3dmarkResultXml(arielleXml)
    assertEquals("BENCHMARK_COMPLETED", arielle.fsmState)
    assertTrue(arielle.failed.isEmpty())
    assertEquals(500.0, arielle.scores.getValue("WildLifeOverallScoreP").toDouble(), 1e-6)
    assertEquals(2.994706, arielle.fps.getValue("WildLifeGt1P"), 1e-6)

    val result = PerfParsers.parse3dmarkResultXml(resultXml)
    val merged = PerfParsers.merge3dmarkResults(arielle, result)
    val metrics = PerfParsers.threeDMarkMetrics(merged, "WildLife")
    // Result.xml's 3DMarkScore wins for score; Arielle's Gt1P wins for fps.
    assertEquals(500L, metrics.getValue("result_3DMarkWildLifeScore"))
    assertEquals(2.994706, metrics.getValue("result_3DMarkWildLifeFps").toDouble(), 1e-6)
  }

  @Test
  fun threeDMarkSubtestScoresAndFailures() {
    val withSubtests =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <benchmark>
        <results>
          <result>
            <name>WildLifeScore</name>
            <value>1234</value>
            <status code="0">OK</status>
            <primary_result unit="fps">7.4</primary_result>
          </result>
          <result>
            <name>WildLifeGt1Score</name>
            <value>1230</value>
            <status code="0">OK</status>
          </result>
        </results>
      </benchmark>
      """
        .trimIndent()
    val metrics = PerfParsers.threeDMarkMetrics(PerfParsers.parse3dmarkResultXml(withSubtests), "WildLife")
    assertEquals(1234L, metrics["result_3DMarkWildLifeScore"])
    assertEquals(7.4, metrics["result_3DMarkWildLifeFps"])
    assertEquals(1230L, metrics["result_3DMarkWildLifeWildLifeGt1Score"])

    val badStatus = PerfParsers.parse3dmarkResultXml(arielleXml.replace("<status code=\"0\"/>", "<status code=\"2\"/>"))
    assertEquals(listOf("WildLifeGt1P"), badStatus.failed)

    val badFsm = PerfParsers.parse3dmarkResultXml(arielleXml.replace("BENCHMARK_COMPLETED", "BENCHMARK_FAILED"))
    assertEquals(listOf("fsm_state=BENCHMARK_FAILED"), badFsm.failed)

    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.parse3dmarkResultXml("<benchmark><results/></benchmark>")
    }
  }

  @Test
  fun threeDMarkXmlRejectsDoctypeXxe() {
    val xxe =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <!DOCTYPE benchmark [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
      <benchmark><results><result><name>Score</name><value>1</value></result></results></benchmark>
      """
        .trimIndent()
    assertThrows(Exception::class.java) {
      PerfParsers.parse3dmarkResultXml(xxe)
    }
  }

  @Test
  fun xmlEscapingSecretRedactionAndInjection() {
    assertEquals("&lt;a&amp;b&gt;&quot;&apos;", PerfParsers.escapeXml("<a&b>\"'"))

    val vendor =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <benchmark>
        <product>dma</product>
        <settings>
          <setting><name>license_key</name><value><!-- PUT YOUR LICENSE KEY HERE --></value></setting>
        </settings>
      </benchmark>
      """
        .trimIndent()
    val secret = "3DA-PRO-SECRET-1234"
    val patched = PerfParsers.injectLicenseKey(vendor, secret)
    assertTrue(patched.contains("<value>$secret</value>"))
    assertFalse(patched.contains("PUT YOUR LICENSE KEY HERE"))

    val masked = PerfParsers.redactSecret("am start -e key $secret\n$patched", secret)
    assertFalse(secret in masked)
    assertTrue("***" in masked)

    // Masks even when explicit secret is null/unknown.
    val maskedUnknown = PerfParsers.redactSecret(patched, null)
    assertFalse(secret in maskedUnknown)
    assertTrue("3DA-***" in maskedUnknown || "<value>***</value>" in maskedUnknown)

    // Special regex replacement chars like $ in mask work safely.
    val customMask = PerfParsers.redactSecret("<name>license_key</name><value>$secret</value>", secret, "<REDACTED\$1>")
    assertFalse(secret in customMask)
    assertTrue("<REDACTED\$1>" in customMask)

    assertNull(PerfParsers.redactSecret(null, secret))

    // Injecting when no license_key setting exists creates one, and XML-escapes special chars.
    val bare = "<benchmark><settings/></benchmark>"
    val patchedSpecial = PerfParsers.injectLicenseKey(bare, "KEY&<1>")
    assertTrue(patchedSpecial.contains("<name>license_key</name><value>KEY&amp;&lt;1&gt;</value>"))
  }

  // -------------------------------------------------------------------------
  // gfxinfo, guest /proc, stat, logcat
  // -------------------------------------------------------------------------

  @Test
  fun parseGfxinfo() {
    val gfxinfo =
      """
      ** Graphics info for pid 1234 [com.android.chrome] **
      Stats since: 1234ns
      Total frames rendered: 1800
      Janky frames: 90 (5.00%)
      50th percentile: 16ms
      90th percentile: 33ms
      95th percentile: 48ms
      99th percentile: 80ms
      """
        .trimIndent()
    val parsed = PerfParsers.parseGfxinfo(gfxinfo)
    assertEquals(1800, parsed.totalFrames)
    assertEquals(90, parsed.jankyFrames)
    assertEquals(5.0, parsed.jankPct!!, 1e-6)
    assertEquals(16, parsed.p50Ms)
    assertEquals(33, parsed.p90Ms)
    assertEquals(48, parsed.p95Ms)
    assertEquals(80, parsed.p99Ms)
  }

  @Test
  fun guestProcAndStatAndLogcatParsers() {
    assertEquals(
      2.0,
      PerfParsers.parseMeminfoAvailableMb("MemTotal: 10 kB\nMemAvailable:  2048 kB\n")!!,
      1e-6,
    )
    assertNull(PerfParsers.parseMeminfoAvailableMb("MemTotal: 10 kB\n"))

    assertEquals(listOf(412, 899), PerfParsers.parsePidof(" 412 899 \n"))
    assertEquals(412, PerfParsers.parsePidofFirst("412\n"))
    assertNull(PerfParsers.parsePidofFirst("\n"))

    assertEquals(128, PerfParsers.parseFdCount("128\n"))
    assertNull(PerfParsers.parseFdCount("PROBE_FAILED\n"))
    assertNull(PerfParsers.parseFdCount("0\n"))
    assertNull(PerfParsers.parseFdCount(""))

    val df =
      "Filesystem      1K-blocks    Used Available Use% Mounted on\n" +
        "/dev/block/dm-5  7000000 3000000   4000000  43% /data\n"
    assertEquals(4000000L, PerfParsers.parseDfAvailableKb(df, "/data"))

    val brokenStat =
      "shell|2770|directory|/storage/emulated/0/Android/data/pkg/files/data\n" +
        "shell|770|regular file|/storage/emulated/0/Android/data/pkg/files/data/gfx/a.bin\n" +
        "stat: '/nope': No such file or directory\n"
    val entries = PerfParsers.parseStatLines(brokenStat)
    assertEquals(2, entries.size)
    assertEquals(2, PerfParsers.insufficientAppPerms(entries).size)

    val licenseEcho =
      "11-10 14:20:01.000   411   411 I adbd    : adbd service requested '${PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT}'"
    val licenseReal =
      "11-10 14:20:05.123  9876  9876 E BmRunStateHelper: checkLicence: ${PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT}"
    assertFalse(PerfParsers.logcatHasMarker(licenseEcho, PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT))
    assertTrue(
      PerfParsers.logcatHasMarker(
        "$licenseEcho\n$licenseReal",
        PerfParsers.THREEDMARK_LICENSE_FAILURE_TEXT,
        listOf("BmRunStateHelper"),
      )
    )
    assertNotNull(PerfParsers.splitLogcatLine(licenseReal))
  }

  // -------------------------------------------------------------------------
  // Metrics validation, perf_metrics.json, version info
  // -------------------------------------------------------------------------

  @Test
  fun metricValidationAndJsonBuilder() {
    assertEquals(12L, PerfParsers.validateMetric("result_Foo", "12"))
    assertEquals(1.5, PerfParsers.validateMetric("result_Foo", 1.5))
    assertEquals("linux-6.12", PerfParsers.validateMetric("result_InfoHostOs", " linux-6.12 "))
    assertEquals("37", PerfParsers.validateMetric("result_InfoGuestSdk", 37))

    for (badName in listOf("Foo", "result_", "result_Foo-Bar")) {
      assertThrows(IllegalArgumentException::class.java) {
        PerfParsers.validateMetric(badName, 1)
      }
    }
    for (badValue in listOf(null, "abc", Double.NaN, Double.POSITIVE_INFINITY)) {
      assertThrows(IllegalArgumentException::class.java) {
        PerfParsers.validateMetric("result_Foo", badValue)
      }
    }
    for (badInfo in listOf("", null, "   ")) {
      assertThrows(IllegalArgumentException::class.java) {
        PerfParsers.validateMetric("result_InfoHostOs", badInfo)
      }
    }

    val doc =
      PerfParsers.buildMetricsDocument(
        test = "GfxbenchPerfTest#vulkan5High",
        platform = "linux",
        hostBuild = "37.1.8.0",
        guestBuild = "13885561",
        metrics =
          mapOf(
            "result_GfxbenchVulkan5HighScore" to 231L,
            "result_GfxbenchVulkan5HighFps" to "3.55",
            "result_InfoMatrixRow" to "latest_latest",
          ),
        info = mapOf("MatrixRow" to "latest_latest"),
        durationS = 142.3,
      )
    val json = PerfParsers.perfMetricsToJson(doc)
    val validated = PerfParsers.validateMetricsDocumentJson(json)
    assertEquals("GfxbenchPerfTest#vulkan5High", validated.get("test").asString)

    val listJson = PerfParsers.perfMetricsListToJson(listOf(doc))
    assertTrue(listJson.trimStart().startsWith("["))

    assertThrows(IllegalArgumentException::class.java) {
      PerfParsers.validateMetricsDocumentJson("""{"test":"x"}""")
    }
  }

  @Test
  fun medianAndVersionInfoHelpers() {
    assertNull(PerfParsers.median(emptyList()))
    assertEquals(2.0, PerfParsers.median(listOf(3.0, 1.0, 2.0))!!, 1e-6)
    assertEquals(2.5, PerfParsers.median(listOf(4.0, 1.0, 3.0, 2.0))!!, 1e-6)

    val released =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf(
          "port.serial" to "5554",
          "emulator.build" to "16789444",
          "emulator.version" to "37.1.7",
        )
      )
    assertEquals("37.1.7", released.version)
    assertEquals("16789444", released.buildId)

    // Legacy emulator appends a ".0" fourth component; the new launcher does not.
    val legacy =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf("emulator.build" to "14212345", "emulator.version" to "37.4.1.0")
      )
    assertEquals("37.4.1", legacy.version)
    assertEquals("14212345", legacy.buildId)
    for (raw in listOf("37.1.0", "37.4.1", "37.0.0", "37.4.1.1", "37.4.1.0.0", "37.1.0-rc1")) {
      val untouched = PerfParsers.emulatorVersionInfoFromDiscovery(mapOf("emulator.version" to raw))
      assertEquals(raw, untouched.version)
    }

    // Values observed from local (unstamped) builds; the build id is passed through as written.
    val legacyDev =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf("emulator.build" to "standalone-0", "emulator.version" to "37.3.1.0")
      )
    assertEquals("37.3.1", legacyDev.version)
    assertEquals("standalone-0", legacyDev.buildId)
    val launcherDev =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf("emulator.build" to "redacted", "emulator.version" to "37.1.8")
      )
    assertEquals("37.1.8", launcherDev.version)
    assertEquals("redacted", launcherDev.buildId)

    // Non-numeric values are not altered.
    val nonNumeric =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf("emulator.build" to "developer", "emulator.version" to "standalone")
      )
    assertEquals("standalone", nonNumeric.version)
    assertEquals("developer", nonNumeric.buildId)

    val missing = PerfParsers.emulatorVersionInfoFromDiscovery(emptyMap())
    assertEquals("", missing.version)
    assertEquals("", missing.buildId)
    val blank =
      PerfParsers.emulatorVersionInfoFromDiscovery(
        mapOf("emulator.build" to "", "emulator.version" to "  ")
      )
    assertEquals("", blank.version)
    assertEquals("", blank.buildId)
    assertEquals(
      "16789444",
      PerfParsers.emulatorVersionInfoFromDiscovery(mapOf("emulator.build" to "16789444")).buildId,
    )

    val getprop =
      """
      [ro.build.fingerprint]: [google/sdk_gphone64_x86_64/emu64xa:16/BP31/13885561:user/release-keys]
      [ro.build.id]: [BP31]
      [ro.build.version.incremental]: [13885561]
      [ro.build.version.release]: [16]
      [ro.build.version.sdk]: [37]
      """
        .trimIndent()
    val guest = PerfParsers.guestInfoFromGetprop(getprop)
    assertEquals("BP31", guest["GuestBuildId"])
    assertEquals("13885561", guest["GuestIncremental"])
    assertEquals("37", guest["GuestSdk"])
    assertEquals("16", guest["GuestRelease"])

    val sf = "GLES: Google (Virtio-GPU GFXStream), Android Emulator Translator, OpenGL ES 3.1\n"
    assertTrue(PerfParsers.parseGlesRenderer(sf).startsWith("Google (Virtio-GPU GFXStream)"))
    assertEquals(
      "Google (Virtio-GPU GFXStream), Android Emulator Translator, OpenGL ES 3.1",
      PerfParsers.parseGuestRenderer(sf),
    )
    assertEquals(
      "Google (Virtio-GPU GFXStream), Android Emulator Translator, OpenGL ES 3.1",
      PerfParsers.parseGuestRenderer("$sf  Vulkan device initialized: 1\n"),
    )
    assertEquals(
      "SkiaVK",
      PerfParsers.parseGuestRenderer("RenderEngine:\n  Vulkan device initialized: 1\n"),
    )
    assertEquals(
      "SkiaVK",
      PerfParsers.parseGuestRenderer("GLES: unknown\n  Vulkan device initialized: true\n"),
    )
    assertEquals(
      "unknown",
      PerfParsers.parseGuestRenderer("RenderEngine:\n  Vulkan device initialized: 0\n"),
    )
    assertEquals(
      "unknown",
      PerfParsers.parseGuestRenderer("GLES:\n  Vulkan device initialized: 0\n"),
    )
    assertEquals(
      "SkiaVK",
      PerfParsers.parseGuestRenderer("GLES:\n  Vulkan device initialized: 1\n"),
    )
    assertEquals(
      "unknown",
      PerfParsers.parseGuestRenderer("RenderEngine:\n  Vulkan device initialized:\n1\n"),
    )
    assertEquals("unknown", PerfParsers.parseGuestRenderer(""))
  }

  @Test
  fun normalizeGpuNamesAndFormatGpuCard() {
    assertEquals("unknown", PerfParsers.normalizeGpuNames(emptyList()))
    assertEquals("unknown", PerfParsers.normalizeGpuNames(listOf("", "   ", "unknown", "UNKNOWN")))

    // Deduplication, trimming, duplicate leading vendor prefix removal, and deterministic sorting.
    assertEquals(
      "AMD Radeon RX 6800; Intel UHD Graphics 770; NVIDIA GeForce RTX 3080",
      PerfParsers.normalizeGpuNames(
        listOf(
          "  NVIDIA   GeForce RTX 3080 ",
          "Intel UHD Graphics 770",
          "NVIDIA NVIDIA GeForce RTX 3080",
          "AMD Radeon RX 6800",
          "Intel Intel UHD Graphics 770",
          "",
          "unknown",
        )
      ),
    )

    // formatGpuCard avoids repeating the vendor when name already contains it.
    assertEquals(
      "NVIDIA GeForce RTX 3080",
      PerfParsers.formatGpuCard("NVIDIA Corporation (0x10de)", "NVIDIA GeForce RTX 3080"),
    )
    assertEquals(
      "NVIDIA Quadro T1000",
      PerfParsers.formatGpuCard("NVIDIA Corporation", "Quadro T1000"),
    )
    assertEquals(
      "AMD Radeon Pro W6800",
      PerfParsers.formatGpuCard("Advanced Micro Devices, Inc. [AMD/ATI]", "AMD Radeon Pro W6800"),
    )
    assertEquals(
      "AMD Navi 21 [Radeon RX 6800]",
      PerfParsers.formatGpuCard(
        "Advanced Micro Devices, Inc. [AMD/ATI] (0x1002)",
        "Navi 21 [Radeon RX 6800]",
      ),
    )
    assertEquals(
      "llvmpipe",
      PerfParsers.formatGpuCard("unknown", "llvmpipe"),
    )
    assertEquals("", PerfParsers.formatGpuCard("NVIDIA", "unknown"))
    assertEquals("", PerfParsers.formatGpuCard("Red Hat, Inc.", "Virtio SCSI"))
    assertEquals("", PerfParsers.formatGpuCard("unknown", "Red Hat Virtio SCSI"))
    assertEquals("", PerfParsers.formatGpuCard("0x1af4", "virtio  scsi controller"))
    assertEquals(
      "unknown",
      PerfParsers.normalizeGpuNames(
        listOf(PerfParsers.formatGpuCard("Red Hat, Inc.", "Red Hat Virtio SCSI"))
      ),
    )
    assertEquals("Red Hat Virtio GPU", PerfParsers.formatGpuCard("Red Hat, Inc.", "Virtio GPU"))
    assertEquals(200, PerfParsers.normalizeGpuNames(listOf("GPU-" + "X".repeat(250))).length)
  }

  @Test
  fun evaluateGuestGpuHealth() {
    val validSf = "GLES: Google (Virtio-GPU GFXStream), Android Emulator Translator, OpenGL ES 3.1\n"
    // Healthy guest: returns null even if transient ANGLE errors occurred.
    assertNull(
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = validSf,
        angleInitErrorCountOut = "2\n",
      )
    )

    // Healthy SkiaVK RenderEngine without GLES: line:
    assertNull(
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "RenderEngine:\n  Vulkan device initialized: 1\n",
      )
    )
    // Uninitialized SkiaVK or protected-only line without GLES: is unhealthy:
    assertEquals(
      "SurfaceFlinger reports no GLES renderer",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "RenderEngine:\n  Vulkan device initialized: 0\n",
      ),
    )
    assertEquals(
      "SurfaceFlinger reports no GLES renderer",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "GLES:\n  Vulkan device initialized: 0\n",
      ),
    )
    assertEquals(
      "SurfaceFlinger reports no GLES renderer",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "RenderEngine:\n  Vulkan protected device initialized: 1\n",
      ),
    )

    // bootCompleted != 1 with live system_server PID:
    assertEquals(
      "sys.boot_completed is not 1",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "0\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = validSf,
      ),
    )

    // Dead system_server with bootCompleted == 1:
    assertEquals(
      "system_server not running",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "\n",
        surfaceFlingerGlesOut = validSf,
      ),
    )

    // Missing or "unknown" SurfaceFlinger GLES renderer without ANGLE errors (or malformed count):
    assertEquals(
      "SurfaceFlinger reports no GLES renderer",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "",
        angleInitErrorCountOut = "0\n",
      ),
    )
    assertEquals(
      "SurfaceFlinger reports no GLES renderer",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "1\n",
        systemServerPidOut = "567\n",
        surfaceFlingerGlesOut = "GLES: unknown\n",
        angleInitErrorCountOut = "not-a-number\n",
      ),
    )

    // Unbooted + dead system_server + missing SurfaceFlinger GLES renderer + ANGLE errors:
    assertEquals(
      "sys.boot_completed is not 1; system_server not running; SurfaceFlinger reports no GLES renderer; ANGLE Display::initialize errors in logcat (4)",
      PerfParsers.evaluateGuestGpuHealth(
        bootCompleted = "0\n",
        systemServerPidOut = "",
        surfaceFlingerGlesOut = "",
        angleInitErrorCountOut = "4\n",
      ),
    )
  }

  @Test
  fun webGlAquariumSampleHandlesArrayAndScalarFish() {
    val withArrayFish =
      PerfParsers.parseWebGlAquariumSample(
        """{"fps": 42.5, "fish": [1, 100, 500, 1000, 5000, 10000, 15000, 20000, 25000, 30000]}"""
      )!!
    assertEquals(42.5, withArrayFish.fps!!, 1e-6)
    assertNull(withArrayFish.fish)

    val withScalarFish = PerfParsers.parseWebGlAquariumSample("""{"fps": 59.8, "fish": 1000}""")!!
    assertEquals(59.8, withScalarFish.fps!!, 1e-6)
    assertEquals(1000L, withScalarFish.fish)

    val withZeroFps = PerfParsers.parseWebGlAquariumSample("""{"fps": 0, "fish": null}""")!!
    assertNull(withZeroFps.fps)
    assertNull(withZeroFps.fish)

    assertNull(PerfParsers.parseWebGlAquariumSample(""))
    assertNull(PerfParsers.parseWebGlAquariumSample("not json"))
  }

  @Test
  fun remoteDirsForTreeAndChunkShellMkdirCommands() {
    val root = tempFolder.newFolder("gfx_bundle").toPath()
    val localData = root.resolve("data")
    Files.createDirectories(localData.resolve("gfx/scene5_normal/shaders"))
    Files.createDirectories(localData.resolve("empty_dir"))
    Files.writeString(localData.resolve("gfx/scene5_normal/scene_5.xml"), "<scene/>")

    // External directory referenced via symlink inside data/linked_assets.
    val externalTarget = root.resolve("external_textures")
    Files.createDirectories(externalTarget.resolve("astc"))
    Files.writeString(externalTarget.resolve("astc/tex0.bin"), "bin")
    Files.createSymbolicLink(localData.resolve("linked_assets"), externalTarget)

    val remoteRoot = "/storage/emulated/0/Android/data/pkg/files/data"
    val dirs = PerfParsers.remoteDirsForTree(localData, "$remoteRoot/")
    assertEquals(
      listOf(
        "$remoteRoot",
        "$remoteRoot/empty_dir",
        "$remoteRoot/gfx",
        "$remoteRoot/linked_assets",
        "$remoteRoot/gfx/scene5_normal",
        "$remoteRoot/linked_assets/astc",
        "$remoteRoot/gfx/scene5_normal/shaders",
      ),
      dirs,
    )
    assertEquals(dirs.size, dirs.distinct().size)

    // Verify quoting of spaces and single quotes, deduplication, and maxLen chunking.
    assertTrue(PerfParsers.chunkShellMkdirCommands(emptyList()).isEmpty())
    val specialDirs =
      listOf(
        "/sdcard/dir with spaces",
        "/sdcard/quote's_dir",
        "/sdcard/dir with spaces",
      )
    val specialCmds = PerfParsers.chunkShellMkdirCommands(specialDirs)
    assertEquals(
      listOf("mkdir -p '/sdcard/dir with spaces' '/sdcard/quote'\\''s_dir'"),
      specialCmds,
    )

    val manyDirs = (1..30).map { idx -> "/storage/emulated/0/Android/data/pkg/files/data/sub_$idx" }
    val chunked = PerfParsers.chunkShellMkdirCommands(manyDirs, maxLen = 200)
    assertTrue("Expected multiple chunks, got ${chunked.size}", chunked.size > 1)
    for (cmd in chunked) {
      assertTrue("Command exceeded maxLen=200 (${cmd.length}): $cmd", cmd.length <= 200)
      assertTrue(cmd.startsWith("mkdir -p '"))
    }
    val seen =
      chunked.flatMap { cmd ->
        Regex("'([^']*)'").findAll(cmd).map { it.groupValues[1] }.toList()
      }
    assertEquals(manyDirs, seen)
  }
}
