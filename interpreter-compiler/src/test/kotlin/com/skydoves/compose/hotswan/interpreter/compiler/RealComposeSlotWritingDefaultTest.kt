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
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode
import org.jetbrains.org.objectweb.asm.tree.FrameNode
import org.jetbrains.org.objectweb.asm.tree.IincInsnNode
import org.jetbrains.org.objectweb.asm.tree.IntInsnNode
import org.jetbrains.org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.jetbrains.org.objectweb.asm.tree.JumpInsnNode
import org.jetbrains.org.objectweb.asm.tree.LabelNode
import org.jetbrains.org.objectweb.asm.tree.LdcInsnNode
import org.jetbrains.org.objectweb.asm.tree.LineNumberNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.jetbrains.org.objectweb.asm.tree.TypeInsnNode
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The slot-writing default gate: a defaulted parameter whose default expression writes a Compose slot without
 * opening a `startDefaults()` group, pinned under the real Compose lowering ([RealComposeK2Compiler]).
 *
 * ### The hole this closes
 *
 * `ReloadableAdapterInjector`'s static-defaults lift relocates the lowered default-init `WHEN`s
 * (`if ($default and <bit> != 0) p = <default>`) out of the skip envelope and into the shell. That is
 * slot-faithful only because a static default-init is a pure `and`/param-store with no Compose group and no
 * slot. The `@Composable`-valued case (`vm = viewModel()`) is handled separately as
 * [AdapterSkipReasonCode.COMPOSABLE_DEFAULT_GROUP], detected by probing the body for `startDefaults`.
 *
 * That probe is a proxy for the real policy ("the default expression touches the composition"), and the proxy
 * has a hole: `remember { ... }` is an inline `@Composable`, so Compose lowers it to
 * `$composer.cache(false) { ... }` (`rememberedValue()` + `updateRememberedValue()`, a genuine slot read/write)
 * and emits no defaults group at all. On the real lowering (asserted below) the shape
 *
 * ```
 * @Composable fun Toggle(checked: Boolean, src: Src = remember { Src() })
 * ```
 *
 * would reach the static lift, which would move a slot-writing statement out of the `shouldExecute` execute
 * branch it was emitted inside. Common real shapes are `interactionSource: MutableInteractionSource =
 * remember { MutableInteractionSource() }` and `remember { FocusRequester() }`.
 *
 * ### Admission and decline
 *
 * With the admission on, the shape is adapted by a keep-in-place splice that leaves the slot writer where
 * Compose emitted it. With it off (`SLOTTED_DEFAULTS_ADMISSION_ENABLED` policy), the composable is declined
 * and left native, the same as `COMPOSABLE_DEFAULT_GROUP`. The decline costs the composable its instant path
 * only: it is recorded in the exclusions sidecar under a routable code, so the iOS pre-gate routes it to the
 * full warm-restart path and the edit still lands.
 *
 * ### Anti-over-decline
 *
 * A genuinely static default (`tag: String = "d"`) emits no composer traffic and must still be adapted,
 * otherwise this gate would quietly disable the whole `$default` lift.
 */
class RealComposeSlotWritingDefaultTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fileName = "Screen.kt"

  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember

    class Src

    object Sink { @JvmField var last: String = "" }

    @Composable fun Slot(content: @Composable () -> Unit) { content() }

    // The Toggle / SearchInput shape: a `remember`-valued TRAILING default.
    @Composable fun Toggle(checked: Boolean, src: Src = remember { Src() }) {
      Sink.last = "T" + checked + src
    }

    // The SearchInput*Preview shape, with the defaulted param LEADING.
    @Composable fun Focused(src: Src = remember { Src() }, text: String) {
      Sink.last = "F" + text + src
    }

    // The SAME defect reached without writing `remember` at all: Compose's lambda memoization gives a
    // plain lambda default its own slot, and opens NO defaults group for it.
    @Composable fun PlainLambda(checked: Boolean, onClick: () -> Unit = { Sink.last = "z" }) {
      onClick(); Sink.last = "P" + checked
    }

    // CONTROL: a purely static default — no composer traffic, must stay on the fast path.
    @Composable fun StaticOnly(checked: Boolean, tag: String = "d") {
      Sink.last = "S" + checked + tag
    }

    // CONTROL: a lambda default that is genuinely SLOTLESS (hoisted into ComposableSingletons). Same
    // syntactic category as `PlainLambda`, opposite verdict — the gate keys on the slot, not the syntax.
    @Composable fun HoistedContent(checked: Boolean, content: @Composable () -> Unit = { }) {
      Slot(content); Sink.last = "H" + checked
    }

    // CONTROL: no defaults at all.
    @Composable fun Plain(checked: Boolean) {
      Sink.last = "P" + checked
    }

    // BOUNDARY: a composable call nested in an INLINE lambda inside the default expression. Compose does
    // open a defaults group for this one, so it is the SIBLING gate's subject, not this one.
    @Composable fun Inlined(checked: Boolean, src: Src = run { remember { Src() } }) {
      Sink.last = "N" + checked + src
    }
  """

  /** Subjects whose default writes a slot with no defaults group; every one must decline here. */
  /** Mirrors `ReloadableAdapterInjector.SLOT_WRITING_ADMISSION_OVERRIDE_PROPERTY`, which is private. */
  private val SLOT_WRITING_ADMISSION_PROPERTY = "hotswan.test.slotWritingDefaultAdmission"

  private val declining = listOf("Toggle", "Focused", "PlainLambda")

  /** The subjects that must keep the adapter shell: the anti-over-decline control. */
  private val adapting = listOf("StaticOnly", "Plain", "HoistedContent")

  /**
   * The admission-off arm. The keep-in-place splice the grouped `startDefaults()` sibling uses also serves this
   * shape ([ReloadableAdapterInjector.ungroupedSlotWritingRegionOf]), so the decline is what happens when the
   * admission is forced off, as in `RealComposeSlottedDefaultsAdapterTest`. The decline must stay reachable and
   * byte-identical: it is still what a shape that does not isolate as a leading run gets.
   */
  @Test fun `with the admission OFF a remember-valued default declines and is byte-identical to native`() {
    forceSlotWritingAdmission(false)
    assertDecline(tag = "plain", composeOptions = emptyList())
  }

  @Test fun `ON — a remember-valued default is adapted, and its slot writer stays where Compose put it`() {
    forceSlotWritingAdmission(true)
    assertAdapts(tag = "plain", composeOptions = emptyList())
  }

  @Test fun `ON — the same holds under the source-information lowering`() {
    forceSlotWritingAdmission(true)
    assertAdapts(tag = "srcinfo", composeOptions = listOf("sourceInformation=true"))
  }

  @After fun clearAdmissionOverride() {
    System.clearProperty(SLOT_WRITING_ADMISSION_PROPERTY)
  }

  private fun forceSlotWritingAdmission(enabled: Boolean) {
    System.setProperty(SLOT_WRITING_ADMISSION_PROPERTY, if (enabled) "true" else "false")
  }

  /**
   * The ON arm. Adapting is the easy half; the assertion that matters is that the slot writer did not move.
   * `rememberedValue`/`updateRememberedValue` are emitted by Compose inside the `shouldExecute` execute branch,
   * and the static lift would relocate them out of it. So this checks the strongest form available without
   * running a composition: every instruction before the splice must be identical to the hotswan-free lowering
   * of the same source, the assertion the grouped sibling makes about its kept region.
   */
  private fun assertAdapts(tag: String, composeOptions: List<String>) {
    val adapted = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotdefault-adapt-$tag"),
      moduleName = "slotdefaultadapt$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("adapted compile must succeed: ${adapted.errors}", adapted.exitOk)
    val plain = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotdefault-adapt-off-$tag"),
      moduleName = "slotdefaultadaptoff$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = emptyList(),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("control compile must succeed: ${plain.errors}", plain.exitOk)
    val aClass = requireNotNull(adapted.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in adapted output" }
    val bClass = requireNotNull(plain.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in control output" }

    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val reasons = exclusionReasonsIn(exclusions)

    for (subject in declining) {
      assertTrue(
        "`demo.$subject` must now be ADAPTED — the keep-in-place splice serves this shape. Plugin log:\n" +
          adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
      assertFalse(
        "`demo.$subject` must no longer be declined under SLOT_WRITING_DEFAULT:\n$exclusions",
        reasons["demo.$subject"] == "SLOT_WRITING_DEFAULT",
      )

      val calls = callsOf(composableMethodOf(aClass, subject))
      val blockForAt = calls.indexOfFirst { it.endsWith(".blockFor") }
      assertTrue("`$subject` must carry the adapter shell; calls = $calls", blockForAt >= 0)
      val rememberedAt = calls.indexOfFirst { it.endsWith(".rememberedValue") }
      val updatedAt = calls.indexOfFirst { it.endsWith(".updateRememberedValue") }
      assertTrue(
        "`$subject`: the slot READ must stay AHEAD of the splice — a `rememberedValue` after `blockFor` " +
          "would mean the default-init was relocated, which is what the decline existed to stop; calls = $calls",
        rememberedAt in 0 until blockForAt,
      )
      assertTrue(
        "`$subject`: the slot WRITE must stay ahead of the splice too; calls = $calls",
        updatedAt in 0 until blockForAt,
      )
      assertTrue(
        "`$subject` must keep its native skip envelope; calls = $calls",
        calls.any { it.endsWith(".skipToGroupEnd") },
      )

      // The strong form: everything before the splice is the hotswan-free lowering, instruction for instruction.
      // This is what "keep the prefix byte-intact in place" means.
      val a = rendered(composableMethodOf(aClass, subject))
      val b = rendered(composableMethodOf(bClass, subject))
      // The splice point is the first hotswan instruction, not `blockFor`: the shell emits its own setup (the
      // `HotSwanBlocks` field read and the key/args it pushes) between the kept prefix and the call. Comparing up
      // to `blockFor` would compare the shell's instructions against the control's user body and fail for a
      // correct splice.
      val spliceAt = a.indexOfFirst { it.contains("HotSwanBlocks") || it.contains("blockFor") }
      assertTrue("`$subject`: no splice point found in the adapted stream", spliceAt > 0)
      assertEquals(
        "`$subject`: every instruction BEFORE the splice must be identical to the hotswan-free lowering — " +
          "the kept prefix is kept IN PLACE, not rebuilt (label-normalized).",
        b.take(spliceAt).joinToString("\n"),
        a.take(spliceAt).joinToString("\n"),
      )
    }

    // Unchanged by this admission: the shapes that never declined for slot-writing.
    for (subject in adapting) {
      assertTrue(
        "`demo.$subject` must still be adapted. Plugin log:\n" + adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
    }
  }

  /**
   * The same contract under the source-information lowering real debug builds emit: there the inline `remember`
   * also drags `sourceInformationMarkerStart($composer, ...)` into the default-init, so the shape differs and the
   * gate must not become mode-dependent.
   */
  @Test fun `with the admission OFF the decline holds under the source-information lowering`() {
    forceSlotWritingAdmission(false)
    assertDecline(tag = "srcinfo", composeOptions = listOf("sourceInformation=true"))
  }

  private fun assertDecline(tag: String, composeOptions: List<String>) {
    val adapted = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotdefault-on-$tag"),
      moduleName = "slotdefaulton$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("adapted compile must succeed: ${adapted.errors}", adapted.exitOk)
    val plain = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("slotdefault-off-$tag"),
      moduleName = "slotdefaultoff$tag",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (fileName to fixture),
      hotswanPluginOptions = emptyList(),
      jvmTarget = "11",
      composePluginOptions = composeOptions,
    )
    assertTrue("control compile must succeed: ${plain.errors}", plain.exitOk)

    val aClass = requireNotNull(adapted.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in adapted output" }
    val bClass = requireNotNull(plain.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt in control output" }

    // ── (0) Anti-vacuity on the premise. This shape escapes the `startDefaults` probe, so check on the real
    //     control lowering that (a) there is no defaults group and (b) the default-init really does read and
    //     write a Compose slot. If Compose ever starts wrapping inline composable defaults in a group, this
    //     assertion fails and the gate is redundant, not wrong.
    for (subject in declining) {
      val native = callsOf(composableMethodOf(bClass, subject))
      assertFalse(
        "PREMISE: `$subject`'s native lowering must have NO `startDefaults` group (that is the only reason " +
          "it is not already caught by COMPOSABLE_DEFAULT_GROUP); calls = $native",
        native.any { it.endsWith(".startDefaults") },
      )
      assertTrue(
        "PREMISE: `$subject`'s `remember`-valued default must write a Compose slot " +
          "(`rememberedValue`/`updateRememberedValue`); calls = $native",
        native.any { it.endsWith(".rememberedValue") } && native.any { it.endsWith(".updateRememberedValue") },
      )
    }

    // ── (1) Decline, under the routable code, so the sidecar sends it to the warm-restart path.
    val exclusions = File(adapted.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    val reasons = exclusionReasonsIn(exclusions)
    for (subject in declining) {
      assertFalse(
        "`demo.$subject` has a `remember`-valued default that WRITES A SLOT; the static-defaults LIFT " +
          "relocates that statement out of the skip envelope, which its own correctness argument (\"NO " +
          "Compose group, NO slot\") forbids — it must be left native. Plugin log was:\n" +
          adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
      assertEquals(
        "`demo.$subject` must be recorded in the exclusion census under SLOT_WRITING_DEFAULT — a decline " +
          "the sidecar does not name is a silent one:\n$exclusions",
        "SLOT_WRITING_DEFAULT",
        reasons["demo.$subject"],
      )
    }

    // ── (2) "Left native" in its strongest form: the whole instruction stream equals the hotswan-free lowering
    //     of the same source. Not one instruction added, moved or dropped.
    for (subject in declining) {
      val a = rendered(composableMethodOf(aClass, subject))
      val b = rendered(composableMethodOf(bClass, subject))
      assertEquals(
        "`$subject`: with the slot-writing-default decline, the hotswan-compiled method must be IDENTICAL " +
          "to the hotswan-free Compose lowering (label-normalized).",
        b.joinToString("\n"),
        a.joinToString("\n"),
      )
      val calls = callsOf(composableMethodOf(aClass, subject))
      assertTrue(
        "`$subject` must carry NO adapter shell (no blockFor / recordComposition); calls = $calls",
        calls.none { it.endsWith(".blockFor") || it.endsWith(".recordComposition") },
      )
      assertTrue(
        "`$subject` must keep its native skip envelope (the decline left the body alone); calls = $calls",
        calls.any { it.endsWith(".skipToGroupEnd") },
      )
    }

    // ── (3) Anti-over-decline. A default with no composer traffic is still lifted, and a composable with no
    //     defaults is untouched by this gate.
    for (subject in adapting) {
      assertTrue(
        "`demo.$subject` has no slot-writing default, so it must KEEP the adapter shell — the new gate " +
          "must not over-decline. Plugin log was:\n" + adapted.pluginLog.joinToString("\n"),
        adapted.pluginLog.any { "generated reloadable adapter for `demo.$subject`" in it },
      )
      val calls = callsOf(composableMethodOf(aClass, subject))
      assertTrue("`$subject` must carry the adapter shell; calls = $calls", calls.any { it.endsWith(".blockFor") })
    }
    // ...and specifically the static default is still resolved by a lifted init inside the shell, which makes the
    // decline above surgical rather than a blanket `$default` bail.
    val staticCalls = callsOf(composableMethodOf(aClass, "StaticOnly"))
    assertTrue(
      "`StaticOnly`'s shell must still invoke the baseline through ComposableLambda; calls = $staticCalls",
      staticCalls.any { it == "androidx/compose/runtime/internal/ComposableLambda.invoke" },
    )
  }

  /** `fqName` to `reason` for every record in an `op-stream-adapter-exclusions.json` payload. */
  private fun exclusionReasonsIn(json: String): Map<String, String> =
    Regex("\"fqName\": \"([^\"]+)\",\\s*\\n\\s*\"reason\": \"([^\"]+)\"")
      .findAll(json).associate { it.groupValues[1] to it.groupValues[2] }

  /** The one non-synthetic Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(classBytes: ByteArray, name: String): MethodNode {
    val node = ClassNode()
    ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return node.methods.single { it.name == name && "Landroidx/compose/runtime/Composer;" in it.desc }
  }

  /** `owner.name` for every call [m] makes, in instruction order. */
  private fun callsOf(m: MethodNode): List<String> =
    m.instructions.filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }

  /**
   * The method's whole instruction stream, one instruction per line, labels alpha-renamed in order of first
   * appearance (the only sound equality when absolute label numbering differs between two compiles). Debug info
   * is skipped at read time ([composableMethodOf]).
   */
  private fun rendered(m: MethodNode): List<String> {
    val labels = HashMap<LabelNode, String>()
    fun labelId(l: LabelNode): String = labels.getOrPut(l) { "L${labels.size}" }
    return m.instructions.mapNotNull { insn: AbstractInsnNode ->
      when (insn) {
        is LabelNode -> "label ${labelId(insn)}"
        is LineNumberNode, is FrameNode -> null
        is JumpInsnNode -> "jump ${insn.opcode} ${labelId(insn.label)}"
        is MethodInsnNode -> "call ${insn.opcode} ${insn.owner}.${insn.name}${insn.desc}"
        is InvokeDynamicInsnNode -> "indy ${insn.name}${insn.desc} bsm=${insn.bsm}"
        is FieldInsnNode -> "field ${insn.opcode} ${insn.owner}.${insn.name}:${insn.desc}"
        is VarInsnNode -> "var ${insn.opcode} ${insn.`var`}"
        is IntInsnNode -> "int ${insn.opcode} ${insn.operand}"
        is IincInsnNode -> "iinc ${insn.`var`} ${insn.incr}"
        is LdcInsnNode -> "ldc ${insn.cst}"
        is TypeInsnNode -> "type ${insn.opcode} ${insn.desc}"
        else -> "insn ${insn.opcode}"
      }
    }
  }
}
