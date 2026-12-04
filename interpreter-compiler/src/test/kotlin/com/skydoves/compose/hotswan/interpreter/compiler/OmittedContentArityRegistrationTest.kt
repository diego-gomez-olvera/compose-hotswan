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

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A composable whose defaulted content a call omits is registered where the omitted call looks. The producer sends
 * every omitted content to the leaf form (op-4/op-9, the sentinel in the content slot), and op-9 reads only the leaf
 * map. An arity-2 content (`@Composable (A, B) -> Unit`, lowered `Function4`) registered under `registerScoped2Content`
 * alone would pass the device's install check (it reads every map) and then render nothing, so it also rides the leaf
 * form, like arity 0 and 1. The register function each id lands under is read off the generated registrar's bytecode
 * (ASM), as a set.
 */
class OmittedContentArityRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Leaf(text: String) { }

    @Composable fun Plain(t: String, content: @Composable () -> Unit = { }) { Leaf(t); content() }
    @Composable fun Pair2(t: String, cell: @Composable (Int, String) -> Unit = { _, s -> Leaf(s) }) { cell(0, t) }
    @Composable fun Tri(t: String, cell: @Composable (Int, String, Boolean) -> Unit = { _, s, _ -> Leaf(s) }) { cell(0, t, true) }
  """

  private fun intOf(insn: AbstractInsnNode): Int? = when {
    insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
    insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
    insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
    else -> null
  }

  /** Each `HotSwanExitRegistry.<register…>(id, invoker)` in [m], as (the id pushed first after the previous one, its name). */
  private fun registrations(m: MethodNode): List<Pair<Int, String>> {
    val out = ArrayList<Pair<Int, String>>()
    var pending: Int? = null
    for (insn in m.instructions) {
      if (pending == null) pending = intOf(insn)
      if (insn is MethodInsnNode && insn.owner.endsWith("/HotSwanExitRegistry")) {
        out += (pending ?: error("a ${insn.name} with no id before it")) to insn.name
        pending = null
      }
    }
    return out
  }

  @Test fun `an omittable content registers on the leaf form at every arity that has an invoker`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("omitted-content-arity"),
      moduleName = "omitted-content-arity",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val registered = app.emittedClassInternalNames().filter { it.contains("/generated/") }
      .map { n -> ClassNode().also { ClassReader(app.bytesOf(n)!!).accept(it, 0) } }
      .flatMap { it.methods }.flatMap { registrations(it) }.toSet()
    val plain = "demo.Plain(kotlin.String,kotlin.Function2)".hashCode()
    val pair2 = "demo.Pair2(kotlin.String,kotlin.Function4)".hashCode()
    val tri = "demo.Tri(kotlin.String,kotlin.Function5)".hashCode()
    val leaf = "demo.Leaf(kotlin.String)".hashCode()
    assertEquals(
      "arity 0 and 2 each land in their content map AND the leaf map; arity 3 has no invoker at all",
      setOf(
        leaf to "register",
        plain to "registerContent",
        plain to "register",
        pair2 to "registerScoped2Content",
        pair2 to "register",
      ),
      registered.filter { (id, _) -> id in setOf(leaf, plain, pair2, tri) }.toSet(),
    )
  }
}
