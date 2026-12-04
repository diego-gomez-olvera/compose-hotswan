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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A constructor needs no stability marker: the compiled body runs it at the same point on every composition, so the
 * registered call is the same call. The op-13 stability bar bounds which factories register, against a budget
 * constructors take no share of. A generic class and a `@Composable`-typed parameter still refuse, each named.
 * Real Compose plugin; streams pinned exact.
 */
class OpStreamProducerUnmarkedConstructorGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    data class Item(val title: String, val now: Boolean = false)
    class Holder<T>(val value: T)
    class Slot(val content: @Composable () -> Unit)

    @Composable fun ItemSink(item: Item) { }
    @Composable fun AnySink(value: Any) { }

    @Composable fun ItemHost(title: String) { ItemSink(Item(title)) }
    @Composable fun GenericHost() { AnySink(Holder(1)) }
    @Composable fun SlotHost(content: @Composable () -> Unit) { AnySink(Slot(content)) }
    @Composable fun TryHost() { ItemSink(Item(try { "a" } catch (e: Exception) { "b" })) }
  """

  private fun compiled(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("unmarked-ctor"),
      moduleName = "pre-unmarked-ctor",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + r.producerExclusions.readText()
  }

  @Test
  fun `an unmarked data class is constructed through its registered constructor`() {
    val text = compiled()
    val ctor = "demo.Item.<init>(kotlin.String,kotlin.Boolean)".hashCode()
    val sink = "demo.ItemSink(demo.Item)".hashCode()
    assertTrue(
      "the param, then the constructor with its trailing default left off, then the sink; $text",
      text.contains("\"ops\": [8, 0, 13, $ctor, 1, 9, $sink, 1]"),
    )
  }

  /** `content` itself pushes (op-8), so only the constructor's own gate stands between `SlotHost` and a stream. */
  @Test
  fun `a generic class and a composable-typed parameter still refuse, each named`() {
    val text = compiled()
    assertTrue("GenericHost: $text", Regex("GenericHost[^}]*GENERIC").containsMatchIn(text))
    assertTrue(
      "SlotHost: $text",
      Regex("SlotHost[^}]*a `@Composable` function-typed constructor param").containsMatchIn(text),
    )
  }

  @Test
  fun `an argument that does not push is named by its own cause`() {
    val text = compiled()
    assertTrue(
      "TryHost: $text",
      Regex("TryHost[^}]*constructor `demo.Item\\(…\\)`: arg `title: kotlin.String` has no pushable encoding: IrTry of type `kotlin.String`")
        .containsMatchIn(text),
    )
  }
}
