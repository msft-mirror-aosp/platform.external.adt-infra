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

package com.android.tools.e2etests.resizable

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.android.emulator.control.DisplayMode
import com.android.emulator.control.DisplayModeValue
import com.android.emulator.control.Image
import com.android.emulator.control.ImageFormat
import com.android.tools.e2etests.animatebox.AnimateBox
import com.android.tools.e2etests.animatebox.PACKAGE_NAME as ANIMATE_BOX_PACKAGE
import com.android.tools.e2etests.grpc.EmulatorController
import com.android.tools.testlib.emu.Adb
import com.android.tools.testlib.emu.eventually
import com.google.protobuf.Empty
import com.google.testing.junit.testparameterinjector.TestParameter
import com.google.testing.junit.testparameterinjector.TestParameterInjector
import io.grpc.Status
import io.grpc.stub.ClientCallStreamObserver
import io.grpc.stub.ClientResponseObserver
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "ResizableTest"
private const val SET_MODE_ATTEMPTS = 50
private const val SET_MODE_DELAY_MS = 100L
private const val SCREENSHOT_ATTEMPTS = 100
private const val SCREENSHOT_DELAY_MS = 100L
private const val STREAM_TIMEOUT_MS = 60_000L

@RunWith(TestParameterInjector::class)
class ResizableTest {
  private val inst = InstrumentationRegistry.getInstrumentation()
  private val adb = Adb(inst.uiAutomation)

  enum class DisplayModeCase(val width: Int, val height: Int, val mode: DisplayModeValue) {
    PHONE(1080, 2340, DisplayModeValue.PHONE),
    FOLDABLE(1768, 2208, DisplayModeValue.FOLDABLE),
    TABLET(1920, 1200, DisplayModeValue.TABLET),
    DESKTOP(1920, 1080, DisplayModeValue.DESKTOP),
  }

  enum class StreamFormatCase(val format: ImageFormat.ImgFormat, val bytesPerPixel: Int) {
    RGBA8888(ImageFormat.ImgFormat.RGBA8888, 4),
    RGB888(ImageFormat.ImgFormat.RGB888, 3),
  }

  @After
  fun tearDown() {
    runCatching { adb.shell("am force-stop $ANIMATE_BOX_PACKAGE") }
    runCatching {
      setDisplayMode(DisplayModeValue.PHONE)
      val fmt = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.PNG).build()
      eventually(SCREENSHOT_ATTEMPTS, SCREENSHOT_DELAY_MS) {
        val image = EmulatorController.defaultDeadline().getScreenshot(fmt)
        image.format.width == DisplayModeCase.PHONE.width &&
          image.format.height == DisplayModeCase.PHONE.height
      }
    }
  }

  @Test
  fun resizableChangesResolution(@TestParameter testCase: DisplayModeCase) {
    val animateBox = AnimateBox(inst)
    animateBox.start()

    setDisplayMode(testCase.mode)

    val request = ImageFormat.newBuilder().setFormat(ImageFormat.ImgFormat.RGB888).build()
    val expectedBytes = testCase.width * testCase.height * 3
    var lastObserved = "none"

    val matched =
      eventually(SCREENSHOT_ATTEMPTS, SCREENSHOT_DELAY_MS) {
        val image =
          runCatching { EmulatorController.defaultDeadline().getScreenshot(request) }
            .getOrElse { err ->
              lastObserved = "error=${err.message}"
              return@eventually false
            }
        val format = image.format
        val byteCount = image.image.size()
        lastObserved = "${format.width}x${format.height} ($byteCount bytes)"
        format.width == testCase.width &&
          format.height == testCase.height &&
          byteCount == expectedBytes
      }

    Assert.assertTrue(
      "Expected screenshot ${testCase.width}x${testCase.height} ($expectedBytes bytes) " +
        "for mode ${testCase.mode}, last observed: $lastObserved",
      matched,
    )
  }

  @Test
  fun resizableObservableFromStreaming(@TestParameter formatCase: StreamFormatCase) {
    val expectedModes = DisplayModeCase.entries
    var modeIndex = 0
    var target = expectedModes[modeIndex]

    // Start by moving to the initial dimension.
    val initialUpdated = setDisplayMode(target.mode)
    Assert.assertEquals(target.mode, initialUpdated)

    val request = ImageFormat.newBuilder().setFormat(formatCase.format).build()
    val deadlineMs = System.currentTimeMillis() + STREAM_TIMEOUT_MS
    var lastObserved = "none"

    ScreenshotStream(request).use { stream ->
      while (modeIndex < expectedModes.size) {
        val remainingMs = deadlineMs - System.currentTimeMillis()
        Assert.assertTrue(
          "Timed out waiting for streamed ${formatCase.format} screenshot " +
            "${target.width}x${target.height} in mode ${target.mode} " +
            "(last observed: $lastObserved)",
          remainingMs > 0,
        )

        when (val event = stream.poll(remainingMs)) {
          null ->
            Assert.fail(
              "Timed out waiting for streamed ${formatCase.format} screenshot " +
                "${target.width}x${target.height} in mode ${target.mode} " +
                "(last observed: $lastObserved)"
            )
          is StreamEvent.Closed ->
            Assert.fail(
              "streamScreenshot closed before observing ${target.mode} " +
                "(${target.width}x${target.height}), last observed: $lastObserved, " +
                "error: ${event.error}"
            )
          is StreamEvent.Frame -> {
            lastObserved = "${event.width}x${event.height} (${event.byteCount} bytes)"
            if (event.width == target.width && event.height == target.height) {
              Assert.assertEquals(
                "Unexpected byte count for ${target.mode} (${formatCase.format})",
                target.width * target.height * formatCase.bytesPerPixel,
                event.byteCount,
              )

              modeIndex++
              if (modeIndex < expectedModes.size) {
                target = expectedModes[modeIndex]
                val updated = setDisplayMode(target.mode)
                Assert.assertEquals(target.mode, updated)
              }
            }
          }
        }
      }
    }
  }

  private fun setDisplayMode(mode: DisplayModeValue): DisplayModeValue {
    Log.i(TAG, "Setting display mode to $mode")
    EmulatorController.defaultDeadline()
      .setDisplayMode(DisplayMode.newBuilder().setValue(mode).build())

    val modeIsSet =
      eventually(SET_MODE_ATTEMPTS, SET_MODE_DELAY_MS) {
        val currentMode =
          EmulatorController.defaultDeadline().getDisplayMode(Empty.getDefaultInstance())
        currentMode.value == mode
      }
    Assert.assertTrue("Timed out waiting for display mode to become $mode", modeIsSet)
    return mode
  }
}

private sealed interface StreamEvent {
  data class Frame(val width: Int, val height: Int, val byteCount: Int) : StreamEvent

  data class Closed(val error: Throwable?) : StreamEvent
}

/**
 * Subscribes to `streamScreenshot` using manual inbound flow control so at most one large raw frame
 * sits in the guest heap at a time.
 */
private class ScreenshotStream(request: ImageFormat) : Closeable {
  private val events = ArrayBlockingQueue<StreamEvent>(8)
  private val closed = AtomicBoolean(false)
  private val done = CountDownLatch(1)
  @Volatile private var call: ClientCallStreamObserver<ImageFormat>? = null

  init {
    EmulatorController.asyncStub!!
      .withDeadlineAfter(STREAM_TIMEOUT_MS + 10_000L, TimeUnit.MILLISECONDS)
      .streamScreenshot(
        request,
        object : ClientResponseObserver<ImageFormat, Image> {
          override fun beforeStart(requestStream: ClientCallStreamObserver<ImageFormat>) {
            call = requestStream
            requestStream.disableAutoRequestWithInitial(1)
          }

          override fun onNext(image: Image) {
            if (closed.get()) return
            val frame =
              StreamEvent.Frame(
                width = image.format.width,
                height = image.format.height,
                byteCount = image.image.size(),
              )
            while (!closed.get()) {
              if (events.offer(frame, 100, TimeUnit.MILLISECONDS)) {
                break
              }
            }
            if (!closed.get()) {
              call?.request(1)
            }
          }

          override fun onError(t: Throwable) {
            if (!closed.get() && Status.fromThrowable(t).code != Status.Code.CANCELLED) {
              Log.w(TAG, "streamScreenshot failed", t)
              events.offer(StreamEvent.Closed(t))
            }
            done.countDown()
          }

          override fun onCompleted() {
            if (!closed.get()) {
              events.offer(StreamEvent.Closed(null))
            }
            done.countDown()
          }
        },
      )
  }

  fun poll(timeoutMs: Long): StreamEvent? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

  override fun close() {
    if (closed.compareAndSet(false, true)) {
      events.clear()
      call?.cancel("test finished", null)
      done.await(5, TimeUnit.SECONDS)
    }
  }
}
