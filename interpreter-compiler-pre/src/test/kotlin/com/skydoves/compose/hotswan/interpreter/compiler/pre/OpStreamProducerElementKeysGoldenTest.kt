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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A composable conditional's arms are keyed by their condition, not their ordinal. Real Compose plugin, the real
 * `elementKeys` option. Keyed by ordinal, an arm inserted above same-layout siblings would take the first one's key
 * and each moved arm its neighbour's, so each would re-enter the group, and the state, of the arm that stood there.
 * The streams are compared with each other, not with the formula, so what is pinned is the property: which arm keeps
 * which key across an edit.
 */
class OpStreamProducerElementKeysGoldenTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private val annotationStub = """
    package com.skydoves.compose.hotswan.reload

    annotation class HotSwanGroupKeys(val anchors: IntArray)
  """.trimIndent()

  // Two arms of one own-slot layout, the same with an arm inserted above them, with the
  // first condition edited, and one condition written twice.
  private val screen = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    @Composable fun Leaf(text: String) { }
    @Composable fun Arms(p: String) {
      if (p.length > 0) { val a = remember { mutableStateOf(0) }; Leaf("a") }
      if (p.length < 5) { val b = remember { mutableStateOf(100) }; Leaf("b") }
    }
    @Composable fun ArmsInserted(p: String) {
      if (p.isNotEmpty()) { val n = remember { mutableStateOf(500) }; Leaf("n") }
      if (p.length > 0) { val a = remember { mutableStateOf(0) }; Leaf("a") }
      if (p.length < 5) { val b = remember { mutableStateOf(100) }; Leaf("b") }
    }
    @Composable fun ArmsEdited(p: String) {
      if (p.length > 1) { val a = remember { mutableStateOf(0) }; Leaf("a") }
      if (p.length < 5) { val b = remember { mutableStateOf(100) }; Leaf("b") }
    }
    @Composable fun Twins(p: String) {
      if (p.length > 0) { val a = remember { mutableStateOf(0) }; Leaf("a") }
      if (p.length > 0) { val b = remember { mutableStateOf(0) }; Leaf("b") }
    }
    // A subject `when` reads its subject through a compiler temporary (`tmp<n>_subject`), numbered per function.
    @Composable fun SubjectA(p: String, a: Int, b: Int) {
      when (a) { 1 -> { Leaf("x") } else -> { Leaf("y") } }
    }
    @Composable fun SubjectB(p: String, a: Int, b: Int) {
      when (b) { 1 -> { Leaf("x") } else -> { Leaf("y") } }
    }
    @Composable fun SubjectBThenA(p: String, a: Int, b: Int) {
      when (b) { 2 -> { Leaf("z") } else -> { Leaf("w") } }
      when (a) { 1 -> { Leaf("x") } else -> { Leaf("y") } }
    }
  """.trimIndent()

  private fun compiled(folder: String, options: List<String>): ComposeSlotShapeOracle.Manifest {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "pre-element-keys-$folder",
      sources = mapOf("Screen.kt" to screen, "GroupKeys.kt" to annotationStub),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + options,
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return ComposeSlotShapeOracle.parseManifest(r.opStreamManifest)
  }

  /** Every op-29 of [fn]'s top-level stream, in order: its then-arm key (its else-arm key moves with it). */
  private fun ComposeSlotShapeOracle.Manifest.armKeys(fn: String, params: String = "kotlin.String"): List<Int> {
    val ops = (streams["demo.$fn($params)".hashCode()] ?: throw AssertionError("demo.$fn has no stream")).ops
    // `[29, thenKey, thenIdx, elseKey, elseIdx]`: the two indices are small const positions, which a key never is.
    val keys = ops.indices.filter { i -> ops[i] == 29 && i + 4 < ops.size && ops[i + 2] in 0..63 && ops[i + 4] in 0..63 }
      .map { ops[it + 1] }
    assertTrue("$fn opens composable `if`s: ${ops.toList()}", keys.isNotEmpty())
    return keys
  }

  @Test
  fun `an arm keeps its key when an arm is inserted above it`() {
    val m = compiled("element", listOf("layoutKeys=true", "elementKeys=true"))
    val base = m.armKeys("Arms")
    val inserted = m.armKeys("ArmsInserted")
    assertEquals("three arms after the insertion", 3, inserted.size)
    assertEquals("the first arm keeps its key below the inserted one", base[0], inserted[1])
    assertEquals("and so does the second", base[1], inserted[2])
    assertFalse("the inserted arm takes no key the old arms had", inserted[0] in base)
  }

  @Test
  fun `by ordinal the inserted arm takes the first arm's key`() {
    val m = compiled("ordinal", listOf("layoutKeys=true"))
    assertEquals("the inserted arm re-enters the first arm's group", m.armKeys("Arms")[0], m.armKeys("ArmsInserted")[0])
    assertEquals("the first arm the second's", m.armKeys("Arms")[1], m.armKeys("ArmsInserted")[1])
  }

  @Test
  fun `an edited condition re-keys only its own arm`() {
    val m = compiled("edited", listOf("layoutKeys=true", "elementKeys=true"))
    assertNotEquals("the edited arm is a new arm", m.armKeys("Arms")[0], m.armKeys("ArmsEdited")[0])
    assertEquals("its sibling keeps its key", m.armKeys("Arms")[1], m.armKeys("ArmsEdited")[1])
  }

  @Test
  fun `two arms under one condition still take two keys`() {
    val m = compiled("twins", listOf("layoutKeys=true", "elementKeys=true"))
    val twins = m.armKeys("Twins")
    assertEquals(2, twins.size)
    assertNotEquals("sibling conditionals must not share a key (the occurrence)", twins[0], twins[1])
  }

  /**
   * A subject `when`'s conditions read a compiler temporary. Named by the temporary's name, `when (a)` and `when (b)`
   * with the same cases would be one element (both `tmp0_subject`), and a `when` inserted above would renumber the
   * ones below. Named by what the temporary holds, the subject, they are two elements, and a `when` keeps its key
   * when another is inserted above it.
   */
  @Test
  fun `a subject when is named by its subject, not by the temporary that holds it`() {
    val m = compiled("subject", listOf("layoutKeys=true", "elementKeys=true"))
    val params = "kotlin.String,kotlin.Int,kotlin.Int"
    assertNotEquals("`when (a)` and `when (b)` are two elements", m.armKeys("SubjectA", params)[0], m.armKeys("SubjectB", params)[0])
    assertEquals(
      "a `when` inserted above leaves `when (a)`'s key",
      m.armKeys("SubjectA", params)[0],
      m.armKeys("SubjectBThenA", params)[1],
    )
  }
}
