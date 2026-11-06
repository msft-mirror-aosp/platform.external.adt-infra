package com.android.tools.e2etests.input.legacy

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.android.emulator.control.InputEvent
import com.android.emulator.control.KeyboardEvent
import com.android.emulator.control.Touch
import com.android.emulator.control.TouchEvent
import com.android.tools.e2etests.grpc.EmulatorController
import com.android.tools.e2etests.input.EvDev
import com.android.tools.e2etests.input.EventObserver
import com.android.tools.e2etests.input.InputTestActivity
import com.android.tools.e2etests.input.TestConstants
import com.android.tools.e2etests.input.assertContains
import com.android.tools.e2etests.input.assertSizeAtLeast
import com.google.protobuf.Empty
import io.grpc.stub.StreamObserver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert
import org.junit.Assume
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** End-to-end tests for the legacy `goldfish-events` ("qwerty2") input device on API < 29. */
class LegacyGoldfishEventsTest {

  companion object {
    private const val LEGACY_DEVICE_NAME = "qwerty2"
    private const val FIRST_VIRTIO_INPUT_API = 29

    @JvmStatic lateinit var sharedObserver: EventObserver

    @BeforeClass
    @JvmStatic
    fun setUpClass() {
      Assume.assumeTrue(
          "goldfish-events is only wired for API < $FIRST_VIRTIO_INPUT_API " +
              "(running API ${Build.VERSION.SDK_INT})",
          Build.VERSION.SDK_INT < FIRST_VIRTIO_INPUT_API,
      )

      sharedObserver = EventObserver.observer(LEGACY_DEVICE_NAME)
      sharedObserver.start()
    }

    @AfterClass
    @JvmStatic
    fun tearDownClass() {
      if (::sharedObserver.isInitialized) {
        sharedObserver.stop()
      }
    }
  }

  @Before
  fun setUp() {
    InputTestActivity.clearEvents()
  }

  @After
  fun tearDown() {
    InputTestActivity.finishActivity()
  }

  @Test
  fun testQwerty2PresentAndVirtioInputAbsent() {
    val names = readEvdevDeviceNames()
    Assert.assertTrue(
        "getevent -p should list $LEGACY_DEVICE_NAME: $names",
        names.contains(LEGACY_DEVICE_NAME),
    )
    Assert.assertFalse(
        "API < $FIRST_VIRTIO_INPUT_API guests must not probe virtio-input: $names",
        names.any { it.startsWith("virtio_input") || it.contains("Virtio") },
    )
  }

  @Test
  fun testQwerty2ClassifiedAsTouchscreenAndKeyboard() {
    val device =
        InputDevice.getDeviceIds()
            .map { InputDevice.getDevice(it) }
            .firstOrNull { it?.name == LEGACY_DEVICE_NAME }
    Assert.assertNotNull("InputDevice named $LEGACY_DEVICE_NAME not found", device)
    device!!

    Assert.assertTrue(
        "qwerty2 should be a touchscreen (sources=0x${Integer.toHexString(device.sources)})",
        device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN),
    )
    Assert.assertFalse(
        "qwerty2 must not be classified as a joystick (sources=0x${Integer.toHexString(device.sources)})",
        device.supportsSource(InputDevice.SOURCE_JOYSTICK),
    )
    Assert.assertTrue(
        "qwerty2 should be a keyboard (sources=0x${Integer.toHexString(device.sources)})",
        device.supportsSource(InputDevice.SOURCE_KEYBOARD),
    )
    Assert.assertNotNull(
        "qwerty2 should advertise ABS_MT_POSITION_X",
        device.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHSCREEN),
    )
  }

  @Test
  fun testSingleTapDelivered() {
    launchAndFocusInputActivity()
    val targetX = 100
    val targetY = 200

    sharedObserver
        .waitForEvents(4, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendTouchEvents(
              createTouchInputEvent(createTouch(targetX, targetY, id = 1, pressure = 1)),
              createTouchInputEvent(createTouch(targetX, targetY, id = 1, pressure = 0)),
          )
        }
        .assertSizeAtLeast(4, "Should receive raw multi-touch events on $LEGACY_DEVICE_NAME")
        .assertContains(EvDev.ABS_MT_POSITION_X, "Should contain ABS_MT_POSITION_X")
        .assertContains(EvDev.ABS_MT_POSITION_Y, "Should contain ABS_MT_POSITION_Y")
        .assertContains(EvDev.ABS_MT_TRACKING_ID, -1, "Should contain finger-up tracking id")

    waitForTouchEvents(1)
    val lastEvent = InputTestActivity.touchEvents.last()
    Assert.assertEquals("X coordinate should match", targetX.toFloat(), lastEvent.x, 5.0f)
    Assert.assertEquals("Y coordinate should match", targetY.toFloat(), lastEvent.y, 5.0f)
  }

  @Test
  fun testMultiFingerTouchDelivered() {
    launchAndFocusInputActivity()
    sharedObserver
        .waitForEvents(4, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendTouchEvents(
              createTouchInputEvent(
                  createTouch(100, 200, id = 1, pressure = 1),
                  createTouch(200, 300, id = 2, pressure = 1),
              ),
              createTouchInputEvent(
                  createTouch(100, 200, id = 1, pressure = 0),
                  createTouch(200, 300, id = 2, pressure = 0),
              ),
          )
        }
        .assertSizeAtLeast(4, "Should receive raw events for multi-finger touch")
        .assertContains(EvDev.ABS_MT_SLOT, "Fingers should be reported in MT slots")

    waitForTouchEvents(2)
    Assert.assertTrue(
        "Should detect multi-touch with 2 pointers: ${InputTestActivity.touchEvents}",
        InputTestActivity.touchEvents.any { it.pointerCount == 2 },
    )
  }

  @Test
  fun testKeyPressDelivered() {
    launchAndFocusInputActivity()
    sharedObserver
        .waitForEvents(2, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendKeyboardEvents(
              KeyboardEvent.newBuilder()
                  .setKeyCode(EvDev.KEY_A)
                  .setCodeType(KeyboardEvent.KeyCodeType.Evdev)
                  .setEventType(KeyboardEvent.KeyEventType.keypress)
                  .build()
          )
        }
        .assertContains(EvDev.KEY_A, 1, "Should receive KEY_A down on $LEGACY_DEVICE_NAME")
        .assertContains(EvDev.KEY_A, 0, "Should receive KEY_A up on $LEGACY_DEVICE_NAME")

    waitForKeyEvents(1)
    Assert.assertTrue(
        "Activity should receive KEYCODE_A: ${InputTestActivity.keyEvents}",
        InputTestActivity.keyEvents.any { it.keyCode == KeyEvent.KEYCODE_A },
    )
  }

  @Test
  fun testTypedTextDelivered() {
    sharedObserver
        .waitForEvents(10, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendKeyboardEvents(KeyboardEvent.newBuilder().setText("hello").build())
        }
        .assertSizeAtLeast(10, "Should receive down+up for every character")
        .assertContains(EvDev.KEY_H, 1, "Should contain 'h' down")
  }

  @Test
  fun testGoHomeRemappedToKeyHome() {
    sharedObserver
        .waitForEvents(2, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendKeyboardEvents(createKeyEvent("GoHome", KeyboardEvent.KeyEventType.keypress))
        }
        .assertContains(EvDev.KEY_HOME, 1, "Should receive KEY_HOME down")
        .assertContains(EvDev.KEY_HOME, 0, "Should receive KEY_HOME up")
  }

  @Test
  fun testHardwareButtonsDelivered() {
    sharedObserver
        .waitForEvents(4, TestConstants.DEFAULT_TIMEOUT_MS) {
          sendKeyboardEvents(
              createKeyEvent("GoBack", KeyboardEvent.KeyEventType.keypress),
              createKeyEvent("AppSwitch", KeyboardEvent.KeyEventType.keypress),
          )
        }
        .assertContains(EvDev.KEY_BACK, 1, "Should receive KEY_BACK down")
        .assertContains(EvDev.KEY_BACK, 0, "Should receive KEY_BACK up")
        .assertContains(EvDev.KEY_APP_SWITCH, 1, "Should receive KEY_APP_SWITCH down")
        .assertContains(EvDev.KEY_APP_SWITCH, 0, "Should receive KEY_APP_SWITCH up")
  }

  private fun launchAndFocusInputActivity() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val intent =
        Intent(context, InputTestActivity::class.java).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
    InputTestActivity.focusLatch = CountDownLatch(1)
    context.startActivity(intent)

    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    Assert.assertTrue(
        device.wait(
            Until.hasObject(By.pkg(context.packageName).depth(0)),
            TestConstants.DEFAULT_TIMEOUT_MS,
        )
    )
    Assert.assertTrue(
        "Timed out waiting for window focus",
        InputTestActivity.focusLatch.await(
            TestConstants.DEFAULT_TIMEOUT_SECONDS,
            TimeUnit.SECONDS,
        ),
    )
  }

  private fun waitForTouchEvents(minCount: Int) {
    val deadline = System.currentTimeMillis() + TestConstants.DEFAULT_TIMEOUT_MS
    while (InputTestActivity.touchEvents.size < minCount && System.currentTimeMillis() < deadline) {
      Thread.sleep(20)
    }
    Assert.assertTrue(
        "Activity should receive at least $minCount touch event(s)",
        InputTestActivity.touchEvents.size >= minCount,
    )
  }

  private fun waitForKeyEvents(minCount: Int) {
    val deadline = System.currentTimeMillis() + TestConstants.DEFAULT_TIMEOUT_MS
    while (InputTestActivity.keyEvents.size < minCount && System.currentTimeMillis() < deadline) {
      Thread.sleep(20)
    }
    Assert.assertTrue(
        "Activity should receive at least $minCount key event(s)",
        InputTestActivity.keyEvents.size >= minCount,
    )
  }

  private fun readEvdevDeviceNames(): List<String> {
    val pfd =
        InstrumentationRegistry.getInstrumentation()
            .uiAutomation
            .executeShellCommand("getevent -p")
    ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { reader ->
      return reader.readLines().mapNotNull { line ->
        "name:\\s*\"([^\"]*)\"".toRegex().find(line)?.groupValues?.get(1)
      }
    }
  }

  private fun createTouch(x: Int, y: Int, id: Int = 1, pressure: Int = 1): Touch {
    return Touch.newBuilder().setX(x).setY(y).setIdentifier(id).setPressure(pressure).build()
  }

  private fun createTouchInputEvent(vararg touches: Touch): InputEvent {
    val builder = TouchEvent.newBuilder()
    touches.forEach { builder.addTouches(it) }
    return InputEvent.newBuilder().setTouchEvent(builder.build()).build()
  }

  private fun createKeyEvent(key: String, type: KeyboardEvent.KeyEventType): KeyboardEvent {
    return KeyboardEvent.newBuilder().setKey(key).setEventType(type).build()
  }

  private fun sendTouchEvents(vararg events: InputEvent) {
    val stream = openInputEventStream()
    events.forEach { stream.onNext(it) }
    stream.onCompleted()
  }

  private fun sendKeyboardEvents(vararg events: KeyboardEvent) {
    val stream = openInputEventStream()
    events.forEach { stream.onNext(InputEvent.newBuilder().setKeyEvent(it).build()) }
    stream.onCompleted()
  }

  private fun openInputEventStream(): StreamObserver<InputEvent> {
    return EmulatorController.asyncDefaultDeadline().streamInputEvent(
        object : StreamObserver<Empty> {
          override fun onNext(value: Empty?) {}

          override fun onError(t: Throwable?) {}

          override fun onCompleted() {}
        }
    )
  }
}
