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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * An omitted content takes the leaf form only at an arity the registrar serves. Every omitted defaulted content rides
 * the leaf form (op 4/op 9 with the sentinel in its slot). The registrar registers arity 0, 1 and 2 there
 * (`OmittedContentArityRegistrationTest`) and refuses a callee with a 3+ content slot outright, so the leaf form of
 * such a call would name an id nothing registers. That call declines, with a named reason. Real Compose plugin.
 */
class OpStreamProducerOmittedContentArityGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(text: String) { }

    @Composable fun Plain(t: String, content: @Composable () -> Unit = { }) { Leaf(t); content() }
    @Composable fun Pair2(t: String, cell: @Composable (Int, String) -> Unit = { _, s -> Leaf(s) }) { cell(0, t) }
    @Composable fun Tri(t: String, cell: @Composable (Int, String, Boolean) -> Unit = { _, s, _ -> Leaf(s) }) { cell(0, t, true) }

    @Composable fun PlainHost() { Plain("t") }
    @Composable fun Pair2Host() { Pair2("t") }
    @Composable fun TriHost() { Tri("t") }
  """

  private fun compiled(): RealComposePreK2Compiler.Result {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("omitted-content-arity"),
      moduleName = "pre-omitted-content-arity",
      sources = mapOf("Screen.kt" to screen),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  /** The opcode right before [id] in [host]'s stream, or null when the host has no stream or never names [id]. */
  private fun opBefore(r: RealComposePreK2Compiler.Result, host: String, id: Int): Int? {
    val ops = ComposeSlotShapeOracle.parseManifest(r.opStreamManifest).streams["demo.$host()".hashCode()]?.ops ?: return null
    val at = ops.indexOf(id)
    return if (at > 0) ops[at - 1] else null
  }

  @Test
  fun `an omitted content of arity 0 or 2 rides the leaf form, arity 3 bails named`() {
    val r = compiled()
    val leafOps = setOf(4, 9)
    val plain = opBefore(r, "PlainHost", "demo.Plain(kotlin.String,kotlin.Function2)".hashCode())
    assertTrue("PlainHost calls Plain through the leaf form, got op $plain", plain in leafOps)
    val pair2 = opBefore(r, "Pair2Host", "demo.Pair2(kotlin.String,kotlin.Function4)".hashCode())
    assertTrue("Pair2Host calls Pair2 through the leaf form, got op $pair2", pair2 in leafOps)

    assertNull(
      "TriHost has no stream: the leaf form would name an id nothing registers",
      ComposeSlotShapeOracle.parseManifest(r.opStreamManifest).streams["demo.TriHost()".hashCode()],
    )
    val exclusions = r.producerExclusions.readText()
    val record = Regex("\\{[^{}]*\"fqName\": \"demo.TriHost\"[^{}]*").find(exclusions)?.value
    assertNotNull("TriHost is recorded: $exclusions", record)
    assertEquals("CONTENT_ARITY", Regex("\"reason\": \"([A-Z_]+)\"").find(record!!)?.groupValues?.get(1))
    assertTrue("the record names the omitted slot's arity: $record", record.contains("omits a content lambda of arity 3"))
  }
}
