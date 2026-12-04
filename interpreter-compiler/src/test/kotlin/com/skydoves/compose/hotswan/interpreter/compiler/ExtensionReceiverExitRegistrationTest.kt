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
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * An EXIT with an extension receiver (`ColumnScope.AnimatedVisibility`) registers, its receiver from `args[0]`.
 * If the registrar refused any receiver while the producer emitted such calls, neither `ColumnScope` nor
 * `RowScope.AnimatedVisibility` would be registered and every push naming one would ride a delta. The invoker's
 * `$changed` must place the content's `Different` in the slot Compose gives it with a receiver in front, which this
 * reads off Compose's own call of the same callee (real Compose plugin, ASM), not off a belief about it.
 */
class ExtensionReceiverExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package demo

    import androidx.compose.runtime.Composable

    interface Scope
    object ScopeImpl : Scope
    fun scopeOf(): Scope = ScopeImpl

    @Composable fun Leaf(x: Int) { }
    @Composable fun Scope.Item(a: Int = 1, content: @Composable () -> Unit) { Leaf(a); content() }
    // Compose's own call: its changed-word constant names the content's slot.
    @Composable fun Host() { scopeOf().Item(a = 5) { Leaf(2) } }
  """

  private fun ints(m: MethodNode): List<Int> = m.instructions.mapNotNull { insn: AbstractInsnNode ->
    when {
      insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
      insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
      insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
      else -> null
    }
  }

  private fun callsItem(m: MethodNode): Boolean =
    m.instructions.any { it is MethodInsnNode && it.opcode == Opcodes.INVOKESTATIC && it.owner == "demo/ScreenKt" && it.name == "Item" }

  @Test fun `an extension-receiver composable registers with its receiver from args 0 and Compose's changed slots`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("ext-receiver-exit"),
      moduleName = "ext-receiver",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val nodes = app.emittedClassInternalNames().mapNotNull { n -> app.bytesOf(n)?.let { n to ClassNode().also { c -> ClassReader(it).accept(c, 0) } } }

    // Registered under the id the producer emits (`^ext:` names the receiver).
    val id = "demo.Item(^ext:demo.Scope,kotlin.Int,kotlin.Function2)".hashCode()
    val generated = nodes.filter { it.first.contains("/generated/") }
    assertTrue("the Item EXIT registers under $id", generated.any { (_, c) -> c.methods.any { id in ints(it) } })

    // The invoker: takes the args array and calls Item with `args[0] as Scope` for the receiver.
    val invoker = nodes.flatMap { (_, c) -> c.methods }.single { m -> m.desc.contains("[Ljava/lang/Object;") && callsItem(m) }
    assertTrue(
      "the receiver is `args[0]` cast to the scope",
      invoker.instructions.any { it is TypeInsnNode && it.opcode == Opcodes.CHECKCAST && it.desc == "demo/Scope" },
    )

    // Compose's own call: `$changed` is the second-to-last int argument, and `a` (Static) precedes the content (Static).
    // Compose may move a body into a lambda (`Host$lambda$0`), so the call is looked for in every `Host*` method.
    val call = nodes.single { it.first == "demo/ScreenKt" }.second.methods.filter { it.name.startsWith("Host") }
      .flatMap { m -> m.instructions.filter { it is MethodInsnNode && it.name == "Item" } }.single()
    val pushed = generateSequence(call.previous) { it.previous }.mapNotNull { insn ->
      when {
        insn is IntInsnNode && (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) -> insn.operand
        insn is LdcInsnNode && insn.cst is Int -> insn.cst as Int
        insn is InsnNode && insn.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> insn.opcode - Opcodes.ICONST_0
        else -> null
      }
    }.take(2).toList()
    val composeChanged = pushed[1] // pushed in reverse: [$default, $changed]
    // Compose marks the content lambda (its last source param); the receiver and `a` may carry no bits. Expected:
    // 256, the content in slot 2 behind the receiver (0) and `a` (1).
    val slots = (0 until 10).filter { s -> (composeChanged ushr (3 * s + 1)) and 0b111 != 0 }
    assertTrue("Compose marks the content's slot in $composeChanged", slots.isNotEmpty())
    val contentSlot = slots.last()
    assertTrue(
      "the invoker marks the content Different in Compose's slot $contentSlot (ints: ${ints(invoker)})",
      (0b010 shl (3 * contentSlot + 1)) in ints(invoker),
    )
  }
}
