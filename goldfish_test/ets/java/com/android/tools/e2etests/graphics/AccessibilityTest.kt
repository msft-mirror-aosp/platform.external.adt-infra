package com.android.tools.e2etests.graphics

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorage
import androidx.test.platform.io.PlatformTestStorageRegistry
import androidx.test.uiautomator.UiDevice
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.tools.e2etests.grpc.EmulatorController
import com.android.tools.testlib.emu.Adb
import com.android.tools.testlib.emu.eventually
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test

val TAG = "AccessibilityTest"

class AccessibilityTest {
  val inst = InstrumentationRegistry.getInstrumentation()
  val adb = Adb(inst.getUiAutomation())
  val device = UiDevice.getInstance(inst)
  val testStorage: PlatformTestStorage = PlatformTestStorageRegistry.getInstance()

  @Before
  fun setUp() {
    setAccessibilityDisplayInversion(false)
    device.pressHome()
    device.waitForIdle()
  }

  @After
  fun tearDown() {
    setAccessibilityDisplayInversion(false)
  }

  @Test
  fun accessibilityDisplayInversion() {
    // Wait for the screen to settle before capturing the baseline screenshot.
    var prevScreen = decodeScreenshot(getScreenshot())
    eventually(15, 200) {
      val currScreen = decodeScreenshot(getScreenshot())
      val settled = fuzzyImageCompare(prevScreen, currScreen) > 0.99
      prevScreen = currScreen
      settled
    }

    // 1. Take initial screenshot (Screen A)
    Log.i(TAG, "Taking initial screenshot (Screen A)...")
    val screenA = saveScreenshot("accessibilityDisplayInversion_screen_a.png", getScreenshot())
    Log.i(TAG, "Screen A taken.")

    // 2. Invert colors
    Log.i(TAG, "Enabling display inversion...")
    setAccessibilityDisplayInversion(true)

    // 3. Take inverted screenshot (Screen B)
    Log.i(TAG, "Taking inverted screenshot (Screen B)...")
    var screenBImage = getScreenshot()
    var similarityAB = 1.0
    Assert.assertTrue(
      "Inverted screen should be different from original.",
      eventually(30, 200) {
        screenBImage = getScreenshot()
        val screenB = decodeScreenshot(screenBImage)
        similarityAB = fuzzyImageCompare(screenA, screenB)
        similarityAB < 0.8
      },
    )
    saveScreenshot("accessibilityDisplayInversion_screen_b.png", screenBImage)
    Log.i(TAG, "Screen B taken.")

    // 4. Disable display inversion (restore)
    Log.i(TAG, "Disabling display inversion (restoring)...")
    setAccessibilityDisplayInversion(false)

    // 5. Take restored screenshot (Screen C)
    Log.i(TAG, "Taking restored screenshot (Screen C)...")
    var screenCImage = getScreenshot()
    var similarityAC = 0.0
    Assert.assertTrue(
      "Restored screen should be similar to original.",
      eventually(30, 200) {
        screenCImage = getScreenshot()
        val screenC = decodeScreenshot(screenCImage)
        similarityAC = fuzzyImageCompare(screenA, screenC)
        similarityAC >= 0.85
      },
    )
    saveScreenshot("accessibilityDisplayInversion_screen_c.png", screenCImage)
    Log.i(TAG, "Screen C taken.")
  }

  fun setAccessibilityDisplayInversion(enabled: Boolean) {
    val value = if (enabled) "1" else "0"
    Log.i(TAG, "Setting accessibility_display_inversion_enabled to $value")
    adb.shell("settings put --user 0 secure accessibility_display_inversion_enabled $value")
    val res =
      adb
        .shell("settings get --user 0 secure accessibility_display_inversion_enabled")
        .joinToString("")
        .trim()
    Log.i(TAG, "Read back accessibility_display_inversion_enabled: $res")
    Assert.assertEquals(value, res)
  }

  fun getScreenshot(): Image {
    val imageFormat = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).build()
    return EmulatorController.defaultDeadline().getScreenshot(imageFormat)
  }

  fun decodeScreenshot(image: Image): Bitmap {
    val bytes = image.getImage().toByteArray()
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
  }

  fun saveScreenshot(name: String, image: Image): Bitmap {
    val bytes = image.getImage().toByteArray()
    testStorage.openOutputFile(name).use { it.write(bytes) }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
  }
}

/**
 * Compares two images and returns a similarity score between 0.0 and 1.0. 1.0 means identical, 0.0
 * means completely different.
 */
fun fuzzyImageCompare(img1: Bitmap, img2: Bitmap): Double {
  if (img1.width != img2.width || img1.height != img2.height) {
    Log.w(
      TAG,
      "fuzzyImageCompare: Image sizes differ: ${img1.width}x${img1.height} vs ${img2.width}x${img2.height}",
    )
    return 0.0
  }

  val width = img1.width
  val height = img1.height
  val totalPixels = width * height
  if (totalPixels == 0) {
    return 0.0
  }

  val pixels1 = IntArray(totalPixels)
  val pixels2 = IntArray(totalPixels)
  img1.getPixels(pixels1, 0, width, 0, 0, width, height)
  img2.getPixels(pixels2, 0, width, 0, 0, width, height)

  var sumOfSquares = 0.0
  for (i in 0 until totalPixels) {
    val c1 = pixels1[i]
    val c2 = pixels2[i]

    val dr = Color.red(c1) - Color.red(c2)
    val dg = Color.green(c1) - Color.green(c2)
    val db = Color.blue(c1) - Color.blue(c2)

    sumOfSquares += (dr * dr + dg * dg + db * db).toDouble()
  }

  val numChannels = totalPixels.toDouble() * 3.0
  val rms = sqrt(sumOfSquares / numChannels)
  val similarity = (1.0 - (rms / 255.0)).coerceIn(0.0, 1.0)
  Log.i(TAG, "fuzzyImageCompare: RMS=$rms, Similarity=$similarity")
  return similarity
}
