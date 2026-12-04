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

import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A value composable with a `$default` synthetic.
 *
 * The value prologue is spliced at statement 0, so splicing it naively would make
 * `consultValue(FUN_KEY, arrayOf(p1..pN), $composer)` pack the ABI placeholders rather than the values the
 * `$default`-guarded inits are about to write. Static defaults emit no composer traffic, so the prologue can
 * sit after them instead.
 *
 * The load-bearing assertion matches the ungrouped slot-writing shape: every instruction of the kept
 * default-init prefix equals the hotswan-free lowering, which shows the prefix was kept in place and the
 * consult sits after it.
 */
class RealComposeValueDefaultPrologueTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fileName = "Values.kt"

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    class Src

    object Sink { @JvmField var last: String = "" }

    // THE SUBJECT: a value composable whose default is purely static (no composer traffic).
    @Composable fun rememberFlag(initial: Boolean = false): Boolean {
      Sink.last = "F" + initial
      return initial
    }

    // Two defaults, both static, to prove the prefix rule is a RUN and not a single statement.
    @Composable fun rememberPair(a: Int = 1, b: String = "x"): String {
      Sink.last = "P" + a + b
      return a.toString() + b
    }

    // TICK C: a default that TOUCHES THE COMPOSER. `remember { … }` is an inline @Composable, so this
    // default reads and writes a Compose slot. Nothing relocates it — the prologue is spliced AFTER the
    // prefix — so the slot writer stays exactly where Compose emitted it.
    @Composable fun rememberBoxed(src: Src = remember { Src() }): String {
      Sink.last = "B" + src
      return src.toString()
    }

    // CONTROL: a value composable with NO default at all. It is adapted today and must stay adapted.
    @Composable fun rememberPlain(seed: Int): Int {
      Sink.last = "N" + seed
      return seed + 1
    }
  """.trimIndent()

  /**
   * The value path logs `generated VALUE-prologue adapter for ...`, not the Unit path's
   * `generated reloadable adapter for ...`. The control assertion below catches a mismatch, which is why a test
   * that asserts a change also asserts something that must not change.
   */
  private fun adapted(log: List<String>, subject: String): Boolean =
    log.any { "adapter for `demo.$subject`" in it }

  private val defaulted = listOf("rememberFlag", "rememberPair", "rememberBoxed")
  private val control = "rememberPlain"

  @Test fun `a value composable with a default is adapted, and its defaults stay ahead of the splice`() {
    val adapted = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("valuedefault-on"),
      moduleName = "valuedefaulton",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
    )
    assertTrue("adapted compile must succeed: ${adapted.errors}", adapted.exitOk)
    val plain = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("valuedefault-off"),
      moduleName = "valuedefaultoff",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = emptyList(),
      jvmTarget = "11",
    )
    assertTrue("control compile must succeed: ${plain.errors}", plain.exitOk)

    val aClass = requireNotNull(adapted.bytesOf("demo/ValuesKt")) { "no demo/ValuesKt in adapted output" }
    val bClass = requireNotNull(plain.bytesOf("demo/ValuesKt")) { "no demo/ValuesKt in control output" }

    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""

    // ── Control first: if this is not adapted, the fixture, not the change, is what is broken.
    assertTrue(
      "`demo.$control` has no default and must be adapted — otherwise this fixture proves nothing. " +
        "Plugin log:\n" + adapted.pluginLog.joinToString("\n"),
      adapted(adapted.pluginLog, control),
    )

    for (subject in defaulted) {
      assertTrue(
        "`demo.$subject` is a VALUE composable whose defaults are a leading run, so the prologue can sit " +
          "after them and read what they resolved — it must be ADAPTED. " +
          "Plugin log:\n" + adapted.pluginLog.joinToString("\n"),
        adapted(adapted.pluginLog, subject),
      )
      assertFalse(
        "`demo.$subject` must no longer be declined as NON_UNIT_RETURN:\n$exclusions",
        exclusions.contains("\"demo.$subject\"") && exclusions.contains("NON_UNIT_RETURN"),
      )

      // Everything in the kept prefix is the hotswan-free lowering, instruction for instruction: "the defaults
      // resolved first, and the consult reads what they wrote" at the bytecode level.
      // The value path's shape is not the Unit path's. The group open and the gate arming are inserted at
      // statements 0/1, i.e. before the `$default` prefix, so the adapted stream differs from the control at
      // instruction 0 and a `take(spliceAt)` comparison is meaningless here. The property that matters is the
      // order:
      //
      //     [ startReplaceGroup, recordComposition, <$default prefix>, consultValue, ...body ]
      //
      // so the assertion is that the slice between the gate arming and the consult is exactly the control's
      // leading instructions: the prefix kept intact, and nothing else inserted into it.
      val a = rendered(composableMethodOf(aClass, subject))
      val b = rendered(composableMethodOf(bClass, subject))
      val recordAt = a.indexOfFirst { it.contains("recordComposition") }
      val consultAt = a.indexOfFirst { it.contains("consultValue") }
      assertTrue("`$subject`: no recordComposition in the adapted stream", recordAt >= 0)
      assertTrue(
        "`$subject`: the consult must come AFTER the gate is armed — recordAt=$recordAt consultAt=$consultAt",
        consultAt > recordAt,
      )
      // The boundary is where the consult's arguments start being pushed, not the `consultValue` call itself: a
      // JVM call comes after its operands, so slicing at the call swallows the whole shell
      // (`field HotSwanBlocks.INSTANCE`, the funKey `ldc`, the args array, `Boolean.valueOf`, ...).
      val consultStart = a.drop(recordAt + 1).indexOfFirst { it.contains("HotSwanBlocks") } + recordAt + 1
      assertTrue("`$subject`: no consult shell found after the arming", consultStart > recordAt)
      val kept = a.subList(recordAt + 1, consultStart)
      assertTrue(
        "`$subject`: the `\$default` prefix must be non-empty between the arming and the consult — if it " +
          "is empty the consult is still packing the ABI placeholders, which is the whole defect",
        kept.isNotEmpty(),
      )
      // Align on the first real instruction: the adapter legitimately shifts the method's opening LABEL (the
      // control opens `label L0` and the adapted body has that label sitting at the arming). A label position is
      // not a semantic difference; every instruction after it must still match exactly.
      fun body(xs: List<String>) = xs.dropWhile { it.startsWith("label ") }
      val keptBody = body(kept)
      // A `remember`-valued default writes a Compose slot, and it must do so inside the kept slice, i.e. still
      // ahead of the consult, in the order Compose emitted it. If it ever moved after the splice the adapter would
      // be writing a slot the baseline did not (the SLOT_WRITING_DEFAULT failure class).
      if (subject == "rememberBoxed") {
        assertTrue(
          "`$subject`: the `remember` default's slot READ must sit in the kept prefix, ahead of the " +
            "consult; kept = $keptBody",
          keptBody.any { it.contains("rememberedValue") },
        )
        assertTrue(
          "`$subject`: …and its slot WRITE likewise; kept = $keptBody",
          keptBody.any { it.contains("updateRememberedValue") },
        )
      }
      assertEquals(
        "`$subject`: the statements between the gate arming and the consult must be the hotswan-free " +
          "lowering's own leading instructions — the `\$default` prefix kept intact, nothing spliced into it.",
        body(b).take(keptBody.size).joinToString("\n"),
        keptBody.joinToString("\n"),
      )
    }
  }

  /** The one non-synthetic Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(classBytes: ByteArray, name: String): MethodNode {
    val node = ClassNode()
    org.jetbrains.org.objectweb.asm.ClassReader(classBytes).accept(node, 0)
    return node.methods.first { it.name == name && it.desc.contains("Composer") }
  }

  /** Label-normalized instruction stream, so two lowerings can be compared for identity. */
  private fun rendered(m: MethodNode): List<String> {
    val labels = HashMap<Any, String>()
    fun labelName(l: Any) = labels.getOrPut(l) { "L${labels.size}" }
    return m.instructions.toArray().mapNotNull { insn ->
      when (insn) {
        is org.jetbrains.org.objectweb.asm.tree.LineNumberNode -> null
        is org.jetbrains.org.objectweb.asm.tree.FrameNode -> null
        is org.jetbrains.org.objectweb.asm.tree.LabelNode -> "label " + labelName(insn)
        is org.jetbrains.org.objectweb.asm.tree.MethodInsnNode ->
          "call ${insn.opcode} ${insn.owner}.${insn.name}${insn.desc}"
        is org.jetbrains.org.objectweb.asm.tree.FieldInsnNode ->
          "field ${insn.opcode} ${insn.owner}.${insn.name}:${insn.desc}"
        is org.jetbrains.org.objectweb.asm.tree.LdcInsnNode -> "ldc ${insn.cst}"
        is org.jetbrains.org.objectweb.asm.tree.VarInsnNode -> "var ${insn.opcode} ${insn.`var`}"
        is org.jetbrains.org.objectweb.asm.tree.JumpInsnNode -> "jump ${insn.opcode} ${labelName(insn.label)}"
        is org.jetbrains.org.objectweb.asm.tree.IntInsnNode -> "int ${insn.opcode} ${insn.operand}"
        is org.jetbrains.org.objectweb.asm.tree.TypeInsnNode -> "type ${insn.opcode} ${insn.desc}"
        else -> "insn ${insn.opcode}"
      }
    }
  }
}
