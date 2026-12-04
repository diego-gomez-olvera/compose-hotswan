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

import com.skydoves.compose.hotswan.interpreter.compiler.GroupKeyStabilizer.Companion.KIND_CALL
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The compiled half of a call group.** A value composable and a non-restartable one write into their caller's
 * group; the producer runs each such call in a movable group named by the call and anchors it (kind 7), and this
 * pass opens the same group around the same call in the lowered body, so a line added above the call moves no
 * compiled slot run (a shifted slot run crashes the reload). Real Compose plugin, anchors written by hand; what is
 * pinned is the bytecode: the group opens right before the call, under the anchor's key and object key, and closes
 * right after it, and an anchor this pass cannot apply leaves its function out of the instant route rather than
 * opening the group on one body only.
 */
class CallGroupStabilizerTest {

  @get:Rule val tmp = TemporaryFolder()

  private val template = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.NonRestartableComposable
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.reload.HotSwanGroupKeys

    @Composable fun Leaf(t: String) { }
    @Composable fun rememberLabel(): String = remember { "x" }
    @Composable fun pick(s: String): String = s
    @NonRestartableComposable @Composable fun Effect(k: Int) { remember(k) { k } }

    @HotSwanGroupKeys(@Value@)
    @Composable fun Value(p: String) {
      val a = rememberLabel()
      Leaf(a)
    }

    @HotSwanGroupKeys(@UnitCall@)
    @Composable fun UnitCall(p: String) {
      Effect(1)
      Leaf(p)
    }

    @HotSwanGroupKeys(@ForEachCall@)
    @Composable fun ForEachCall(items: List<String>) {
      items.forEach { val x = rememberLabel(); Leaf(x) }
    }

    @HotSwanGroupKeys(@Arm@)
    @Composable fun Arm(on: Boolean) {
      if (on) Effect(2)
      Leaf("arm")
    }

    @Composable inline fun InlineBox(content: @Composable () -> Unit) { Leaf("box"); content() }

    @HotSwanGroupKeys(@InlineCall@)
    @Composable fun InlineCall(p: String) {
      InlineBox { Leaf(p) }
    }

    @HotSwanGroupKeys(@Missing@)
    @Composable fun Missing(p: String) {
      Leaf(p)
    }

    @HotSwanGroupKeys(@Early@)
    @Composable fun Early(p: String?) {
      Leaf(pick(p ?: return))
    }
  """.trimIndent()

  private class Anchor(val element: String, val objectKey: Int, val key: Int)

  private val anchors = mapOf(
    "Value" to listOf(Anchor("rememberLabel()", VALUE_OBJECT, VALUE)),
    "UnitCall" to listOf(Anchor("Effect(1)", UNIT_OBJECT, UNIT)),
    // In an inline, non-composable lambda: the call runs on the composer of the function around it.
    "ForEachCall" to listOf(Anchor("rememberLabel()", FOREACH_OBJECT, FOREACH)),
    // A braceless arm: Compose opens the arm's own group with a composer call it may place at the same offsets.
    "Arm" to listOf(Anchor("Effect(2)", ARM_OBJECT, ARM)),
    // An inline callee: with source information on, Compose marks the inlined body at the call's offsets.
    "InlineCall" to listOf(Anchor("InlineBox { Leaf(p) }", INLINE_OBJECT, INLINE)),
    // Offsets that hold no call: the anchor names nothing this pass can open a group around.
    "Missing" to listOf(Anchor("p: String", MISSING_OBJECT, MISSING)),
    // A call control can leave from the middle of (`return` in an argument): a group around it would stay open.
    "Early" to listOf(Anchor("pick(p ?: return)", EARLY_OBJECT, EARLY)),
  )

  /** A fixed-width array literal, so the offsets computed on the text stay true once the keys are written in. */
  private fun literal(values: List<Int>): String = values.joinToString(", ", "[", "]") { it.toString().padEnd(11) }

  private fun source(): String {
    fun fill(text: String, values: (String) -> List<Int>): String =
      anchors.keys.fold(text) { t, fn -> t.replace("@$fn@", literal(values(fn))) }
    val sized = fill(template) { fn -> List(anchors.getValue(fn).size * 5) { 0 } }
    return fill(template) { fn ->
      anchors.getValue(fn).flatMap { a ->
        val start = sized.indexOf(a.element, sized.indexOf("fun $fn("))
        check(start >= 0) { "no ${a.element}" }
        listOf(KIND_CALL, start, start + a.element.length, a.objectKey, a.key)
      }
    }
  }

  private fun compile(folder: String, sourceInformation: Boolean): RealComposeK2Compiler.Result {
    val app = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(folder),
      moduleName = "call-group-$folder",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to source()),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = if (sourceInformation) listOf("sourceInformation=true") else emptyList(),
    )
    assertTrue("compile must succeed: ${app.messages}", app.exitOk)
    return app
  }

  /** The int constant that produced argument [arg] (receiver excluded) of [call], through an `Integer.valueOf` box. */
  private fun constArg(m: MethodNode, frames: Array<Frame<SourceValue>?>, call: MethodInsnNode, arg: Int): Int? {
    val argCount = Type.getArgumentTypes(call.desc).size
    val frame = frames[m.instructions.indexOf(call)] ?: return null
    var producer = frame.getStack(frame.stackSize - argCount + arg).insns.singleOrNull() ?: return null
    if (producer is MethodInsnNode && producer.name == "valueOf" && producer.owner == "java/lang/Integer") {
      val boxed = frames[m.instructions.indexOf(producer)] ?: return null
      producer = boxed.getStack(boxed.stackSize - 1).insns.singleOrNull() ?: return null
    }
    return when {
      producer is LdcInsnNode && producer.cst is Int -> producer.cst as Int
      producer is IntInsnNode && (producer.opcode == Opcodes.BIPUSH || producer.opcode == Opcodes.SIPUSH) -> producer.operand
      producer is InsnNode && producer.opcode in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> producer.opcode - Opcodes.ICONST_0
      else -> null
    }
  }

  /** Per method calling `Leaf`, its movable-group, `rememberLabel`, `Effect` and `Leaf` calls in bytecode order. */
  private fun calls(app: RealComposeK2Compiler.Result): Map<String, List<String>> {
    val out = LinkedHashMap<String, List<String>>()
    app.classesDir.walkTopDown().filter { it.isFile && it.name == "ScreenKt.class" }.forEach { f ->
      val c = ClassNode().also { ClassReader(f.readBytes()).accept(it, 0) }
      for (m in c.methods) {
        val relevant = m.instructions.filterIsInstance<MethodInsnNode>()
          .filter {
            it.name in setOf(
              "Leaf", "rememberLabel", "Effect", "pick", "startMovableGroup", "endMovableGroup", "startReplaceGroup", "endReplaceGroup",
            )
          }
        if (relevant.none { it.name == "Leaf" }) continue
        val frames = Analyzer(SourceInterpreter()).analyze(c.name, m)
        out[m.name] = relevant.map { call ->
          if (call.name == "startMovableGroup") {
            "start:${constArg(m, frames, call, 0)}/${constArg(m, frames, call, 1)}"
          } else {
            call.name
          }
        }
      }
    }
    return out
  }

  private fun Map<String, List<String>>.withGroup(key: Int, objectKey: Int): List<String> =
    entries.single { (_, c) -> "start:$key/$objectKey" in c }.value

  @Test
  fun `a value call runs inside its group, and the group closes before the next statement`() {
    for (sourceInformation in listOf(false, true)) {
      val byMethod = calls(compile("value-$sourceInformation", sourceInformation))
      assertEquals(
        "sourceInformation=$sourceInformation: $byMethod",
        listOf("start:$VALUE/$VALUE_OBJECT", "rememberLabel", "endMovableGroup", "Leaf"),
        byMethod.withGroup(VALUE, VALUE_OBJECT),
      )
    }
  }

  @Test
  fun `a non-restartable unit call runs inside its group`() {
    val byMethod = calls(compile("unit", sourceInformation = false))
    assertEquals(
      "$byMethod",
      listOf("start:$UNIT/$UNIT_OBJECT", "Effect", "endMovableGroup", "Leaf"),
      byMethod.withGroup(UNIT, UNIT_OBJECT),
    )
  }

  /**
   * Compose opens a braceless arm's group with its own `startReplaceGroup`, placed at the call's offsets; a naively
   * placed movable group would go around that group start (`start:K, startReplaceGroup, endMovableGroup, Effect, …`).
   */
  @Test
  fun `a braceless arm's call runs in its group inside the arm's group`() {
    for (sourceInformation in listOf(false, true)) {
      val byMethod = calls(compile("arm-$sourceInformation", sourceInformation))
      assertEquals(
        "sourceInformation=$sourceInformation: $byMethod",
        listOf("startReplaceGroup", "start:$ARM/$ARM_OBJECT", "Effect", "endMovableGroup", "endReplaceGroup"),
        byMethod.withGroup(ARM, ARM_OBJECT).take(5),
      )
    }
  }

  @Test
  fun `an inline callee's whole inlined body runs in its group, source information on`() {
    val byMethod = calls(compile("inline", sourceInformation = true))
    assertEquals(
      "$byMethod",
      listOf("start:$INLINE/$INLINE_OBJECT", "Leaf", "Leaf", "endMovableGroup"),
      byMethod.withGroup(INLINE, INLINE_OBJECT).filter { it != "startReplaceGroup" && it != "endReplaceGroup" },
    )
  }

  @Test
  fun `a call in an inline lambda runs inside its group, on the composer of the function around it`() {
    val app = compile("foreach", sourceInformation = false)
    val byMethod = calls(app)
    assertEquals(
      "$byMethod",
      listOf("start:$FOREACH/$FOREACH_OBJECT", "rememberLabel", "endMovableGroup", "Leaf"),
      byMethod.withGroup(FOREACH, FOREACH_OBJECT),
    )
    val subjects = File(app.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH).readText()
    assertTrue("still on the instant route: $subjects", "demo.ForEachCall" in subjects)
  }

  @Test
  fun `an anchor this pass cannot apply opens nothing and takes its function off the instant route`() {
    val app = compile("declined", sourceInformation = false)
    val byMethod = calls(app)
    for (key in listOf(MISSING, EARLY)) {
      assertTrue("no method opens $key: $byMethod", byMethod.values.none { c -> c.any { it.startsWith("start:$key/") } })
    }
    assertTrue(
      "the coverage line counts every one, and names the two left to the compiled reload: ${app.pluginLog}",
      app.pluginLog.any {
        "call groups: 5/7 opened (0 unshared), 2 declined, 2 composable(s) left to the compiled reload" in it &&
          "Missing: unresolved at" in it && "Early: a call control can leave early at" in it
      },
    )
    val subjects = File(app.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH).readText()
    assertTrue(
      "the applied ones stay instant: $subjects",
      "demo.Value" in subjects && "demo.UnitCall" in subjects && "demo.ForEachCall" in subjects,
    )
    assertFalse("the declined ones leave the instant route: $subjects", "demo.Missing" in subjects || "demo.Early" in subjects)
  }

  private companion object {
    const val VALUE = 0x0F0F0001
    const val VALUE_OBJECT = 0x0F0F0101
    const val UNIT = 0x0F0F0002
    const val UNIT_OBJECT = 0x0F0F0102
    const val MISSING = 0x0F0F0003
    const val MISSING_OBJECT = 0x0F0F0103
    const val EARLY = 0x0F0F0004
    const val EARLY_OBJECT = 0x0F0F0104
    const val FOREACH = 0x0F0F0005
    const val FOREACH_OBJECT = 0x0F0F0105
    const val ARM = 0x0F0F0006
    const val ARM_OBJECT = 0x0F0F0106
    const val INLINE = 0x0F0F0007
    const val INLINE_OBJECT = 0x0F0F0107
  }
}
