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

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launch-time check of the Compose API the runtime calls. It also required Material3's `TextKt`, which only the
 * bundled PoC fixture calls, so an app without Material3 crashed at launch from the startup provider (found while
 * dogfooding an app on `foundation` only). This test JVM has the Compose runtime and no Material3, the same shape.
 */
class BoundaryApiCheckTest {

  @Test fun `an app without Material3 passes the launch check`() {
    assertTrue(runCatching { Class.forName("androidx.compose.material3.TextKt") }.isFailure)
    HotSwanRoot.assertBoundaryApiPresent(javaClass.classLoader)
  }

  @Test fun `the PoC fixture entry still names the Material3 class it calls`() {
    val failure = runCatching { HotSwanRoot.assertBoundaryApiPresent(javaClass.classLoader, fixtureTarget = true) }.exceptionOrNull()
    assertNotNull(failure)
    assertTrue(failure!!.message.orEmpty(), "androidx.compose.material3.TextKt" in failure.message.orEmpty())
  }
}
