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
import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_LAMBDA
import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_LOOP
import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_MOVABLE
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
 * The post pass writes the producer's keys into the compiled groups the anchors name. Real Compose lowering,
 * hand-written anchors (the producer's half is pinned on its own side), read back off the bytecode with ASM: every
 * anchored group start carries the anchor's key, and the report counts what it examined.
 */
class GroupKeyStabilizerTest {

  @get:Rule val tmp = TemporaryFolder()

  private val template = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

    @Composable fun Leaf(t: String) { }
    @Composable fun Box2(content: @Composable () -> Unit) { content() }

    @HotSwanGroupKeys(@Arms@)
    @Composable fun Arms(on: Boolean, p: String) {
      if (on) { Leaf("a") } else { Leaf("b") }
      if (on) { Leaf(p) }
      Leaf("after")
    }

    @HotSwanGroupKeys(@Loops@)
    @Composable fun Loops(items: List<String>, n: Int) {
      for (s in items) Leaf(s)
      Leaf("after")
      items.forEach { Leaf(it) }
      Leaf("after2")
      key(n) { Leaf("k") }
    }

    @HotSwanGroupKeys(@Lambdas@)
    @Composable fun Lambdas(p: String) {
      Box2 { Leaf(p) }
      Box2 { Leaf("free") }
    }

    val flag: Boolean get() = true

    @HotSwanGroupKeys(@Hoisted@)
    @Composable fun Hoisted() {
      Box2 { if (flag) { Leaf("x") } }
    }
  """.trimIndent()

  /** A fixed-width array literal, so the offsets computed on the text stay true once the keys are written in. */
  private fun literal(values: List<Int>): String = values.joinToString(", ", "[", "]") { it.toString().padEnd(11) }

  private class Anchor(val kind: Int, val element: String, val after: String, val index: Int, val key: Int)

  /** Resolves each anchor's element (the first [Anchor.element] after [Anchor.after]) to its offsets on the final text. */
  private fun source(anchors: Map<String, List<Anchor>>, text: String = template): String {
    fun fill(text: String, values: (String) -> List<Int>): String =
      anchors.keys.fold(text) { t, fn -> t.replace("@$fn@", literal(values(fn))) }
    val sized = fill(text) { fn -> List(anchors.getValue(fn).size * 5) { 0 } }
    return fill(text) { fn ->
      anchors.getValue(fn).flatMap { a ->
        val start = sized.indexOf(a.element, sized.indexOf(a.after))
        check(start >= 0) { "no ${a.element}" }
        listOf(a.kind, start, start + a.element.length, a.index, a.key)
      }
    }
  }

  /** The int constant that produced argument [arg] (0-based, receiver excluded) of [call], via ASM's data flow. */
  private fun constArg(owner: String, m: MethodNode, frames: Array<Frame<SourceValue>?>, call: MethodInsnNode, arg: Int): Int? {
    val argCount = Type.getArgumentTypes(call.desc).size
    val frame = frames[m.instructions.indexOf(call)] ?: return null
    val value = frame.getStack(frame.stackSize - argCount + arg)
    val producer = value.insns.singleOrNull() ?: return null
    return when {
      producer is LdcInsnNode && producer.cst is Int -> producer.cst as Int
      producer is IntInsnNode && (producer.opcode == Opcodes.BIPUSH || producer.opcode == Opcodes.SIPUSH) -> producer.operand
      producer is InsnNode && producer.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> producer.opcode - Opcodes.ICONST_0
      else -> null
    }
  }

  /** Per method, the key of every group start and lambda factory call, in order. */
  private fun groupKeys(app: RealComposeK2Compiler.Result): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    app.classesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      for (m in c.methods) {
        val calls = m.instructions.filterIsInstance<MethodInsnNode>().filter { it.name in KEYED_CALLS }
        if (calls.isEmpty()) continue
        val frames = Analyzer(SourceInterpreter()).analyze(c.name, m)
        // A hoisted lambda's body method is named after Compose's own key (`lambda__908489181$lambda$0`), not ours.
        val method = if ("ComposableSingletons" in c.name && m.name.startsWith("lambda")) "<hoisted body>" else m.name
        out["${c.name}.$method"] = calls.map { call ->
          val kind = when (call.name) {
            "startReplaceGroup" -> "replace"
            "startMovableGroup" -> "movable"
            else -> "lambda"
          }
          "$kind:${constArg(c.name, m, frames, call, 0)}"
        }
      }
    }
    return out
  }

  private val KEYED_CALLS = setOf("startReplaceGroup", "startMovableGroup", "rememberComposableLambda", "composableLambdaInstance")

  private val anchors = mapOf(
    "Arms" to listOf(
      // `if … else`: both arms. A one-armed `if`: its arm and the else Compose synthesizes, index 1.
      Anchor(KIND_ARM, "if (on) { Leaf(\"a\") } else { Leaf(\"b\") }", "fun Arms", 0, 0x0A0A0001),
      Anchor(KIND_ARM, "if (on) { Leaf(\"a\") } else { Leaf(\"b\") }", "fun Arms", 1, 0x0A0A0002),
      Anchor(KIND_ARM, "if (on) { Leaf(p) }", "fun Arms", 0, 0x0A0A0003),
      Anchor(KIND_ARM, "if (on) { Leaf(p) }", "fun Arms", 1, 0x0A0A0004),
    ),
    "Loops" to listOf(
      Anchor(KIND_LOOP, "for (s in items) Leaf(s)", "fun Loops", 0, 0x0B0B0001),
      // K2 starts a qualified call at its selector.
      Anchor(KIND_LOOP, "forEach { Leaf(it) }", "fun Loops", 0, 0x0B0B0002),
      Anchor(KIND_MOVABLE, "key(n) { Leaf(\"k\") }", "fun Loops", 0, 0x0B0B0003),
    ),
    "Lambdas" to listOf(
      // A capturing content (`rememberComposableLambda` in the body) and a capture-free one (a singleton).
      Anchor(KIND_LAMBDA, "{ Leaf(p) }", "fun Lambdas", 0, 0x0C0C0001),
      Anchor(KIND_LAMBDA, "{ Leaf(\"free\") }", "fun Lambdas", 0, 0x0C0C0002),
    ),
    // A capture-free content moves into `ComposableSingletons` with its body: its arms are found there.
    "Hoisted" to listOf(
      Anchor(KIND_LAMBDA, "{ if (flag) { Leaf(\"x\") } }", "fun Hoisted", 0, 0x0D0D0001),
      Anchor(KIND_ARM, "if (flag) { Leaf(\"x\") }", "fun Hoisted", 0, 0x0D0D0002),
      Anchor(KIND_ARM, "if (flag) { Leaf(\"x\") }", "fun Hoisted", 1, 0x0D0D0003),
    ),
  )

  private fun compile(folder: String, anchors: Map<String, List<Anchor>>, sourceInformation: Boolean): RealComposeK2Compiler.Result {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "group-keys-$folder",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source(anchors)),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = if (sourceInformation) listOf("sourceInformation=true") else emptyList(),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    return app
  }

  private fun expected(): Map<String, List<String>> = mapOf(
    "demo/ScreenKt.Arms\$lambda\$0" to listOf("replace:${0x0A0A0001}", "replace:${0x0A0A0002}", "replace:${0x0A0A0003}", "replace:${0x0A0A0004}"),
    "demo/ScreenKt.Loops\$lambda\$0" to listOf("replace:${0x0B0B0001}", "replace:${0x0B0B0002}", "movable:${0x0B0B0003}"),
    "demo/ScreenKt.Lambdas\$lambda\$0" to listOf("lambda:${0x0C0C0001}"),
    "demo/ComposableSingletons\$ScreenKt.<clinit>" to listOf("lambda:${0x0C0C0002}", "lambda:${0x0D0D0001}"),
    "demo/ComposableSingletons\$ScreenKt.<hoisted body>" to listOf("replace:${0x0D0D0002}", "replace:${0x0D0D0003}"),
  )

  @Test
  fun `every anchored group start carries the anchor's key`() {
    for (sourceInformation in listOf(false, true)) {
      val app = compile("anchored-$sourceInformation", anchors, sourceInformation)
      // Equality over every keyed call the module emits: nothing anchored kept Compose's key, nothing else appeared.
      assertEquals("sourceInformation=$sourceInformation", expected(), groupKeys(app))
      assertTrue(
        "the coverage line: ${app.pluginLog}",
        app.pluginLog.any { "group keys: 12/12 rewritten in 4 composable(s), 0 unresolved, 0 withdrawn, 0 withdrawn for memo" in it },
      )
    }
  }

  @Test
  fun `without anchors every key is Compose's`() {
    val app = compile("bare", anchors.mapValues { emptyList() }, sourceInformation = false)
    val keys = groupKeys(app)
    assertEquals("the same calls", expected().mapValues { it.value.size }, keys.mapValues { it.value.size })
    val anchorKeys = expected().values.flatten().toSet()
    assertTrue("none of them is an anchor's: $keys", keys.values.flatten().none { it in anchorKeys })
    assertTrue(
      "the four empty annotations are examined and counted: ${app.pluginLog}",
      app.pluginLog.any { "group keys: 0/0 rewritten in 4 composable(s), 0 unresolved, 0 withdrawn, 0 withdrawn for memo" in it },
    )
  }

  @Test
  fun `an anchor that names nothing is counted and changes nothing`() {
    val missing = anchors + ("Lambdas" to anchors.getValue("Lambdas") + Anchor(KIND_ARM, "Box2 { Leaf(p) }", "fun Lambdas", 0, 0x0D0D0001))
    val app = compile("missing", missing, sourceInformation = false)
    assertEquals(expected(), groupKeys(app))
    assertTrue(
      "counted, with the element named: ${app.pluginLog}",
      app.pluginLog.any { "group keys: 12/13 rewritten in 4 composable(s), 1 unresolved, 0 withdrawn, 0 withdrawn for memo [Lambdas: kind=$KIND_ARM" in it },
    )
  }

  @Test
  fun `an anchor that names nothing withdraws the anchors whose element contains it`() {
    // A loop anchor on a call inside the second `if`: Compose opens no loop group there, so the model and Compose
    // disagree inside that arm, and its two anchors keep Compose's keys. The first `if` is untouched.
    val inside = anchors + ("Arms" to anchors.getValue("Arms") + Anchor(KIND_LOOP, "Leaf(p)", "if (on) { Leaf(p) }", 0, 0x0E0E0001))
    val app = compile("withdrawn", inside, sourceInformation = false)
    val keys = groupKeys(app)
    val arms = keys.getValue("demo/ScreenKt.Arms\$lambda\$0")
    assertEquals("the first if keeps its anchored keys", listOf("replace:${0x0A0A0001}", "replace:${0x0A0A0002}"), arms.take(2))
    assertTrue("the second if keeps Compose's: $arms", arms.drop(2).none { it in setOf("replace:${0x0A0A0003}", "replace:${0x0A0A0004}") })
    assertEquals("nothing else moved", expected() - "demo/ScreenKt.Arms\$lambda\$0", keys - "demo/ScreenKt.Arms\$lambda\$0")
    assertTrue(
      "counted: ${app.pluginLog}",
      app.pluginLog.any { "group keys: 10/13 rewritten in 4 composable(s), 1 unresolved, 2 withdrawn, 0 withdrawn for memo [Arms: kind=$KIND_LOOP" in it },
    )
  }

  @Test
  fun `a loop anchor on a loop Compose left ungrouped resolves nothing`() {
    // A loop group Compose leaves unrealized is two empty composites around the loop call, and a realized one opens and
    // closes together (Kotlin 2.4.0, sourceInformation on and off): an anchor on the unrealized one names no group,
    // whatever follows the loop in the arm.
    for (sourceInformation in listOf(false, true)) {
      val app = RealComposeK2Compiler.compile(
        workDir = tmp.newFolder("loop-in-arm-$sourceInformation"),
        moduleName = "group-keys-loop-in-arm-$sourceInformation",
        sources = RealComposeK2Compiler.hotswanRuntimeStub + (
          "Screen.kt" to source(
            mapOf(
              "Arm" to listOf(Anchor(KIND_LOOP, "items.forEach { Leaf(it) }", "fun Arm(", 0, 0x0F0F0001)),
              "Arm2" to listOf(Anchor(KIND_LOOP, "items.forEach { Leaf(it) }", "fun Arm2(", 0, 0x0F0F0002)),
            ),
            """
              package demo

              import androidx.compose.runtime.Composable
              import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

              @Composable fun Leaf(t: String) { }

              @HotSwanGroupKeys(@Arm@)
              @Composable fun Arm(on: Boolean, items: List<String>) {
                if (on) { items.forEach { Leaf(it) } }
              }

              // Statements after the loop that touch no slot: still no loop group.
              @HotSwanGroupKeys(@Arm2@)
              @Composable fun Arm2(on: Boolean, items: List<String>) {
                if (on) { items.forEach { Leaf(it) }; val (a, b) = Pair(1, 2) }
              }
            """.trimIndent(),
          )
          ),
        hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
        jvmTarget = "11",
        composePluginOptions = if (sourceInformation) listOf("sourceInformation=true") else emptyList(),
      )
      assertTrue("compile must succeed: ${app.messages}", app.exitOk)
      assertTrue(
        "sourceInformation=$sourceInformation, unresolved: ${app.pluginLog}",
        app.pluginLog.any { "group keys: 0/2 rewritten in 2 composable(s), 2 unresolved" in it },
      )
      assertTrue(
        "no group took either key",
        groupKeys(app).values.flatten().none { it.endsWith(":${0x0F0F0001}") || it.endsWith(":${0x0F0F0002}") },
      )
    }
  }

  @Test
  fun `a memo site the adapter cannot key keeps Compose's key on its arm and on nothing else`() {
    // A suspend function-typed param captured by a lambda argument: Compose keys it with a dirty-bit `||`, which the adapter
    // cannot turn into one `changed` per capture. The arm around it keeps Compose's key; the synthesized else, which holds
    // no such site, takes its anchor's.
    val text = """
      package demo

      import androidx.compose.runtime.Composable
      import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

      @Composable fun Sink2(onEvent: suspend () -> String) { }

      @HotSwanGroupKeys(@Declined@)
      @Composable fun Declined(load: suspend () -> ByteArray, on: Boolean) {
        if (on) { Sink2(onEvent = { load().decodeToString() }) }
      }
    """.trimIndent()
    val arm = "if (on) { Sink2(onEvent = { load().decodeToString() }) }"
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("memo-declined"),
      moduleName = "group-keys-memo-declined",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to source(
          mapOf(
            "Declined" to listOf(
              Anchor(KIND_ARM, arm, "fun Declined(", 0, 0x0E0E0101),
              Anchor(KIND_ARM, arm, "fun Declined(", 1, 0x0E0E0102),
            ),
          ),
          text,
        )
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true", "promoteFileLocalRefs=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    assertTrue(
      "the adapter declined the site and said so: ${app.pluginLog}",
      app.pluginLog.any { "memo declines: 1, 1 withdrew the shared key of their group" in it },
    )
    assertTrue(
      "counted: ${app.pluginLog}",
      app.pluginLog.any { "group keys: 1/2 rewritten in 1 composable(s), 0 unresolved, 0 withdrawn, 1 withdrawn for memo" in it },
    )
    val keys = groupKeys(app).values.flatten()
    assertTrue("the else took its anchor's key: $keys", "replace:${0x0E0E0102}" in keys)
    assertTrue("the arm kept Compose's: $keys", "replace:${0x0E0E0101}" !in keys)
  }

  @Test
  fun `an inline or a value function's anchors are dropped, not applied`() {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("inline"),
      moduleName = "group-keys-inline",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable
          import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

          @Composable fun Leaf(t: String) { }

          @HotSwanGroupKeys([1, 0, 0, 0, 7])
          @Composable inline fun InlineArms(on: Boolean) { if (on) { Leaf("i") } }

          @HotSwanGroupKeys([1, 0, 0, 0, 8])
          @Composable fun ValueArms(on: Boolean): Int { if (on) { Leaf("v") }; return 1 }

          @Composable fun Caller(on: Boolean) { InlineArms(on); ValueArms(on) }
        """.trimIndent()
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    assertTrue(
      "counted as skipped: ${app.pluginLog}",
      app.pluginLog.any {
        "group keys: 0/0 rewritten in 0 composable(s), 0 unresolved, 0 withdrawn, 0 withdrawn for memo, 1 inline skipped, " +
          "1 value skipped" in it
      },
    )
  }

  @Test
  fun `the annotation does not survive into the output`() {
    val app = compile("stripped", anchors, sourceInformation = false)
    val annotated = app.classesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.flatMap { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      c.methods.filter { m ->
        (m.visibleAnnotations.orEmpty() + m.invisibleAnnotations.orEmpty()).any { "HotSwanGroupKeys" in it.desc }
      }.map { "${c.name}.${it.name}" }
    }.toList()
    assertEquals(emptyList<String>(), annotated)
  }
}
