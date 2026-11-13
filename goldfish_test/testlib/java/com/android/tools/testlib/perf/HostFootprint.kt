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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import oshi.SystemInfo
import oshi.software.os.OSProcess
import oshi.software.os.OperatingSystem

object HostFootprint {

  data class HostSample(
    val rssMb: Double? = null,
    val fdCount: Int? = null,
  )

  data class GuestSample(
    val memAvailableMb: Double? = null,
    val surfaceflingerFds: Int? = null,
  )

  data class FootprintResult(
    val baseline: HostSample? = null,
    val peak: HostSample? = null,
    val postClose: HostSample? = null,
    val guestBaseline: GuestSample? = null,
    val guestPostClose: GuestSample? = null,
  )

  /**
   * Samples host RSS (MB) and open file descriptor / handle count for [pid] via OSHI.
   *
   * Returns `null` when [pid] is invalid, exited, or yields neither RSS nor open file count.
   */
  fun sampleHost(
    pid: Int,
    os: OperatingSystem = SystemInfo().operatingSystem,
  ): HostSample? {
    if (pid <= 0) return null
    val proc = os.getProcess(pid) ?: return null
    if (proc.state == OSProcess.State.INVALID) return null
    val rssMb = proc.residentSetSize.takeIf { it > 0L }?.let { it.toDouble() / (1024.0 * 1024.0) }
    val fdCount = proc.openFiles.takeIf { it >= 0L }?.toInt()
    if (rssMb == null && fdCount == null) return null
    return HostSample(rssMb = rssMb, fdCount = fdCount)
  }

  /** Queries OSHI `hardware.graphicsCards` and returns a normalized `"; "`-joined GPU string. */
  fun sampleHostGpu(): String {
    return runCatching {
        val cards =
          SystemInfo().hardware.graphicsCards.map { card ->
            PerfParsers.formatGpuCard(card.vendor, card.name)
          }
        PerfParsers.normalizeGpuNames(cards)
      }
      .getOrDefault("unknown")
  }

  private fun round2(v: Double): Double = round(v * 100.0) / 100.0

  /** Computes `result_<TestPrefix>Host...` / `...Guest...` metrics from footprint samples. */
  fun computeFootprintMetrics(
    testPrefix: String,
    baseline: HostSample?,
    peak: HostSample?,
    postClose: HostSample?,
    guestBaselineMb: Double? = null,
    guestPostCloseMb: Double? = null,
    guestSurfaceFlingerFdBaseline: Int? = null,
    guestSurfaceFlingerFdPostClose: Int? = null,
  ): Map<String, Number> {
    val base = PerfParsers.METRIC_PREFIX + PerfParsers.camelCase(testPrefix)
    val out = linkedMapOf<String, Number>()

    fun putDouble(suffix: String, value: Double?) {
      if (value != null && value.isFinite()) {
        out[base + suffix] = round2(value)
      }
    }

    fun putInt(suffix: String, value: Int?) {
      if (value != null) {
        out[base + suffix] = value
      }
    }

    putDouble("HostRssBaselineMb", baseline?.rssMb)
    putDouble("HostRssPeakMb", peak?.rssMb)
    putDouble("HostRssPostCloseMb", postClose?.rssMb)
    if (baseline?.rssMb != null && postClose?.rssMb != null) {
      putDouble("HostRssDeltaMb", postClose.rssMb - baseline.rssMb)
    }

    putInt("HostFdBaseline", baseline?.fdCount)
    putInt("HostFdPeak", peak?.fdCount)
    putInt("HostFdPostClose", postClose?.fdCount)
    if (baseline?.fdCount != null && postClose?.fdCount != null) {
      putInt("HostFdDelta", postClose.fdCount - baseline.fdCount)
    }

    putDouble("GuestMemAvailableBaselineMb", guestBaselineMb)
    putDouble("GuestMemAvailablePostCloseMb", guestPostCloseMb)
    putInt("GuestSurfaceFlingerFdBaseline", guestSurfaceFlingerFdBaseline)
    putInt("GuestSurfaceFlingerFdPostClose", guestSurfaceFlingerFdPostClose)
    return out
  }

  /** Overload taking a [FootprintResult]. */
  fun computeFootprintMetrics(testPrefix: String, result: FootprintResult): Map<String, Number> {
    return computeFootprintMetrics(
      testPrefix = testPrefix,
      baseline = result.baseline,
      peak = result.peak,
      postClose = result.postClose,
      guestBaselineMb = result.guestBaseline?.memAvailableMb,
      guestPostCloseMb = result.guestPostClose?.memAvailableMb,
      guestSurfaceFlingerFdBaseline = result.guestBaseline?.surfaceflingerFds,
      guestSurfaceFlingerFdPostClose = result.guestPostClose?.surfaceflingerFds,
    )
  }
}

/**
 * Samples the QEMU host (and optional guest) memory/FD footprint around a benchmark run.
 *
 * Typical use:
 * ```kotlin
 * val sampler = HostFootprintSampler(qemuPid, guestSampler = { ... })
 * sampler.baseline()
 * sampler.startPeakSampling()
 * ... run benchmark ...
 * sampler.stopPeakSampling()
 * sampler.postClose()
 * val metrics = sampler.metrics("GfxbenchVulkan5Normal")
 * ```
 */
class HostFootprintSampler(
  val pid: Int,
  private val intervalMs: Long = 2_000L,
  private val guestSampler: (() -> HostFootprint.GuestSample)? = null,
  private val hostSampler: (Int) -> HostFootprint.HostSample? = { HostFootprint.sampleHost(it) },
) {
  private val lock = Any()
  private var baselineSample: HostFootprint.HostSample? = null
  private var postCloseSample: HostFootprint.HostSample? = null
  private var peakRssMb: Double? = null
  private var peakFdCount: Int? = null
  private var guestBaseline: HostFootprint.GuestSample? = null
  private var guestPostClose: HostFootprint.GuestSample? = null

  private var thread: Thread? = null
  @Volatile private var stopLatch: CountDownLatch? = null

  private fun safeHostSample(): HostFootprint.HostSample? {
    if (pid <= 0) return null
    return runCatching { hostSampler(pid) }.getOrNull()
  }

  private fun safeGuestSample(): HostFootprint.GuestSample? {
    val sampler = guestSampler ?: return null
    return runCatching { sampler() }.getOrNull()
  }

  private fun record(sample: HostFootprint.HostSample?) {
    if (sample == null) return
    synchronized(lock) {
      sample.rssMb?.let { rss ->
        if (peakRssMb == null || rss > peakRssMb!!) peakRssMb = rss
      }
      sample.fdCount?.let { fds ->
        if (peakFdCount == null || fds > peakFdCount!!) peakFdCount = fds
      }
    }
  }

  /**
   * Waits until host RSS is quiescent (two consecutive samples within [tolerance]) up to
   * [settleTimeoutMs], then samples guest baseline if configured.
   */
  fun baseline(
    settleTimeoutMs: Long = 30_000L,
    tolerance: Double = 0.02,
  ): HostFootprint.HostSample? {
    val deadline = System.currentTimeMillis() + settleTimeoutMs
    var previous = safeHostSample()
    var current = previous
    if (pid > 0 && previous?.rssMb != null) {
      while (System.currentTimeMillis() < deadline) {
        if (intervalMs > 0) Thread.sleep(intervalMs)
        current = safeHostSample()
        val prevRss = previous?.rssMb
        val curRss = current?.rssMb ?: break
        if (prevRss != null && abs(curRss - prevRss) <= tolerance * max(prevRss, 1.0)) {
          break
        }
        previous = current
      }
    }
    val guest = safeGuestSample()
    synchronized(lock) {
      baselineSample = current
      guestBaseline = guest
    }
    return current
  }

  /** Starts background peak polling every [intervalMs] ms. Safe to call multiple times. */
  fun startPeakSampling() {
    synchronized(lock) {
      if (thread != null) return
      baselineSample?.let { record(it) }
      val latch = CountDownLatch(1)
      stopLatch = latch
      val t =
        Thread(
            {
              while (latch.count > 0) {
                record(safeHostSample())
                if (intervalMs <= 0) break
                latch.await(intervalMs, TimeUnit.MILLISECONDS)
              }
            },
            "footprint-sampler",
          )
          .apply {
            isDaemon = true
            start()
          }
      thread = t
    }
  }

  /** Stops background peak polling and takes one final sample. */
  fun stopPeakSampling() {
    val t: Thread?
    val latch: CountDownLatch?
    synchronized(lock) {
      t = thread
      latch = stopLatch
      thread = null
      stopLatch = null
    }
    if (t != null) {
      latch?.countDown()
      runCatching { t.join(max(intervalMs * 3, 1_000L)) }
      record(safeHostSample())
    }
  }

  /** Samples host and guest after the benchmark app has closed (after optional [settleMs] delay). */
  fun postClose(settleMs: Long = 5_000L): HostFootprint.HostSample? {
    if (settleMs > 0) Thread.sleep(settleMs)
    val host = safeHostSample()
    val guest = safeGuestSample()
    synchronized(lock) {
      postCloseSample = host
      guestPostClose = guest
    }
    return host
  }

  fun result(): HostFootprint.FootprintResult {
    synchronized(lock) {
      val peak =
        if (peakRssMb != null || peakFdCount != null) {
          HostFootprint.HostSample(rssMb = peakRssMb, fdCount = peakFdCount)
        } else {
          null
        }
      return HostFootprint.FootprintResult(
        baseline = baselineSample,
        peak = peak,
        postClose = postCloseSample,
        guestBaseline = guestBaseline,
        guestPostClose = guestPostClose,
      )
    }
  }

  fun metrics(testPrefix: String): Map<String, Number> {
    return HostFootprint.computeFootprintMetrics(testPrefix, result())
  }
}
