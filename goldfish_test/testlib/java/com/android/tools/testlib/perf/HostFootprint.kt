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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.round
import oshi.SystemInfo
import oshi.software.os.OSProcess
import oshi.software.os.OperatingSystem

object HostFootprint {

  private val LSOF_FD_LINE_RE = Regex("^f\\d+$")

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

  fun isMacOs(osName: String = System.getProperty("os.name") ?: ""): Boolean {
    return osName.contains("mac", ignoreCase = true) ||
      osName.contains("darwin", ignoreCase = true)
  }

  /**
   * Parses `lsof -Ff` (or `-Ffn`) stdout and counts numeric file-descriptor lines matching
   * `^f\d+$` (excluding `fcwd`, `ftxt`, `fmem`, `frtd`, etc.). Returns `null` when `0` or empty.
   */
  fun parseLsofFdCount(output: String): Int? {
    if (output.isEmpty()) return null
    val count =
      output.lineSequence().count { line ->
        LSOF_FD_LINE_RE.matches(line.trimEnd('\r'))
      }
    return count.takeIf { it > 0 }
  }

  private fun sampleMacOsFdCount(pid: Int): Int? {
    if (pid <= 0) return null
    return runCatching {
        val proc =
          ProcessBuilder("/usr/sbin/lsof", "-Pan", "-w", "-p", pid.toString(), "-Ff")
            .redirectErrorStream(false)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        fun joinReader(reader: Thread, timeoutMs: Long): Boolean {
          return try {
            reader.join(timeoutMs)
            true
          } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            false
          }
        }
        try {
          runCatching { proc.outputStream.close() }
          val stdoutRef = AtomicReference("")
          val reader =
            Thread(
                {
                  val text =
                    runCatching {
                        proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                      }
                      .getOrDefault("")
                  stdoutRef.set(text)
                },
                "lsof-fd-reader",
              )
              .apply {
                isDaemon = true
                start()
              }
          val finished =
            try {
              proc.waitFor(5, TimeUnit.SECONDS)
            } catch (ie: InterruptedException) {
              proc.destroyForcibly()
              runCatching { proc.inputStream.close() }
              Thread.currentThread().interrupt()
              return null
            }
          if (!finished) {
            proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            joinReader(reader, 500)
            return null
          }
          if (!joinReader(reader, 1_000)) {
            return null
          }
          if (reader.isAlive) {
            runCatching { proc.inputStream.close() }
            joinReader(reader, 200)
            return null
          }
          parseLsofFdCount(stdoutRef.get())
        } finally {
          runCatching { proc.outputStream.close() }
          runCatching { proc.inputStream.close() }
          if (proc.isAlive) {
            proc.destroyForcibly()
          }
        }
      }
      .getOrNull()
  }

  /**
   * Samples host RSS (MB) and open file descriptor / handle count for [pid] via OSHI (using
   * `/usr/sbin/lsof -Pan -w -p <pid> -Ff` for `fdCount` on macOS where OSHI's `proc.openFiles`
   * returns a broken constant).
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
    val fdCount =
      if (isMacOs()) {
        sampleMacOsFdCount(pid)
      } else {
        proc.openFiles.takeIf { it > 0L }?.toInt()
      }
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

  /**
   * Computes the 5 peak + post-close leak metrics (`HostRssPeakMb`, `HostRssPostCloseMb`,
   * `HostFdPeak`, `HostFdPostClose`, `GuestMemAvailablePostCloseMb`) from footprint samples.
   */
  fun computeFootprintMetrics(
    testPrefix: String,
    peak: HostSample?,
    postClose: HostSample?,
    guestPostCloseMb: Double? = null,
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

    putDouble("HostRssPeakMb", peak?.rssMb)
    putDouble("HostRssPostCloseMb", postClose?.rssMb)
    putInt("HostFdPeak", peak?.fdCount)
    putInt("HostFdPostClose", postClose?.fdCount)
    putDouble("GuestMemAvailablePostCloseMb", guestPostCloseMb)
    return out
  }

  /** Overload taking a [FootprintResult]. */
  fun computeFootprintMetrics(testPrefix: String, result: FootprintResult): Map<String, Number> {
    return computeFootprintMetrics(
      testPrefix = testPrefix,
      peak = result.peak,
      postClose = result.postClose,
      guestPostCloseMb = result.guestPostClose?.memAvailableMb,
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
    record(host)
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
