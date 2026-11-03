package com.android.tools.testlib.image

import java.awt.BasicStroke
import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class FuzzyImageComparatorTest {
  private val comparator = FuzzyImageComparator()

  @Test
  fun identicalImagesMatch() {
    val result = comparator.compare(scene(), scene())
    assertTrue(result.toString(), result.passed)
    assertEquals(0, result.differentPixels)
    assertEquals(0, result.maxChannelDelta)
    assertTrue(result.psnr.isInfinite())
  }

  @Test
  fun smallChannelDifferencesMatch() {
    val golden = scene()
    val random = Random(1234)
    val actual = map(golden) { rgb -> offsetChannels(rgb) { random.nextInt(17) - 8 } }
    val result = comparator.compare(actual, golden)
    assertTrue(result.toString(), result.passed)
    assertEquals(0, result.differentPixels)
    assertTrue(result.maxChannelDelta > 0)
  }

  @Test
  fun edgesMovedByOnePixelMatch() {
    val golden = scene()
    val result = comparator.compare(shift(golden, dx = 1, dy = 1), golden)
    assertTrue(result.toString(), result.passed)
  }

  @Test
  fun missingSpriteFailsTheBlockCheck() {
    val golden = scene(sprite = true)
    val result = comparator.compare(scene(sprite = false), golden)
    assertFalse(result.toString(), result.passed)
    // Too small to fail the whole image check on its own.
    assertTrue(
      result.toString(),
      result.differentPixelsPercent < FuzzyImageComparator.DEFAULT_MAX_DIFFERENT_PIXELS_PERCENT,
    )
    assertTrue(result.failure!!, result.failure!!.contains("block"))
    assertTrue(result.isDifferent(SPRITE_X + SPRITE_SIZE / 2, SPRITE_Y + SPRITE_SIZE / 2))
  }

  @Test
  fun missingThinLineIsMarkedDifferent() {
    // The screenshot's background color appears next to the line in the golden image, so only
    // checking the golden neighborhood would accept the missing line; the reverse check catches it.
    val golden = scene(line = true)
    val result = comparator.compare(scene(line = false), golden)
    assertTrue(result.toString(), result.differentPixels > 0)
    assertTrue((LINE_MID_Y - 1..LINE_MID_Y + 1).any { result.isDifferent(LINE_MID_X, it) })
  }

  @Test
  fun wrongColorsFail() {
    val golden = scene()
    val swapped = map(golden) { rgb ->
      ((rgb and 0xff) shl 16) or (rgb and 0xff00) or ((rgb shr 16) and 0xff)
    }
    val result = comparator.compare(swapped, golden)
    assertFalse(result.toString(), result.passed)
    assertTrue(result.failure!!, result.failure!!.contains("of pixels differ"))
  }

  @Test
  fun blackImageFails() {
    val golden = scene()
    val black = BufferedImage(golden.width, golden.height, BufferedImage.TYPE_INT_RGB)
    assertFalse(comparator.compare(black, golden).passed)
  }

  @Test
  fun diffImageMarksDifferingPixelsInRed() {
    val golden = scene(sprite = true)
    val result = comparator.compare(scene(sprite = false), golden)
    val diff = comparator.diffImage(golden, result)
    val center = diff.getRGB(SPRITE_X + SPRITE_SIZE / 2, SPRITE_Y + SPRITE_SIZE / 2)
    assertEquals(0xff0000, center and 0xffffff)
    val unchanged = diff.getRGB(5, 5)
    assertEquals((unchanged shr 16) and 0xff, unchanged and 0xff)
  }

  @Test
  fun sizeMismatchIsRejected() {
    try {
      comparator.compare(
        BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB),
        BufferedImage(10, 11, BufferedImage.TYPE_INT_RGB),
      )
      fail("Expected an IllegalArgumentException")
    } catch (expected: IllegalArgumentException) {
      // Expected.
    }
  }

  /** A gradient background with an anti-aliased oval, a thin line and a small sprite. */
  private fun scene(sprite: Boolean = true, line: Boolean = true): BufferedImage {
    val image = BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
      g.paint =
        GradientPaint(
          0f,
          0f,
          Color(20, 40, 90),
          WIDTH.toFloat(),
          HEIGHT.toFloat(),
          Color(90, 160, 200),
        )
      g.fillRect(0, 0, WIDTH, HEIGHT)
      g.color = Color(220, 60, 40)
      g.fillOval(40, 30, 120, 90)
      if (line) {
        g.color = Color.WHITE
        g.stroke = BasicStroke(1f)
        g.drawLine(10, 200, 300, 150)
      }
      if (sprite) {
        g.color = Color(250, 210, 30)
        g.fillRect(SPRITE_X, SPRITE_Y, SPRITE_SIZE, SPRITE_SIZE)
      }
    } finally {
      g.dispose()
    }
    return image
  }

  private fun map(image: BufferedImage, transform: (Int) -> Int): BufferedImage {
    val out = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until image.height) {
      for (x in 0 until image.width) {
        out.setRGB(x, y, transform(image.getRGB(x, y)))
      }
    }
    return out
  }

  /** [image] moved by ([dx], [dy]), repeating the edge pixels. */
  private fun shift(image: BufferedImage, dx: Int, dy: Int): BufferedImage {
    val out = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until image.height) {
      for (x in 0 until image.width) {
        val sx = (x - dx).coerceIn(0, image.width - 1)
        val sy = (y - dy).coerceIn(0, image.height - 1)
        out.setRGB(x, y, image.getRGB(sx, sy))
      }
    }
    return out
  }

  private fun offsetChannels(rgb: Int, offset: () -> Int): Int {
    var out = 0
    for (shift in intArrayOf(16, 8, 0)) {
      val channel = (((rgb shr shift) and 0xff) + offset()).coerceIn(0, 255)
      out = out or (channel shl shift)
    }
    return out
  }

  private companion object {
    const val WIDTH = 320
    const val HEIGHT = 240
    // Inside the 32x32 block at (224, 32), away from the oval and the line.
    const val SPRITE_X = 226
    const val SPRITE_Y = 34
    const val SPRITE_SIZE = 20
    // Middle of the line from (10, 200) to (300, 150).
    const val LINE_MID_X = 155
    const val LINE_MID_Y = 175
  }
}
