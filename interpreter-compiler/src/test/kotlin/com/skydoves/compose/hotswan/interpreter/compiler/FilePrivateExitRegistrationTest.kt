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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * A file-private composable is registered as an exit from its own file, under its salted id. The producer inlines a
 * private callee, and where it cannot (for example a private header whose body calls a two-content composable op-37
 * does not take) a file-private one rides the exit paths under `"<key>@<file salt>"`. The registrar's file cannot
 * reference a private declaration, so the registration goes into the file's `hotSwanFilePrivates$<salt>()`, with the
 * register function the module registrar gives each shape. The salt is recomputed here from its definition, and the
 * shape each id registers under is read off the bytecode (ASM), not off a count.
 */
class FilePrivateExitRegistrationTest {

  @get:Rule val tmp = TemporaryFolder()

  private val source = """
    package demo

    import androidx.compose.runtime.Composable

    interface PanelScope
    object PanelScopeImpl : PanelScope

    @Composable fun Leaf(text: String) { }

    @Composable private fun Plain(text: String) { Leaf(text) }
    @Composable private fun Framed(title: String, content: @Composable () -> Unit) { Leaf(title); content() }
    @Composable private fun Scoped(title: String, content: @Composable PanelScope.() -> Unit) { Leaf(title); PanelScopeImpl.content() }
    @Composable private fun Two(a: @Composable () -> Unit, b: @Composable () -> Unit) { a(); b() }
    @Composable private fun Opt(title: String, content: @Composable () -> Unit = { }) { Leaf(title); content() }
    @Composable private fun <T : Comparable<T>> Ranked(value: T) { }
    @Composable private inline fun Inlined(text: String) { Leaf(text) }
    @Composable private fun Pair2(t: String, cell: @Composable (Int, String) -> Unit = { _, s -> Leaf(s) }) { cell(0, t) }
    // Nothing calls it (a preview, typically), so nothing could reach its EXIT.
    @Composable private fun Unused(text: String) { Leaf(text) }
    // Hand-marked: registered from its own file like the blanket ones, so the module pass must not call it skipped.
    @com.skydoves.compose.hotswan.reload.ComposableThunk @Composable private fun Marked(text: String) { Leaf(text) }

    @Composable fun Host() {
      Plain("a")
      Framed("t") { Leaf("in") }
      Scoped("t") { Leaf("in") }
      Two({ Leaf("a") }, { Leaf("b") })
      Opt("t")
      Ranked(1)
      Inlined("i")
      Pair2("p")
      Marked("m")
    }
  """

  private fun saltOf(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.absolutePath.toByteArray(Charsets.UTF_8))
      .take(8).joinToString("") { "%02x".format(it) }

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

  @Test fun `each file-private composable registers from its own file under its salted id and its shape's register`() {
    val workDir = tmp.newFolder("file-private-exit")
    val app = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "file-private-exit",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    val salt = saltOf(File(workDir, "src/Screen.kt"))
    fun id(key: String) = "$key@$salt".hashCode()

    val facade = ClassNode().also { ClassReader(app.bytesOf("demo/ScreenKt")!!).accept(it, 0) }
    val fileFn = facade.methods.single { it.name == "hotSwanFilePrivates\$$salt" }
    val keys = mapOf(
      "Plain" to "demo.Plain(kotlin.String)",
      "Framed" to "demo.Framed(kotlin.String,kotlin.Function2)",
      "Scoped" to "demo.Scoped(kotlin.String,kotlin.Function3)",
      "Two" to "demo.Two(kotlin.Function2,kotlin.Function2)",
      "Opt" to "demo.Opt(kotlin.String,kotlin.Function2)",
      "Pair2" to "demo.Pair2(kotlin.String,kotlin.Function4)",
      "Marked" to "demo.Marked(kotlin.String)",
    )
    val registered = registrations(fileFn)
    // Set equality: `Ranked` (a self-referential bound) and `Inlined` (inline) are refused, as a public callee of their
    // shape is, and `Unused` has no call site, so none of them registers under any id.
    assertEquals(
      "every admissible shape registers once under its salted id, with the module registrar's register for that shape",
      setOf(
        id(keys.getValue("Plain")) to "register",
        id(keys.getValue("Framed")) to "registerContent",
        id(keys.getValue("Scoped")) to "registerScopedContent",
        id(keys.getValue("Two")) to "registerMultiContent",
        // A content a call may omit also rides the leaf form, which carries the sentinel.
        id(keys.getValue("Opt")) to "registerContent",
        id(keys.getValue("Opt")) to "register",
        // An omittable arity-2 content: its own map, and the leaf form an omitted call rides.
        id(keys.getValue("Pair2")) to "registerScoped2Content",
        id(keys.getValue("Pair2")) to "register",
        id(keys.getValue("Marked")) to "register",
      ),
      registered.toSet(),
    )
    assertEquals("no id registers twice under one register", registered.size, registered.toSet().size)

    // The registrar calls the file's function and references no private composable itself.
    val registrar = app.emittedClassInternalNames().filter { it.contains("/generated/") }
      .map { n -> ClassNode().also { ClassReader(app.bytesOf(n)!!).accept(it, 0) } }
    val registrarCalls = registrar.flatMap { it.methods }.flatMap { m -> m.instructions.filterIsInstance<MethodInsnNode>() }
    assertTrue("the module registrar calls the file's function", registrarCalls.any { it.name == fileFn.name })
    assertFalse(
      "the registrar's file references no private composable (it would not link on Kotlin/Native)",
      registrarCalls.any { it.owner == "demo/ScreenKt" && it.name in keys.keys },
    )
    val ids = keys.values.map { id(it) }
    assertFalse(
      "no private's id is registered from the registrar",
      registrar.flatMap { it.methods }.any { m -> m.instructions.any { intOf(it) in ids } },
    )
    assertTrue(
      "the census line counts them: ${app.registrarCensusLine}",
      app.registrarCensusLine.orEmpty().contains("(+7 file-private, from their own file)"),
    )
    assertFalse(
      "the hand-marked private is registered, so nothing may call it skipped: ${app.messages}",
      app.messages.any { "demo.Marked` is not public/internal" in it },
    )
  }
}
