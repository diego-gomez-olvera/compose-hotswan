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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pre-warm must report what it did, not what it hoped.
 *
 * When the compile task is UP-TO-DATE, konanc never loads and nothing is warmed, so a success sentence
 * ("first reload will take the warm path") would be contradicted by the first reload's cold compile.
 * The up-to-date case is the common one: most sessions start on a freshly built tree.
 *
 * These cases are the three outcomes Gradle can hand back; the middle one must never read as success.
 */
class IosPrewarmOutcomeTest {

  private fun note(output: String): String = iosPrewarmOutcomeNote(2.4, output)

  @Test
  fun `an executed compile reports the warm path`() {
    val n = note(
      """
      > Task :app:shared:compileKotlinIosSimulatorArm64
      > Task :app:shared:hotswanReloadIosSimulatorArm64Fast
      BUILD SUCCESSFUL in 9s
      """.trimIndent(),
    )
    assertTrue(n, n.contains("compiled 1 task"))
    assertTrue(n, n.contains("warm path"))
  }

  @Test
  fun `an UP-TO-DATE compile says plainly that nothing was warmed`() {
    val n = note(
      """
      > Task :app:shared:compileKotlinIosSimulatorArm64 UP-TO-DATE
      BUILD SUCCESSFUL in 2s
      """.trimIndent(),
    )
    // The case this test exists for: it must not print the success sentence.
    assertFalse("an up-to-date pre-warm must not claim the warm path: $n", n.contains("warm path"))
    assertTrue(n, n.contains("compiled NOTHING"))
    assertTrue("the user must be told what it costs them: $n", n.contains("cold cost"))
  }

  @Test
  fun `FROM-CACHE and NO-SOURCE are not executions either`() {
    val n = note(
      """
      > Task :core:compileKotlinIosSimulatorArm64 FROM-CACHE
      > Task :app:shared:compileKotlinIosSimulatorArm64 NO-SOURCE
      """.trimIndent(),
    )
    assertFalse(n, n.contains("warm path"))
    assertTrue(n, n.contains("compiled NOTHING"))
  }

  @Test
  fun `one executed among several up-to-date still counts as warmed`() {
    val n = note(
      """
      > Task :core:compileKotlinIosSimulatorArm64 UP-TO-DATE
      > Task :app:ui-components:compileKotlinIosSimulatorArm64 UP-TO-DATE
      > Task :app:shared:compileKotlinIosSimulatorArm64
      """.trimIndent(),
    )
    assertTrue(n, n.contains("compiled 1 task"))
    assertTrue(n, n.contains("warm path"))
  }

  @Test
  fun `no task lines at all is reported as unknown, never as success`() {
    val n = note("BUILD SUCCESSFUL in 2s")
    assertFalse(n, n.contains("warm path"))
    assertTrue("an absent signal is a question, not a pass: $n", n.contains("unknown"))
  }
}
