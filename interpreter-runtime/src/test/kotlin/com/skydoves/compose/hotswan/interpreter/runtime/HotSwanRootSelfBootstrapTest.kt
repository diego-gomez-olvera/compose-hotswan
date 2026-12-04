/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Pins the reflective core→shell self-bootstrap contract.
 *
 * `Interpreter.bootstrapDispatcher`, which lives in the platform-neutral interpreter core and must not
 * reference `android.app.Application`, recovers a null dispatcher on the pre-Activity androidx.startup path
 * by invoking, purely by string,
 *
 *   `Class.forName("com.skydoves.compose.hotswan.interpreter.runtime.HotSwanSelfBootstrap")`
 *     `.getMethod("selfBootstrapFromProcess").invoke(null)`
 *
 * If that JVM class name, method name, signature, or static/public visibility ever drifts, the device
 * self-bootstrap silently degrades to the "not initialized" throw with no compile error and no unit-test
 * failure anywhere else (both paths throw under the host JVM, which has no live `Application`). This test
 * resolves the exact same target the core does, and confirms invoking it is a safe no-op off-device.
 */
class HotSwanRootSelfBootstrapTest {

  private companion object {
    const val SHELL_CLASS = "com.skydoves.compose.hotswan.interpreter.runtime.HotSwanSelfBootstrap"
    const val ENTRY = "selfBootstrapFromProcess"
  }

  @Test fun `core's reflective self-bootstrap target resolves with a stable name and signature`() {
    val m = Class.forName(SHELL_CLASS).getMethod(ENTRY)
    assertTrue("must be static so the core can invoke(null)", Modifier.isStatic(m.modifiers))
    assertTrue("must be public so reflection getMethod finds it un-mangled", Modifier.isPublic(m.modifiers))
    assertTrue("must be no-arg", m.parameterCount == 0)
  }

  @Test fun `invoking the self-bootstrap target off-device is a safe no-op`() {
    // Host JVM / android.jar stub → ActivityThread.currentApplication() yields null → the shell
    // no-ops without touching the baseline. Must not throw (the core wraps it in runCatching, but a
    // throw here would still mean device behaviour changed).
    Class.forName(SHELL_CLASS).getMethod(ENTRY).invoke(null)
  }
}
