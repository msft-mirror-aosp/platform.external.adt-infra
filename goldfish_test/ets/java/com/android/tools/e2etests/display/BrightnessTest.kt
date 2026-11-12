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

package com.android.tools.e2etests.display

import com.android.emulator.control.BrightnessValue
import com.android.emulator.control.Notification
import com.android.tools.e2etests.grpc.EmulatorController
import com.android.tools.testlib.emu.eventually
import com.google.protobuf.Empty
import com.google.testing.junit.testparameterinjector.TestParameter
import com.google.testing.junit.testparameterinjector.TestParameterInjector
import io.grpc.Status
import io.grpc.stub.ClientCallStreamObserver
import io.grpc.stub.ClientResponseObserver
import java.io.Closeable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(TestParameterInjector::class)
class BrightnessTest {

  enum class TestCase(val target: BrightnessValue.LightType, val value: Int) {
    LCD(BrightnessValue.LightType.LCD, 160),
    KEYBOARD(BrightnessValue.LightType.KEYBOARD, 120),
    BUTTON(BrightnessValue.LightType.BUTTON, 150),
  }

  @Test
  fun setAndGetBrightness(@TestParameter testCase: TestCase) {
    val targetQuery = BrightnessValue.newBuilder().setTarget(testCase.target).build()

    // Ensure setting testCase.value is an actual state transition so streamNotification emits it.
    if (EmulatorController.defaultDeadline().getBrightness(targetQuery).value == testCase.value) {
      val initialValue = (testCase.value + 1) % 256
      EmulatorController.defaultDeadline()
        .setBrightness(
          BrightnessValue.newBuilder().setTarget(testCase.target).setValue(initialValue).build()
        )
      Assert.assertTrue(
        eventually {
          EmulatorController.defaultDeadline().getBrightness(targetQuery).value == initialValue
        }
      )
    }

    NotificationWatcher().use { notifications ->
      // Wait for the initial booted notification so we know streamNotification is subscribed
      // on the server before triggering the brightness change.
      Assert.assertNotNull(
        "Did not receive initial booted notification (stream error: ${notifications.error})",
        notifications.await { it.hasBooted() },
      )

      val brightness =
        BrightnessValue.newBuilder().setTarget(testCase.target).setValue(testCase.value).build()
      EmulatorController.defaultDeadline().setBrightness(brightness)

      val notification =
        notifications.await {
          it.hasBrightness() &&
            it.brightness.target == testCase.target &&
            it.brightness.value == testCase.value
        }
      Assert.assertNotNull(
        "Did not receive brightness notification for ${testCase.target}=${testCase.value} " +
          "(stream error: ${notifications.error})",
        notification,
      )

      Assert.assertTrue(
        eventually {
          val resp = EmulatorController.defaultDeadline().getBrightness(targetQuery)
          resp.target == testCase.target && resp.value == testCase.value
        }
      )
    }
  }
}

private class NotificationWatcher : Closeable {
  private val notifications = LinkedBlockingQueue<Notification>()
  @Volatile private var call: ClientCallStreamObserver<Empty>? = null
  @Volatile var error: Throwable? = null
    private set

  init {
    EmulatorController.asyncStub!!
      .withDeadlineAfter(30, TimeUnit.SECONDS)
      .streamNotification(
        Empty.getDefaultInstance(),
        object : ClientResponseObserver<Empty, Notification> {
          override fun beforeStart(requestStream: ClientCallStreamObserver<Empty>) {
            call = requestStream
          }

          override fun onNext(value: Notification) {
            notifications.add(value)
          }

          override fun onError(t: Throwable) {
            if (Status.fromThrowable(t).code != Status.Code.CANCELLED) {
              error = t
            }
          }

          override fun onCompleted() {}
        },
      )
  }

  fun await(timeoutMs: Long = 5000, predicate: (Notification) -> Boolean): Notification? {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      val remaining = deadline - System.currentTimeMillis()
      if (remaining <= 0) return null
      val notification = notifications.poll(remaining, TimeUnit.MILLISECONDS) ?: return null
      if (predicate(notification)) return notification
    }
  }

  override fun close() {
    call?.cancel("test finished", null)
  }
}
