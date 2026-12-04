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

import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_ARM
import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_INLINE
import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_INLINE_UNSHARED
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.InsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.analysis.Analyzer
import org.jetbrains.org.objectweb.asm.tree.analysis.Frame
import org.jetbrains.org.objectweb.asm.tree.analysis.SourceInterpreter
import org.jetbrains.org.objectweb.asm.tree.analysis.SourceValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The post pass opens the producer's wrapper group around an inline callee's content. Real Compose lowering,
 * hand-written anchors (the producer's half is pinned by `OpStreamProducerInlineWrapGoldenTest`), read back off the
 * bytecode with ASM: the content's calls sit between `startReplaceGroup(<anchor key>)` and `endReplaceGroup()`, inside
 * the inline callee's own calls; a content that starts with a loop is wrapped like any other; a crossinline content,
 * which Compose groups itself, has that group re-keyed instead; a withdrawn anchor, or one the producer handed on
 * unshared, still wraps, under a key the interpreted body never uses; and a content control leaves early is declined
 * unchanged.
 */
class InlineWrapStabilizerTest {

  @get:Rule val tmp = TemporaryFolder()

  private val template = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

    @Composable fun Leaf(t: String) { }
    @Composable inline fun InlineBox(content: @Composable () -> Unit) { Leaf("before"); content(); Leaf("after") }
    @Composable inline fun CrossBox(crossinline content: @Composable () -> Unit) { Leaf("before"); content(); Leaf("after") }

    @HotSwanGroupKeys(@Wrapped@)
    @Composable fun Wrapped(p: String) {
      InlineBox { val x = remember { 1 }; Leaf(p) }
    }

    @HotSwanGroupKeys(@Early@)
    @Composable fun Early(p: String, on: Boolean) {
      InlineBox {
        Leaf(p)
        if (on) return@InlineBox
        Leaf("tail")
      }
    }

    @HotSwanGroupKeys(@LoopFirst@)
    @Composable fun LoopFirst(items: List<String>) {
      InlineBox { items.forEach { Leaf(it) }; Leaf("t") }
    }

    @HotSwanGroupKeys(@Cross@)
    @Composable fun Cross(p: String) {
      CrossBox { val x = remember { 1 }; Leaf(p) }
    }

    @HotSwanGroupKeys(@Withdrawn@)
    @Composable fun Withdrawn(p: String) {
      InlineBox { Leaf(p); Leaf("w") }
    }

    @HotSwanGroupKeys(@Unshared@)
    @Composable fun Unshared(p: String) {
      InlineBox { Leaf(p); Leaf("u") }
    }

    @Composable fun Sink2(onEvent: suspend () -> String) { }

    @HotSwanGroupKeys(@DeclinedShared@)
    @Composable fun DeclinedShared(load: suspend () -> ByteArray) {
      InlineBox { Sink2(onEvent = { load().decodeToString() }); Leaf("ds") }
    }

    @HotSwanGroupKeys(@DeclinedUnshared@)
    @Composable fun DeclinedUnshared(load: suspend () -> ByteArray) {
      InlineBox { Sink2(onEvent = { load().decodeToString() }); Leaf("du") }
    }

    @HotSwanGroupKeys(@DeclinedEarly@)
    @Composable fun DeclinedEarly(load: suspend () -> ByteArray, on: Boolean) {
      InlineBox {
        Sink2(onEvent = { load().decodeToString() })
        if (on) return@InlineBox
        Leaf("de")
      }
    }

    @HotSwanGroupKeys(@Unknown@)
    @Composable fun Unknown(p: String) {
      Leaf(p)
    }
  """.trimIndent()

  private class Anchor(val kind: Int, val element: String, val key: Int)

  private val anchors = mapOf(
    "Wrapped" to listOf(Anchor(KIND_INLINE, "{ val x = remember { 1 }; Leaf(p) }", WRAPPED)),
    "Early" to listOf(Anchor(KIND_INLINE, "{\n    Leaf(p)\n    if (on) return@InlineBox\n    Leaf(\"tail\")\n  }", EARLY)),
    "LoopFirst" to listOf(Anchor(KIND_INLINE, "{ items.forEach { Leaf(it) }; Leaf(\"t\") }", LOOP_FIRST)),
    "Cross" to listOf(Anchor(KIND_INLINE, "{ val x = remember { 1 }; Leaf(p) }", CROSS)),
    // An arm anchor inside the content that names nothing: the content's anchor is withdrawn, so its wrapper opens under
    // a key the interpreted body never uses.
    "Withdrawn" to listOf(
      Anchor(KIND_INLINE, "{ Leaf(p); Leaf(\"w\") }", WITHDRAWN),
      Anchor(KIND_ARM, "Leaf(\"w\")", 0x0E0E0066),
    ),
    // Handed on unshared by the producer, carrying the interpreted key.
    "Unshared" to listOf(Anchor(KIND_INLINE_UNSHARED, "{ Leaf(p); Leaf(\"u\") }", UNSHARED)),
    // A memo site the adapter cannot key (a suspend capture) inside each: it withdraws the first wrapper's shared key,
    // and nothing from the second, which shared none.
    "DeclinedShared" to listOf(Anchor(KIND_INLINE, "{ Sink2(onEvent = { load().decodeToString() }); Leaf(\"ds\") }", DECLINED_SHARED)),
    "DeclinedUnshared" to listOf(Anchor(KIND_INLINE_UNSHARED, "{ Sink2(onEvent = { load().decodeToString() }); Leaf(\"du\") }", DECLINED_UNSHARED)),
    // A decline inside a wrapper the pass itself declines (an early return) withdrew nothing either.
    "DeclinedEarly" to listOf(
      Anchor(
        KIND_INLINE,
        "{\n    Sink2(onEvent = { load().decodeToString() })\n    if (on) return@InlineBox\n    Leaf(\"de\")\n  }",
        DECLINED_EARLY,
      ),
    ),
    // A kind only a producer of another version writes.
    "Unknown" to listOf(Anchor(UNKNOWN_KIND, "Leaf(p)", 0x0E0E000A)),
  )

  /** A fixed-width array literal, so the offsets computed on the text stay true once the keys are written in. */
  private fun literal(values: List<Int>): String = values.joinToString(", ", "[", "]") { it.toString().padEnd(11) }

  private fun source(): String {
    fun fill(text: String, values: (String) -> List<Int>): String =
      anchors.keys.fold(text) { t, fn -> t.replace("@$fn@", literal(values(fn))) }
    val sized = fill(template) { fn -> List(anchors.getValue(fn).size * 5) { 0 } }
    return fill(template) { fn ->
      anchors.getValue(fn).flatMap { a ->
        // `fun $fn(`, with the parenthesis: `fun Cross` alone would match `fun CrossBox` above it.
        val start = sized.indexOf(a.element, sized.indexOf("fun $fn("))
        check(start >= 0) { "no ${a.element}" }
        listOf(a.kind, start, start + a.element.length, 0, a.key)
      }
    }
  }

  private fun compile(folder: String, sourceInformation: Boolean, options: List<String> = emptyList()): RealComposeK2Compiler.Result {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "inline-wrap-$folder",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source()),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true") + options,
      jvmTarget = "11",
      composePluginOptions = if (sourceInformation) listOf("sourceInformation=true") else emptyList(),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    return app
  }

  /** The int constant that produced argument [arg] (receiver excluded) of [call], via ASM's data flow. */
  private fun constArg(m: MethodNode, frames: Array<Frame<SourceValue>?>, call: MethodInsnNode, arg: Int): Int? {
    val argCount = Type.getArgumentTypes(call.desc).size
    val frame = frames[m.instructions.indexOf(call)] ?: return null
    val producer = frame.getStack(frame.stackSize - argCount + arg).insns.singleOrNull() ?: return null
    return when {
      producer is LdcInsnNode && producer.cst is Int -> producer.cst as Int
      producer is IntInsnNode && (producer.opcode == Opcodes.BIPUSH || producer.opcode == Opcodes.SIPUSH) -> producer.operand
      producer is InsnNode && producer.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> producer.opcode - Opcodes.ICONST_0
      else -> null
    }
  }

  /** Per method whose calls reach `Leaf`, the group, `remember` and `Leaf` calls in bytecode order. */
  private fun calls(app: RealComposeK2Compiler.Result): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    app.classesDir.walkTopDown().filter { it.isFile && it.name == "ScreenKt.class" }.forEach { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      for (m in c.methods) {
        val relevant = m.instructions.filterIsInstance<MethodInsnNode>()
          .filter { it.name in setOf("Leaf", "startReplaceGroup", "endReplaceGroup", "rememberedValue") }
        if (relevant.none { it.name == "Leaf" }) continue
        val frames = Analyzer(SourceInterpreter()).analyze(c.name, m)
        out[m.name] = relevant.map { call ->
          if (call.name == "startReplaceGroup") "start:${constArg(m, frames, call, 0)}" else call.name
        }
      }
    }
    return out
  }

  private fun Map<String, List<String>>.withKey(key: Int): List<String> = entries.single { (_, c) -> "start:$key" in c }.value

  @Test
  fun `the content's calls sit inside the wrapper, between the inline callee's own`() {
    for (sourceInformation in listOf(false, true)) {
      val app = compile("wrap-$sourceInformation", sourceInformation)
      val byMethod = calls(app)
      assertEquals(
        "sourceInformation=$sourceInformation: $byMethod",
        listOf("Leaf", "start:$WRAPPED", "rememberedValue", "Leaf", "endReplaceGroup", "Leaf"),
        byMethod.withKey(WRAPPED),
      )
      // A content that starts with a loop is wrapped like any other: whether control leaves the lambda decides, not a
      // head-group check (on Kotlin/Native `var $composer` comes first, so such a check would never fire there).
      val loop = byMethod.withKey(LOOP_FIRST)
      assertEquals("sourceInformation=$sourceInformation: $loop", "start:$LOOP_FIRST", loop[1])
      assertEquals("the wrapper closes after the content's last call", listOf("Leaf", "endReplaceGroup", "Leaf"), loop.takeLast(3))
      assertTrue(
        "the coverage line counts every one: ${app.pluginLog}",
        app.pluginLog.any { "inline content keys: 7/9 wrapped (1 crossinline re-keyed, 3 unshared), 2 left to the interpreted body alone" in it },
      )
    }
  }

  @Test
  fun `a crossinline content's own Compose group takes the key, and no second group opens`() {
    val byMethod = calls(compile("cross", sourceInformation = false))
    val cross = byMethod.withKey(CROSS)
    assertEquals("$byMethod", listOf("Leaf", "start:$CROSS", "rememberedValue", "Leaf", "endReplaceGroup", "Leaf"), cross)
  }

  @Test
  fun `a withdrawn anchor still wraps, under a key the interpreted body never uses`() {
    val byMethod = calls(compile("withdrawn", sourceInformation = false))
    val unshared = (31 * WITHDRAWN + 29).let { if (it == 0) 1 else it }
    assertTrue("no method opens the shared key: $byMethod", byMethod.values.none { c -> "start:$WITHDRAWN" in c })
    assertEquals("$byMethod", listOf("Leaf", "start:$unshared", "Leaf", "Leaf", "endReplaceGroup", "Leaf"), byMethod.withKey(unshared))
  }

  @Test
  fun `an anchor the producer handed on unshared wraps under the derived key, never the one it carries`() {
    val byMethod = calls(compile("unshared", sourceInformation = false))
    val derived = (31 * UNSHARED + 29).let { if (it == 0) 1 else it }
    assertTrue("no method opens the interpreted key: $byMethod", byMethod.values.none { c -> "start:$UNSHARED" in c })
    assertEquals("$byMethod", listOf("Leaf", "start:$derived", "Leaf", "Leaf", "endReplaceGroup", "Leaf"), byMethod.withKey(derived))
  }

  @Test
  fun `a memo decline withdraws a shared wrapper key and reports none for an unshared one`() {
    // The adapter looks for memo sites it cannot key only with its memo arm, which rides `promoteFileLocalRefs`.
    val app = compile("declined", sourceInformation = false, options = listOf("promoteFileLocalRefs=true"))
    val byMethod = calls(app)
    for (key in listOf(DECLINED_SHARED, DECLINED_UNSHARED)) {
      assertTrue("no method opens $key: $byMethod", byMethod.values.none { c -> "start:$key" in c })
      assertTrue("$key wraps under the derived key: $byMethod", byMethod.values.any { c -> "start:${31 * key + 29}" in c })
    }
    assertTrue(
      "only the shared one is said to be withdrawn, not the unshared one nor the one in a declined wrapper: ${app.pluginLog}",
      app.pluginLog.any { "memo declines: 3, 1 withdrew the shared key of their group" in it },
    )
  }

  @Test
  fun `an anchor kind this pass does not know is a warning naming the version mismatch`() {
    val app = compile("unknown", sourceInformation = false)
    assertTrue(
      "said loudly, with the remedy: ${app.pluginLog}",
      app.pluginLog.any {
        it.startsWith("WARNING: [HotSwan v2] group-key anchors of a kind this compiler plugin does not know ([$UNKNOWN_KIND])") &&
          "Resolve `interpreter-compiler` and `interpreter-compiler-pre` at one version" in it
      },
    )
  }

  @Test
  fun `a content control leaves early is declined unchanged`() {
    val app = compile("early", sourceInformation = false)
    val byMethod = calls(app)
    assertTrue("no method opens the declined key: $byMethod", byMethod.values.none { c -> "start:$EARLY" in c })
    assertTrue(
      "declined with its reason: ${app.pluginLog}",
      app.pluginLog.any { "[Early: an early return at" in it },
    )
  }

  private companion object {
    const val WRAPPED = 0x0E0E0001
    const val EARLY = 0x0E0E0002
    const val LOOP_FIRST = 0x0E0E0003
    const val CROSS = 0x0E0E0004
    const val WITHDRAWN = 0x0E0E0005
    const val UNSHARED = 0x0E0E0006
    const val DECLINED_SHARED = 0x0E0E0007
    const val DECLINED_UNSHARED = 0x0E0E0008
    const val DECLINED_EARLY = 0x0E0E0009

    // 7 is the call group's.
    const val UNKNOWN_KIND = 8
  }
}
