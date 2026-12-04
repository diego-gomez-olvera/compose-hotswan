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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **The plugin-order sentinel must be shown to fire.**
 *
 * `InterpreterIrGenerationExtension.runComposeIrSentinel` is the first thing `generate()` does, it is
 * un-gated, and it walks the whole module to answer one question: are there `@Composable` functions
 * here with no synthetic `$composer` parameter, i.e. did HotSwan's IR phase run before Compose's?
 *
 * A guard nobody has seen go red is a guard nobody knows is wired, and short-circuiting this walk for
 * speed is only safe once the walk's verdict is pinned.
 *
 * Both arms are needed and neither is redundant:
 *  - the red arm compiles `@Composable` without the Compose plugin, which is exactly the plugin-order
 *    accident the sentinel exists for;
 *  - the control arm is byte-for-byte the same module with the lowered `$composer` parameter written
 *    in by hand, and it must compile clean; otherwise the sentinel would be red by default and its
 *    red would mean nothing.
 */
class ComposeIrSentinelTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /**
   * Compose's own declarations, as source. The point of the exercise is to have `@Composable`
   * present while Compose's IR phase has not run, which is precisely what a stub annotation gives:
   * the FQN the sentinel matches on (`androidx.compose.runtime.Composable`) with none of the
   * lowering behind it.
   */
  private val composeStub = mapOf(
    "Composer.kt" to """
      package androidx.compose.runtime
      interface Composer
      annotation class Composable
    """,
  )

  /**
   * Returns everything the compiler said, whichever channel it used. A plugin that throws from an
   * `IrGenerationExtension` can surface either as a reported error or as an exception out of the
   * harness, and which one you get is a K2 implementation detail; asserting on one channel would
   * make this test pass or fail for a reason that has nothing to do with the sentinel.
   */
  private fun compileAndCollect(name: String, screen: String): String =
    runCatching {
      val result = K2PluginCompiler.compile(
        workDir = tmp.newFolder(name),
        moduleName = name,
        sources = composeStub + mapOf("Screen.kt" to screen),
        pluginOptions = emptyList(),
      )
      if (result.exitOk) "" else result.messages.joinToString("\n")
    }.getOrElse { it.stackTraceToString() }

  @Test
  fun `the sentinel FIRES when Compose did not lower first`() {
    val said = compileAndCollect(
      "order-red",
      """
      package demo
      import androidx.compose.runtime.Composable

      @Composable
      fun Greeting(name: String) {
        println(name)
      }
      """,
    )
    assertTrue(
      "the plugin-order sentinel did not fire on a @Composable with no \$composer parameter — " +
        "the guard is not wired. Compiler said:\n$said",
      said.contains("Plugin order violation"),
    )
    assertTrue(
      "…and when it fires it must name the remedy, not just the symptom. Said:\n$said",
      said.contains("org.jetbrains.kotlin.plugin.compose"),
    )
  }

  @Test
  fun `CONTROL — it stays silent once a composer parameter is present`() {
    // The same module, with the parameter Compose's IR phase would have added written in by hand.
    // If this arm ever goes red the sentinel is red by default, and the arm above proves nothing.
    val said = compileAndCollect(
      "order-control",
      """
      package demo
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer

      @Composable
      fun Greeting(name: String, `${'$'}composer`: Composer?) {
        println(name)
      }
      """,
    )
    assertFalse(
      "the sentinel fired on a module that DOES carry a \$composer parameter. Said:\n$said",
      said.contains("Plugin order violation"),
    )
    // The assertion above is satisfied by any string without that substring, including an
    // unrelated compile error. A control that can pass while its module fails to build is not a
    // control, so demand the clean build itself: `compileAndCollect` returns "" only on `exitOk`.
    assertTrue(
      "the control module must COMPILE, or its silence proves nothing. Said:\n$said",
      said.isEmpty(),
    )
  }

  /**
   * **The arm that makes the short-circuit safe, and the only one that can catch its dangerous mutation.**
   *
   * The walk is pruned once `foundComposerParam` is true, because the verdict
   * (`foundComposable && !foundComposerParam`) can no longer change after that. The tempting wrong
   * condition is `foundComposable`, and the two arms above cannot tell them apart, because in both of
   * their modules the first composable already decides the answer.
   *
   * This module separates them: the first composable is un-lowered, a later one is lowered. Pruning on
   * the correct half keeps walking past the first and finds the second, so nothing is thrown. Pruning on
   * `foundComposable` stops at the first and reports a violation that is not there: a false alarm on a
   * perfectly ordered build.
   */
  @Test
  fun `MUTATION GUARD — a later lowered composable still clears an earlier un-lowered one`() {
    val said = compileAndCollect(
      "order-interleaved",
      """
      package demo
      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.Composer

      @Composable
      fun First(name: String) {
        println(name)
      }

      @Composable
      fun Second(name: String, `${'$'}composer`: Composer?) {
        println(name)
      }
      """,
    )
    assertTrue(
      "a module whose LATER composable carries \$composer must not be reported as a violation — " +
        "the walk stopped too early. Said:\n$said",
      said.isEmpty(),
    )
  }

  /**
   * The kill switch's off arm. The full walk must reach exactly the same verdicts, or the short-circuit
   * is not an optimisation but a behaviour change.
   */
  @Test
  fun `the OFF arm reaches the same verdicts as the short-circuited walk`() {
    val key = "hotswan.test.composeSentinelShortCircuit"
    val previous = System.getProperty(key)
    System.setProperty(key, "false")
    try {
      assertTrue(
        "with the walk un-pruned the sentinel must still fire",
        compileAndCollect(
          "order-off-red",
          """
          package demo
          import androidx.compose.runtime.Composable

          @Composable
          fun Greeting(name: String) {
            println(name)
          }
          """,
        ).contains("Plugin order violation"),
      )
      assertTrue(
        "…and must still stay silent on a lowered module",
        compileAndCollect(
          "order-off-control",
          """
          package demo
          import androidx.compose.runtime.Composable
          import androidx.compose.runtime.Composer

          @Composable
          fun Greeting(name: String, `${'$'}composer`: Composer?) {
            println(name)
          }
          """,
        ).isEmpty(),
      )
    } finally {
      if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
    }
  }
}
