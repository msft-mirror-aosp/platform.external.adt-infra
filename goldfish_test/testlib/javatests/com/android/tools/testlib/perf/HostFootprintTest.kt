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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
      assertTrue("Expected positive fdCount, got ${sample.fdCount}", sample.fdCount!! > 0)
    }

    assertNull(HostFootprint.sampleHost(0))
    assertNull(HostFootprint.sampleHost(-1))
    assertNull(HostFootprint.sampleHost(999_999_999))

    assertTrue(HostFootprint.isMacOs("Mac OS X"))
    assertTrue(HostFootprint.isMacOs("Darwin"))
    assertFalse(HostFootprint.isMacOs("Linux"))
    assertFalse(HostFootprint.isMacOs("Windows 11"))
  }

  @Test
  fun computeFootprintMetricsEmitsLeakAndPeakOnly() {
    val baseline = HostFootprint.HostSample(rssMb = 1000.123, fdCount = 100)
    val peak = HostFootprint.HostSample(rssMb = 1500.456, fdCount = 180)
    val postClose = HostFootprint.HostSample(rssMb = 1050.623, fdCount = 112)

    val result =
      HostFootprint.FootprintResult(
        baseline = baseline,
        peak = peak,
        postClose = postClose,
        guestBaseline = HostFootprint.GuestSample(memAvailableMb = 3200.5, surfaceflingerFds = 50),
        guestPostClose =
          HostFootprint.GuestSample(memAvailableMb = 3180.25, surfaceflingerFds = 52),
      )

    val metrics = HostFootprint.computeFootprintMetrics("GfxbenchVulkan5Normal", result)
    assertEquals(
      setOf(
        "result_GfxbenchVulkan5NormalHostRssPeakMb",
        "result_GfxbenchVulkan5NormalHostRssPostCloseMb",
        "result_GfxbenchVulkan5NormalHostFdPeak",
        "result_GfxbenchVulkan5NormalHostFdPostClose",
        "result_GfxbenchVulkan5NormalGuestMemAvailablePostCloseMb",
      ),
      metrics.keys,
    )
    assertEquals(1500.46, metrics["result_GfxbenchVulkan5NormalHostRssPeakMb"])
    assertEquals(1050.62, metrics["result_GfxbenchVulkan5NormalHostRssPostCloseMb"])
    assertEquals(180, metrics["result_GfxbenchVulkan5NormalHostFdPeak"])
    assertEquals(112, metrics["result_GfxbenchVulkan5NormalHostFdPostClose"])
    assertEquals(3180.25, metrics["result_GfxbenchVulkan5NormalGuestMemAvailablePostCloseMb"])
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
        guestSampler = { HostFootprint.GuestSample(memAvailableMb = 2500.0, surfaceflingerFds = null) },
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
    assertEquals(1100.0, m["result_WebGlAquariumHostRssPostCloseMb"])
    assertEquals(120, m["result_WebGlAquariumHostFdPeak"])
    assertEquals(60, m["result_WebGlAquariumHostFdPostClose"])
    assertEquals(2500.0, m["result_WebGlAquariumGuestMemAvailablePostCloseMb"])
    assertEquals(5, m.size)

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

  @Test
  fun postCloseExceedingPriorSamplesUpdatesPeak() {
    val currentSample =
      AtomicReference(HostFootprint.HostSample(rssMb = 1000.0, fdCount = 50))
    val sampledDuringRun = CountDownLatch(1)

    val sampler =
      HostFootprintSampler(
        pid = 12345,
        intervalMs = 5L,
        hostSampler = {
          val s = currentSample.get()
          if (s.rssMb == 1200.0) sampledDuringRun.countDown()
          s
        },
      )

    sampler.baseline(settleTimeoutMs = 500L)
    currentSample.set(HostFootprint.HostSample(rssMb = 1200.0, fdCount = 80))
    sampler.startPeakSampling()
    assertTrue(sampledDuringRun.await(2, TimeUnit.SECONDS))
    sampler.stopPeakSampling()

    currentSample.set(HostFootprint.HostSample(rssMb = 1350.0, fdCount = 95))
    val post = sampler.postClose(settleMs = 0L)

    assertEquals(1350.0, post!!.rssMb!!, 1e-6)
    assertEquals(95, post.fdCount)
    assertEquals(post, sampler.result().peak)

    val m = sampler.metrics("3DMarkWildLife")
    assertEquals(1350.0, m["result_3DMarkWildLifeHostRssPeakMb"])
    assertEquals(1350.0, m["result_3DMarkWildLifeHostRssPostCloseMb"])
    assertEquals(95, m["result_3DMarkWildLifeHostFdPeak"])
    assertEquals(95, m["result_3DMarkWildLifeHostFdPostClose"])
  }

  @Test
  fun parseLsofFdCountCountsNumericDescriptorsOnly() {
    // Pure `lsof -Pan -w -p <pid> -Ff` output on macOS (lsof >= 4.94: no `n...` lines).
    val lsofFfOut =
      """
      p48210
      fcwd
      frtd
      ftxt
      ftxt
      fmem
      ferr
      f0
      f1
      f2
      """
        .trimIndent()
    assertEquals(3, HostFootprint.parseLsofFdCount(lsofFfOut))

    // Combined `-Ffn` output (with `n...` name lines).
    val lsofFfnOut =
      """
      p48210
      fcwd
      n/Users/runner/Android/Sdk/emulator
      frtd
      n/
      ftxt
      n/Users/runner/Android/Sdk/emulator/qemu/darwin-aarch64/qemu-system-aarch64
      ftxt
      n/usr/lib/dyld
      fmem
      n/private/var/db/timezone/icutz/icutz44l.dat
      ferr
      n/dev/null
      f0
      n/dev/null
      f1
      n/tmp/emu.log
      f2
      n/tmp/emu.log
      f14
      n127.0.0.1:5554->127.0.0.1:51234
      f203
      nf999
      """
        .trimIndent()
    assertEquals(5, HostFootprint.parseLsofFdCount(lsofFfnOut))
    assertEquals(2, HostFootprint.parseLsofFdCount("p1\r\nfcwd\r\nf0\r\nf12\r\n"))

    val nonNumericOnly =
      """
      p48210
      fcwd
      n/
      ftxt
      n/bin/zsh
      fmem
      f12a
      f-1
       f3
      """
        .trimIndent()
    assertNull(HostFootprint.parseLsofFdCount(nonNumericOnly))
    assertNull(HostFootprint.parseLsofFdCount(""))
    assertNull(HostFootprint.parseLsofFdCount("\n  \n"))
  }
}
