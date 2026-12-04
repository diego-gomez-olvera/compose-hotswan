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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Every group key is salted with its group's own-slot layout, group keys or not. Real Compose plugin, the real
 * `layoutKeys` option. Unsalted, an arm is keyed by its ordinal alone, so an edit that inserts a `remember` into it
 * re-enters it under the same key between two interpreted versions and every later slot is read one off (the
 * testbed's `LayoutKeyTest` pins what that does). The expectations are formulas independent of the stream.
 */
class OpStreamProducerLayoutKeysGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  /** Group keys stay off unless the annotation they are written into resolves (`OpStreamManifestExtension`). */
  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Leaf(text: String) { }
    @Composable fun Base(on: Boolean) { if (on) { Leaf("a") } }
    @Composable fun ValueEdit(on: Boolean) { if (on) { Leaf("b") } }
    @Composable fun AddsRemember(on: Boolean) { if (on) { val s = remember { mutableStateOf(0) }; Leaf("a") } }
  """.trimIndent()

  private fun compiled(folder: String, options: List<String>): ComposeSlotShapeOracle.Manifest {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-layout-keys-$folder",
      sources = mapOf("Screen.kt" to screen, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
  }

  /** The op-29 of [fn]'s stream: `[thenKey, elseKey]`. */
  private fun ComposeSlotShapeOracle.Manifest.armKeys(fn: String): List<Int> {
    val ops = (streams["demo.$fn(kotlin.Boolean)".hashCode()] ?: throw AssertionError("demo.$fn has no stream")).ops
    val at = ops.indexOf(29).also { assertTrue("$fn opens a composable `if`: ${ops.toList()}", it >= 0) }
    return listOf(ops[at + 1], ops[at + 3])
  }

  private fun ordinal(then: Boolean) = ("HotSwanIf|0|" + if (then) "then" else "else").hashCode()

  @Test
  fun `without group keys an arm's key follows its own-slot layout and nothing else`() {
    val m = compiled("salted", listOf("layoutKeys=true"))
    assertEquals("a value edit keeps both keys", m.armKeys("Base"), m.armKeys("ValueEdit"))
    assertNotEquals("an inserted `remember` moves its arm's key", m.armKeys("Base")[0], m.armKeys("AddsRemember")[0])
    assertEquals("and only its arm's", m.armKeys("Base")[1], m.armKeys("AddsRemember")[1])
  }

  @Test
  fun `the kill switch keys an arm by its ordinal alone, whatever its slots`() {
    val m = compiled("ordinal", emptyList())
    assertEquals(listOf(ordinal(true), ordinal(false)), m.armKeys("Base"))
    // Without the salt, an inserted `remember` leaves the key where it was.
    assertEquals(m.armKeys("Base"), m.armKeys("AddsRemember"))
  }

  @Test
  fun `the salt is the group keys' own, so turning group keys on later re-keys nothing`() {
    val salted = compiled("layout-only", listOf("layoutKeys=true"))
    val keyed = compiled("group-keys", listOf("memoSlots=true", "memoReinitArm=true", "groupKeys=true"))
    for (fn in listOf("Base", "ValueEdit", "AddsRemember")) {
      assertEquals(fn, keyed.armKeys(fn), salted.armKeys(fn))
      assertNotEquals("$fn is salted", ordinal(true), salted.armKeys(fn)[0])
    }
  }
}
