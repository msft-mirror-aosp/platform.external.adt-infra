package com.android.tools.testlib.image

import java.awt.image.BufferedImage
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Fuzzy comparison of a rendered screenshot with a golden image.
 *
 * Tolerates the differences expected between GPU drivers and driver versions (rounding, texture
 * filtering precision, anti-aliased edges that move by a pixel), but not missing, extra or
 * miscolored content:
 * - A pixel matches if none of its channels differs from the golden pixel by more than
 *   [pixelDeltaThreshold].
 * - Otherwise it still matches if its color is found within [neighborhoodRadius] pixels in the
 *   golden image and the golden color is found within [neighborhoodRadius] pixels in the
 *   screenshot. Checking both directions catches thin features missing from either image.
 *
 * The comparison fails if more than [maxDifferentPixelsPercent] of all pixels differ (e.g. wrong
 * colors or a missing layer), or if more than [maxBlockDifferentPixelsPercent] of the pixels of a
 * [blockSize] x [blockSize] block differ (a localized error, such as a missing sprite, that is
 * small relative to the whole image).
 */
class FuzzyImageComparator(
  private val pixelDeltaThreshold: Int = DEFAULT_PIXEL_DELTA_THRESHOLD,
  private val neighborhoodRadius: Int = DEFAULT_NEIGHBORHOOD_RADIUS,
  private val maxDifferentPixelsPercent: Double = DEFAULT_MAX_DIFFERENT_PIXELS_PERCENT,
  private val blockSize: Int = DEFAULT_BLOCK_SIZE,
  private val maxBlockDifferentPixelsPercent: Double = DEFAULT_MAX_BLOCK_DIFFERENT_PIXELS_PERCENT,
) {
  init {
    require(pixelDeltaThreshold in 0..255) { "pixelDeltaThreshold must be in [0, 255]" }
    require(neighborhoodRadius >= 0) { "neighborhoodRadius must not be negative" }
    require(blockSize > 0) { "blockSize must be positive" }
  }

  /** The outcome of [compare]. */
  class Result
  internal constructor(
    val width: Int,
    val height: Int,
    /** Pixels that differ even with the neighborhood tolerance. */
    val differentPixels: Int,
    val differentPixelsPercent: Double,
    val blockSize: Int,
    /** Differing pixels of the worst block, in percent of a full block. */
    val worstBlockPercent: Double,
    /** Top-left corner of the worst block. */
    val worstBlockX: Int,
    val worstBlockY: Int,
    /** Largest difference of any channel of any pixel, before the neighborhood tolerance. */
    val maxChannelDelta: Int,
    /** Peak signal-to-noise ratio in dB, infinite for identical images. */
    val psnr: Double,
    /** Why the images don't match, or null if they do. */
    val failure: String?,
    internal val differentMask: BooleanArray,
  ) {
    val passed: Boolean
      get() = failure == null

    fun isDifferent(x: Int, y: Int): Boolean = differentMask[y * width + x]

    override fun toString(): String =
      String.format(
        Locale.US,
        "%.3f%% of pixels differ (%d), worst %dx%d block %.1f%% at (%d, %d), " +
          "max channel delta %d, PSNR %s",
        differentPixelsPercent,
        differentPixels,
        blockSize,
        blockSize,
        worstBlockPercent,
        worstBlockX,
        worstBlockY,
        maxChannelDelta,
        if (psnr.isInfinite()) "inf" else String.format(Locale.US, "%.1f dB", psnr),
      )
  }

  /** Compares [actual] with [golden], which must have the same size. */
  fun compare(actual: BufferedImage, golden: BufferedImage): Result {
    require(actual.width == golden.width && actual.height == golden.height) {
      "Size mismatch: ${actual.width}x${actual.height} vs golden ${golden.width}x${golden.height}"
    }
    require(actual.width > 0 && actual.height > 0) { "Empty image" }
    val width = actual.width
    val height = actual.height
    val a = actual.getRGB(0, 0, width, height, null, 0, width)
    val g = golden.getRGB(0, 0, width, height, null, 0, width)
    val mask = BooleanArray(width * height)
    val blocksX = (width + blockSize - 1) / blockSize
    val blockCounts = IntArray(blocksX * ((height + blockSize - 1) / blockSize))
    var different = 0
    var maxDelta = 0
    var sumSquares = 0L
    for (y in 0 until height) {
      for (x in 0 until width) {
        val i = y * width + x
        val p = a[i]
        val q = g[i]
        if (((p xor q) and 0xffffff) == 0) continue
        val dr = abs(((p shr 16) and 0xff) - ((q shr 16) and 0xff))
        val dg = abs(((p shr 8) and 0xff) - ((q shr 8) and 0xff))
        val db = abs((p and 0xff) - (q and 0xff))
        sumSquares += dr * dr + dg * dg + db * db
        val delta = max(dr, max(dg, db))
        maxDelta = max(maxDelta, delta)
        if (delta <= pixelDeltaThreshold) continue
        if (
          neighborhoodRadius > 0 &&
            hasMatchNear(p, g, width, height, x, y) &&
            hasMatchNear(q, a, width, height, x, y)
        ) {
          continue
        }
        mask[i] = true
        different++
        blockCounts[(y / blockSize) * blocksX + x / blockSize]++
      }
    }

    var worstBlock = 0
    for (b in blockCounts.indices) {
      if (blockCounts[b] > blockCounts[worstBlock]) worstBlock = b
    }
    val totalPixels = width.toLong() * height
    val differentPercent = 100.0 * different / totalPixels
    // Relative to a full block, so the partial blocks at the right and bottom edges can't fail
    // the comparison with a handful of differing pixels.
    val worstBlockPercent = 100.0 * blockCounts[worstBlock] / (blockSize * blockSize)
    val worstBlockX = (worstBlock % blocksX) * blockSize
    val worstBlockY = (worstBlock / blocksX) * blockSize
    val mse = sumSquares.toDouble() / (totalPixels * 3)
    val psnr = if (mse == 0.0) Double.POSITIVE_INFINITY else 10 * log10(255.0 * 255.0 / mse)
    val failure =
      when {
        differentPercent > maxDifferentPixelsPercent ->
          String.format(
            Locale.US,
            "%.3f%% of pixels differ (limit %.3f%%)",
            differentPercent,
            maxDifferentPixelsPercent,
          )
        worstBlockPercent > maxBlockDifferentPixelsPercent ->
          String.format(
            Locale.US,
            "%.1f%% of the %dx%d block at (%d, %d) differs (limit %.1f%%)",
            worstBlockPercent,
            blockSize,
            blockSize,
            worstBlockX,
            worstBlockY,
            maxBlockDifferentPixelsPercent,
          )
        else -> null
      }
    return Result(
      width,
      height,
      different,
      differentPercent,
      blockSize,
      worstBlockPercent,
      worstBlockX,
      worstBlockY,
      maxDelta,
      psnr,
      failure,
      mask,
    )
  }

  /** [golden] dimmed to gray with the differing pixels in red, for triaging a mismatch. */
  fun diffImage(golden: BufferedImage, result: Result): BufferedImage {
    val width = result.width
    val height = result.height
    val g = golden.getRGB(0, 0, width, height, null, 0, width)
    val out = IntArray(width * height)
    for (i in out.indices) {
      out[i] =
        if (result.differentMask[i]) {
          0xff0000
        } else {
          val c = g[i]
          val luma =
            (299 * ((c shr 16) and 0xff) + 587 * ((c shr 8) and 0xff) + 114 * (c and 0xff)) / 1000
          val v = 32 + luma / 4
          (v shl 16) or (v shl 8) or v
        }
    }
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    image.setRGB(0, 0, width, height, out, 0, width)
    return image
  }

  /** Whether a pixel within [neighborhoodRadius] of ([x], [y]) in [pixels] matches [color]. */
  private fun hasMatchNear(
    color: Int,
    pixels: IntArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
  ): Boolean {
    for (ny in max(0, y - neighborhoodRadius)..min(height - 1, y + neighborhoodRadius)) {
      val row = ny * width
      for (nx in max(0, x - neighborhoodRadius)..min(width - 1, x + neighborhoodRadius)) {
        if (maxChannelDelta(color, pixels[row + nx]) <= pixelDeltaThreshold) return true
      }
    }
    return false
  }

  companion object {
    const val DEFAULT_PIXEL_DELTA_THRESHOLD = 16
    const val DEFAULT_NEIGHBORHOOD_RADIUS = 1
    const val DEFAULT_MAX_DIFFERENT_PIXELS_PERCENT = 1.0
    const val DEFAULT_BLOCK_SIZE = 32
    const val DEFAULT_MAX_BLOCK_DIFFERENT_PIXELS_PERCENT = 25.0

    private fun maxChannelDelta(p: Int, q: Int): Int =
      max(
        abs(((p shr 16) and 0xff) - ((q shr 16) and 0xff)),
        max(abs(((p shr 8) and 0xff) - ((q shr 8) and 0xff)), abs((p and 0xff) - (q and 0xff))),
      )
  }
}
