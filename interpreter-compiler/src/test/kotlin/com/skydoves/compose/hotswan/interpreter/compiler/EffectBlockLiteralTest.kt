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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * **A literal inside an effect's block is not patchable.** The block runs once per launch, so a patched literal there
 * is never read again: the edit has to take the structural reload, which restarts the effect. Kotlin/Native leaves a
 * capture-free block unmemoized, and keying it there would let the IDE patch a block that never runs again.
 * `@DontMemoize` gives a JVM compile the same unmemoized block. The effect's own key, the body and an event lambda keep
 * their keys: each is read again by what it belongs to.
 */
class EffectBlockLiteralTest {

  @get:Rule val tmp = TemporaryFolder()

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    object Interpreter {
      fun literalString(key: String, default: String): String = default
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
    }
  """.trimIndent()

  private val corpus = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.DisposableEffect
    import androidx.compose.runtime.DontMemoize
    import androidx.compose.runtime.LaunchedEffect

    fun log(s: String) { }
    @Composable fun Sink(s: String) { }
    @Composable fun Press(onClick: () -> Unit) { }

    @Composable fun Host(p: String) {
      Sink("BODY_LIT")
      LaunchedEffect("KEY_LIT", @DontMemoize { log("EFFECT_LIT") })
      DisposableEffect(p, @DontMemoize { log("DISPOSE_LIT"); onDispose { log("OFF_LIT") } })
      Press(onClick = @DontMemoize { log("EVENT_LIT") })
    }
  """.trimIndent()

  @Test fun `an effect block's literals stay unwrapped, its key and everything else keep theirs`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("effect-block-literals"),
      moduleName = "effectliterals",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Corpus.kt" to corpus),
      hotswanPluginOptions = listOf("literalPatching=true"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)
    val wrapped = WrappedLiteralKeys.offsetsIn(r.classesDir, "Corpus.kt").keys
    fun keyed(needle: String): Boolean = corpus.indexOf("\"$needle\"").also { require(it >= 0) } in wrapped
    assertEquals(
      mapOf(
        "BODY_LIT" to true,
        "KEY_LIT" to true,
        "EVENT_LIT" to true,
        "EFFECT_LIT" to false,
        "DISPOSE_LIT" to false,
        "OFF_LIT" to false,
      ),
      listOf("BODY_LIT", "KEY_LIT", "EVENT_LIT", "EFFECT_LIT", "DISPOSE_LIT", "OFF_LIT").associateWith { keyed(it) },
    )
  }
}
