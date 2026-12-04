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
 * An exit's extension receiver is its first arg. `ColumnScope.AnimatedVisibility(visible) { … }` inside a `Column`
 * names its receiver implicitly: the content's own binder. Without the receiver in the stream and a registrar entry
 * for the exit, the device would find the id unregistered. The receiver rides first (here the scoped content's
 * binder, `OP_LOAD_PARAM 0`), and the registrar binds it from `args[0]` (`ExtensionReceiverExitRegistrationTest`).
 * Real Compose plugin.
 */
class OpStreamProducerExtensionReceiverExitGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    interface Scope
    @Composable fun Holder(content: @Composable Scope.() -> Unit) { }
    @Composable fun Scope.Item(a: Int = 1, content: @Composable () -> Unit) { }
    @Composable fun Scope.Chip(label: String) { }
    @Composable fun Leaf(x: Int) { }

    @Composable fun Host(n: Int) {
      Holder {
        Item(a = n) { Leaf(2) }
        Chip("x")
      }
    }
  """

  private fun compiled(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("ext-receiver-exit"),
      moduleName = "pre-ext-receiver-exit",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r.opStreamManifest.readText() + "\n=== exclusions ===\n" + r.producerExclusions.readText()
  }

  @Test
  fun `the receiver rides first into a content EXIT and a leaf EXIT`() {
    val text = compiled()
    val start = text.indexOf("\"funKey\": ${"demo.Host(kotlin.Int)".hashCode()},")
    assertTrue("Host must be covered: $text", start >= 0)
    val next = text.indexOf("\"funKey\":", start + 1)
    val host = text.substring(start, if (next < 0) text.length else next)
    val item = "demo.Item(^ext:demo.Scope,kotlin.Int,kotlin.Function2)".hashCode()
    val chip = "demo.Chip(^ext:demo.Scope,kotlin.String)".hashCode()
    // Inside Holder's scoped content the binder is param 0 and Host's `n` is param 1.
    assertTrue("Item: the receiver, then `a`, then the content EXIT; $host", Regex("8, 0, 8, 1, 6, $item, ").containsMatchIn(host))
    assertTrue("Chip: the receiver, then the label, two args; $host", Regex("8, 0, 7, \\d+, 9, $chip, 2\\b").containsMatchIn(host))
  }
}
