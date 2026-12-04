package com.android.tools.e2etests.boot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorage
import androidx.test.platform.io.PlatformTestStorageRegistry
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.tools.e2etests.grpc.EmulatorController
import com.android.tools.testlib.emu.Adb
import com.android.tools.testlib.emu.eventually
import com.google.protobuf.Empty
import kotlin.math.sqrt
import org.junit.Assert
import org.junit.Assume
import org.junit.Test

val TAG = "BootTest"
private const val BOOT_COMPLETE_WAIT_MS = 5_000L
private const val MIN_SIMILARITY_SCORE = 0.90

class BootTest {
  val inst = InstrumentationRegistry.getInstrumentation()
  val adb = Adb(inst.uiAutomation)
  val testStorage: PlatformTestStorage = PlatformTestStorageRegistry.getInstance()

  @Test
  fun statusIsBooted() {
    val resp = EmulatorController.defaultDeadline().getStatus(Empty.getDefaultInstance())

    Assert.assertTrue(resp.getBooted())
  }

  @Test
  fun bootNotificationTime() {
    val notifications =
      EmulatorController.defaultDeadline().streamNotification(Empty.getDefaultInstance())
    var booted = false
    for (n in notifications) {
      Log.i(TAG, "Notification type: ${n.typeCase}")
      if (n.hasBooted()) {
        booted = true
        Log.i(TAG, "Boot completed in ${n.getBooted().getTime()} ms")
        break
      }
    }

    Assert.assertTrue(booted)
  }

  @Test
  fun bootScreenshotMatchesGolden() {
    val avdName = getProp("ro.boot.qemu.avd_name")
    val productName = getProp("ro.product.name")
    val buildFlavor = getProp("ro.build.flavor")
    val fingerprint = getProp("ro.build.fingerprint")
    val goldenFile = resolveGoldenFileName(avdName, productName, buildFlavor, fingerprint)
    Log.i(
      TAG,
      "AVD='$avdName', product='$productName', flavor='$buildFlavor', resolved golden='$goldenFile'",
    )
    Assume.assumeTrue(
      "Skipping boot screenshot comparison: no golden image configured for AVD '$avdName' (product='$productName', flavor='$buildFlavor')",
      goldenFile != null,
    )

    val bootCompleteLogged =
      eventually(120, 1000) {
        adb.shell("logcat -d").any { line ->
          line.contains("Finished processing BOOT_COMPLETED") ||
            line.contains("Boot is finished")
        }
      }
    Assert.assertTrue("Timed out waiting for boot complete message on logcat", bootCompleteLogged)

    Log.i(TAG, "Boot complete found in logcat; waiting ${BOOT_COMPLETE_WAIT_MS}ms before screenshot")
    Thread.sleep(BOOT_COMPLETE_WAIT_MS)

    val goldenBitmap = loadGoldenBitmap(goldenFile!!)
    val goldenKey = goldenFile.removeSuffix(".png")
    val screenshotImage = getScreenshot()
    val actualBitmap = saveScreenshot("bootScreenshot_${goldenKey}_actual.png", screenshotImage)

    Assert.assertEquals(
      "Screenshot width mismatch for $goldenFile",
      goldenBitmap.width,
      actualBitmap.width,
    )
    Assert.assertEquals(
      "Screenshot height mismatch for $goldenFile",
      goldenBitmap.height,
      actualBitmap.height,
    )

    val similarity = fuzzyImageCompare(actualBitmap, goldenBitmap)
    Log.i(TAG, "Boot screenshot similarity against $goldenFile: $similarity")
    Assert.assertTrue(
      "Boot screenshot mismatch against $goldenFile: similarity $similarity < $MIN_SIMILARITY_SCORE",
      similarity >= MIN_SIMILARITY_SCORE,
    )
  }

  private fun getProp(key: String): String = adb.shell("getprop $key").joinToString("").trim()

  private fun resolveGoldenFileName(
    avdName: String,
    productName: String,
    buildFlavor: String,
    fingerprint: String,
  ): String? {
    val availableGoldens = (inst.context.assets.list("") ?: emptyArray()).toSet()
    val candidates = mutableListOf<String>()
    if (avdName.isNotEmpty()) {
      candidates.add("${avdName.lowercase()}.png")
    }
    val combined = "$avdName $productName $buildFlavor $fingerprint".lowercase()
    when {
      avdName.startsWith("AIG", ignoreCase = true) || combined.contains("glasses") ->
        candidates.add("ai_glasses.png")
      avdName.startsWith("XR", ignoreCase = true) ||
        combined.contains("sdk_xr") ||
        combined.contains("google-xr") ||
        combined.contains("android-xr") -> candidates.add("xr_headset.png")
    }
    if (productName.isNotEmpty()) {
      candidates.add("${productName.lowercase()}.png")
    }
    return candidates.firstOrNull { it in availableGoldens }
  }

  private fun loadGoldenBitmap(goldenFile: String): Bitmap {
    val bitmap =
      inst.context.assets.open(goldenFile).use { stream -> BitmapFactory.decodeStream(stream) }
    Assert.assertNotNull("Failed to decode golden image asset $goldenFile", bitmap)
    return bitmap!!
  }

  private fun getScreenshot(): Image {
    val imageFormat = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).build()
    return EmulatorController.defaultDeadline().getScreenshot(imageFormat)
  }

  private fun saveScreenshot(name: String, image: Image): Bitmap {
    val bytes = image.getImage().toByteArray()
    testStorage.openOutputFile(name).use { it.write(bytes) }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    Assert.assertNotNull("Failed to decode captured screenshot $name", bitmap)
    return bitmap!!
  }
}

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
