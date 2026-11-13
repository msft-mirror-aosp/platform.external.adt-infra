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

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostFootprintTest {

  @Test
  fun sampleHostCurrentProcessAndInvalidPids() {
    val selfPid = ProcessHandle.current().pid().toInt()
    val sample = HostFootprint.sampleHost(selfPid)
    assertNotNull("Expected non-null OSHI HostSample for JVM PID $selfPid", sample)
    assertTrue("Expected positive RSS MB, got ${sample!!.rssMb}", (sample.rssMb ?: 0.0) > 0.0)
    if (sample.fdCount != null) {
      assertTrue("Expected non-negative fdCount, got ${sample.fdCount}", sample.fdCount!! >= 0)
    }

    assertNull(HostFootprint.sampleHost(0))
    assertNull(HostFootprint.sampleHost(-1))
    assertNull(HostFootprint.sampleHost(999_999_999))
  }

  @Test
  fun computeFootprintMetricsAllFields() {
    val baseline = HostFootprint.HostSample(rssMb = 1000.123, fdCount = 100)
    val peak = HostFootprint.HostSample(rssMb = 1500.456, fdCount = 180)
    val postClose = HostFootprint.HostSample(rssMb = 1050.623, fdCount = 112)

    val metrics =
      HostFootprint.computeFootprintMetrics(
        testPrefix = "GfxbenchVulkan5Normal",
        baseline = baseline,
        peak = peak,
        postClose = postClose,
        guestBaselineMb = 3200.5,
        guestPostCloseMb = 3180.25,
        guestSurfaceFlingerFdBaseline = 50,
        guestSurfaceFlingerFdPostClose = 52,
      )

    assertEquals(1000.12, metrics["result_GfxbenchVulkan5NormalHostRssBaselineMb"])
    assertEquals(1500.46, metrics["result_GfxbenchVulkan5NormalHostRssPeakMb"])
    assertEquals(1050.62, metrics["result_GfxbenchVulkan5NormalHostRssPostCloseMb"])
    assertEquals(50.5, metrics["result_GfxbenchVulkan5NormalHostRssDeltaMb"])
    assertEquals(100, metrics["result_GfxbenchVulkan5NormalHostFdBaseline"])
    assertEquals(180, metrics["result_GfxbenchVulkan5NormalHostFdPeak"])
    assertEquals(112, metrics["result_GfxbenchVulkan5NormalHostFdPostClose"])
    assertEquals(12, metrics["result_GfxbenchVulkan5NormalHostFdDelta"])
    assertEquals(3200.5, metrics["result_GfxbenchVulkan5NormalGuestMemAvailableBaselineMb"])
    assertEquals(3180.25, metrics["result_GfxbenchVulkan5NormalGuestMemAvailablePostCloseMb"])
    assertEquals(50, metrics["result_GfxbenchVulkan5NormalGuestSurfaceFlingerFdBaseline"])
    assertEquals(52, metrics["result_GfxbenchVulkan5NormalGuestSurfaceFlingerFdPostClose"])
    assertEquals(12, metrics.size)
  }

  @Test
  fun samplerLifecycleAndExitedPidGracefulHandling() {
    val step = AtomicInteger(0)
    val hostSamples =
      listOf(
        HostFootprint.HostSample(rssMb = 1000.0, fdCount = 50),
        HostFootprint.HostSample(rssMb = 1005.0, fdCount = 50), // within 2% tolerance -> quiescent
        HostFootprint.HostSample(rssMb = 1400.0, fdCount = 120),
        HostFootprint.HostSample(rssMb = 1100.0, fdCount = 60),
      )

    val sampler =
      HostFootprintSampler(
        pid = 12345,
        intervalMs = 10L,
        guestSampler = { HostFootprint.GuestSample(memAvailableMb = 2500.0, surfaceflingerFds = 40) },
        hostSampler = {
          val idx = step.getAndIncrement().coerceAtMost(hostSamples.lastIndex)
          hostSamples[idx]
        },
      )

    val base = sampler.baseline(settleTimeoutMs = 500L)
    assertEquals(1005.0, base!!.rssMb!!, 1e-6)

    sampler.startPeakSampling()
    Thread.sleep(50L)
    sampler.stopPeakSampling()

    val post = sampler.postClose(settleMs = 0L)
    assertEquals(1100.0, post!!.rssMb!!, 1e-6)

    val m = sampler.metrics("WebGlAquarium")
    assertEquals(1400.0, m["result_WebGlAquariumHostRssPeakMb"])
    assertEquals(120, m["result_WebGlAquariumHostFdPeak"])
    assertEquals(2500.0, m["result_WebGlAquariumGuestMemAvailableBaselineMb"])

    // Missing/exited PID must never crash during baseline, peak sampling, or postClose.
    val missingSampler =
      HostFootprintSampler(
        pid = -1,
        intervalMs = 10L,
        guestSampler = { throw RuntimeException("adb offline") },
        hostSampler = { throw IllegalStateException("should not fail") },
      )
    assertNull(missingSampler.baseline(settleTimeoutMs = 500L))
    missingSampler.startPeakSampling()
    Thread.sleep(20L)
    missingSampler.stopPeakSampling()
    assertNull(missingSampler.postClose(settleMs = 0L))
    assertTrue(missingSampler.metrics("MissingPid").isEmpty())
  }
}
