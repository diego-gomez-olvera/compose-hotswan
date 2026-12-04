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
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.jetbrains.org.objectweb.asm.tree.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The value-composable admission (`ReloadableAdapterInjector.VALUE_PROLOGUE_ADMISSION_ENABLED`) and the structural
 * reason it is safe: a value composable gets its own funKey-keyed group.
 *
 * A value-returning `@Composable fun f(...): T` is adapted by the `consultValue` prologue shape and published in
 * `op-stream-adapter-subjects.json`, i.e. advertised to the iOS fast-path gate as socket-reloadable. Such a push is
 * only safe if the runtime slot gate can scope to it:
 *
 *  - `SlotKeyDiffer.captureForKey(handle, key)` collects every group whose `key == funKey`. The Unit shell
 *    manufactures exactly such a group (`composableLambda(c, FUN_KEY, ...)` to `ComposableLambdaImpl(FUN_KEY)` to
 *    `startRestartGroup(FUN_KEY)`).
 *  - A value composable is not restartable and the real Compose lowering emits it with no group of its own: its
 *    `remember` writes `rememberedValue()`/`updateRememberedValue()` straight into the caller's group. Without a
 *    group carrying its funKey the capture is empty, `install` stores no baseline, `pendingGates` is never armed,
 *    and `finishReloadGate` returns a `no-pending-mark` ACCEPT.
 *
 * `ReloadableAdapterInjector.tryTransformValue` therefore brackets an admitted value body in
 * `startReplaceGroup(FUN_KEY)` ... `endReplaceGroup()` (closed on every exit; see
 * `RealComposeValueGroupBracketTest` / `RealComposeValueGroupCompositionTest`) and records the composition inside
 * it. The first test pins the admission on the artifact (adapted, published, both splice halves present, and the
 * forced-off arm identical to a hotswan-free compile); the second reads a live slot table and pins that the value
 * subject's funKey is a group key and that its `remember` slot sits inside its own group rather than the caller's
 * own-slot run, which is what makes the gate's prefix rule ([CompositionShape.ownSlotsAlignWith], "unread baseline
 * slots sit untouched at the tail") sound for this shape.
 */
class RealComposeValueSubjectGateTest {

  @get:Rule val tmp = TemporaryFolder()

  /** `HotSwanBlocks`, whose calls are the only proof a body carries a HotSwan adapter of any shape. */
  private val hotSwanBlocks = "com/skydoves/compose/hotswan/reload/HotSwanBlocks"

  /** The source-signature contracts, written by hand so the test cannot agree with a wrong derivation. */
  private val valueContract = "demo.valueSubject(kotlin.Int)"
  private val unitContract = "demo.UnitSubject(kotlin.Int)"

  private val fixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.currentComposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.tooling.CompositionData
    import androidx.compose.runtime.tooling.CompositionGroup
    import kotlin.coroutines.EmptyCoroutineContext

    object Sink { @JvmField var last: String = "" }

    // The VALUE subject — not restartable, so Compose gives it no group and its `remember` slot is written
    // into whatever group is open at the call site, i.e. the CALLER's.
    @Composable fun valueSubject(seed: Int): MutableState<Int> {
      val s = remember { mutableStateOf(seed) }
      return s
    }

    // The UNIT subject — the established shell shape, and this file's positive control: its funKey becomes a real
    // restart-group key, which is the only reason the runtime's slot gate can be scoped to it.
    @Composable fun UnitSubject(seed: Int) {
      val s = valueSubject(seed)
      Sink.last = "u" + s.value
    }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    // A headless REAL-Compose composition, in the FIXTURE because only the fixture compiles against the real
    // `androidx.compose.runtime`; the test drives it reflectively through the child class loader.
    object ShapeHarness {
      @JvmField var data: CompositionData? = null

      /** One `"<groupKey>|<ownSlotType>,<ownSlotType>…"` line per group, in composition order. */
      @JvmField val groupDump: ArrayList<String> = ArrayList()

      private var composition: ControlledComposition? = null

      fun run() {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        // The handle is captured INSIDE the composition (the only place `compositionData` is obtainable) and
        // walked after `setContent` has applied — exactly what `HotSwanBlocks.recordComposition` does.
        c.setContent {
          data = currentComposer.compositionData
          UnitSubject(7)
        }
        collect(requireNotNull(data) { "no CompositionData captured" }.compositionGroups)
      }

      private fun collect(groups: Iterable<CompositionGroup>) {
        for (g in groups) {
          val slots = g.data.toList().joinToString(",") { it?.javaClass?.simpleName ?: "null" }
          groupDump.add(g.key.toString() + "|" + slots)
          collect(g.compositionGroups)
        }
      }

      fun dispose() {
        composition?.dispose()
        composition = null
      }
    }
  """

  private fun compile(tag: String, hotswan: Boolean) = RealComposeK2Compiler.compile(
    workDir = tmp.newFolder("value-$tag"),
    moduleName = "value$tag",
    sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
    hotswanPluginOptions = if (hotswan) listOf("reloadAdapterBlanket=true") else emptyList(),
    // The fixture inlines `remember` from the shipped (JVM-11) Compose runtime, so the target must be raised.
    jvmTarget = "11",
  )

  @Test fun `a value composable is ADAPTED, gains the consult prologue, and is published as a subject`() {
    val r = compile("decline", hotswan = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    // Anti-vacuity: the pass really ran and really adapted the control, so "not adapted" below means
    // something.
    assertTrue(
      "`demo.UnitSubject` must be adapted or every assertion here is vacuous; log:\n" +
        r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "generated reloadable adapter for `demo.UnitSubject`" in it },
    )
    assertTrue(
      "`demo.valueSubject` must be adapted: the value-prologue admission SHIPS ON " +
        "(funKey-keyed bracket + `recordComposition`, which is what makes the runtime's slot " +
        "gate armable for this shape at all); log:\n" + r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "VALUE-prologue adapter for `demo.valueSubject`" in it },
    )

    // (1) It is not in the exclusion manifest: an adapted subject recorded as excluded would route an edit the
    //     socket can carry down the full warm-restart path.
    val exclusions = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.exists() }?.readText() ?: ""
    assertNull(
      "`demo.valueSubject` must NOT appear in the exclusion census now that it is adapted:\n$exclusions",
      exclusionReasonsIn(exclusions)["demo.valueSubject"],
    )

    // (2) It is advertised as socket-reloadable. The subjects manifest is the device-side gate's ground truth: a
    //     key here means "a push for this composable will be applied".
    val subjects = File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH)
      .also { assertTrue("the subjects manifest must exist at $it", it.exists()) }
      .readText()
    assertTrue("control: the adapted Unit subject IS published; got:\n$subjects", "\"$unitContract\"" in subjects)
    assertTrue(
      "`$valueContract` must be published as an adapter subject under its SOURCE signature — that key is " +
        "what the iOS pre-gate intersects with the producer's covered set before pushing; got:\n$subjects",
      "\"$valueContract\"" in subjects,
    )

    // (3) ...and the body carries both halves of the splice: `recordComposition` (which hands the runtime the
    //     handle `captureForKey` is scoped to) and the `consultValue` prologue. A prologue with no handle gates
    //     nothing.
    val bytes = requireNotNull(r.bytesOf("demo/ScreenKt")) { "no demo/ScreenKt" }
    val valueCalls = callSequence(composableMethodOf(bytes, "valueSubject"))
    assertTrue(
      "`demo.valueSubject` must record its composition, or `captureForKey` has no handle and the gate is " +
        "vacuous; calls = $valueCalls",
      valueCalls.any { it == "$hotSwanBlocks.recordComposition" },
    )
    assertTrue(
      "`demo.valueSubject` must carry the `consultValue` prologue; calls = $valueCalls",
      valueCalls.any { it == "$hotSwanBlocks.consultValue" },
    )
    assertTrue(
      "control: the adapted `demo.UnitSubject` DOES carry the shell's HotSwanBlocks calls; calls = " +
        callSequence(composableMethodOf(bytes, "UnitSubject")),
      callSequence(composableMethodOf(bytes, "UnitSubject")).any { it == "$hotSwanBlocks.blockFor" },
    )
    val control = compile("control", hotswan = false)
    assertTrue("control compile must succeed: ${control.errors}", control.exitOk)
    val nativeCalls =
      callSequence(composableMethodOf(requireNotNull(control.bytesOf("demo/ScreenKt")), "valueSubject"))
    assertNotEquals(
      "the adapted value body must DIFFER from the hotswan-free lowering — identity would mean the bracket " +
        "and prologue were never spliced (this difference is the documented cost of the admission)",
      nativeCalls,
      valueCalls,
    )
    // The OFF arm stays reachable and stays byte-identical, so the decline is a live fallback rather than a dead
    // branch: this is what the constant selects when it is turned off.
    System.setProperty(ADMISSION_PROPERTY, "false")
    try {
      val off = compile("off", hotswan = true)
      assertTrue("forced-off compile must succeed: ${off.errors}", off.exitOk)
      assertEquals(
        "with the admission forced off `demo.valueSubject` must be byte-for-byte the hotswan-free Compose " +
          "lowering (call-sequence identity) — nothing added, nothing moved",
        nativeCalls,
        callSequence(composableMethodOf(requireNotNull(off.bytesOf("demo/ScreenKt")), "valueSubject")),
      )
    } finally {
      System.clearProperty(ADMISSION_PROPERTY)
    }
  }

  /**
   * Why `recordComposition` needs the bracket, observed in a real composition.
   *
   * The runtime scopes its baseline/reload capture with `SlotKeyDiffer.captureForKey(handle, funKey)`, which matches
   * groups by `key == funKey`. This test reads the live slot table and shows:
   *  1. the adapted Unit subject's funKey is a group key (the mechanism the gate depends on; a control that fails if
   *     the shell ever stops opening its own restart group);
   *  2. the value subject's funKey is a group key too, so the capture is a real shape, a baseline is stored, a
   *     `pendingGate` is armed, and the verdict is a real verification;
   *  3. the value subject's `remember` slot sits inside its own group, not in the caller's own-slot run, so a
   *     divergence in an interpreted value body is contained instead of displacing the caller's later slots.
   */
  @Test fun `a value composable owns a funKey-keyed group, so the slot gate is armable for it`() {
    val r = compile("groups", hotswan = true)
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)

    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val harness = loader.loadClass("demo.ShapeHarness")
    val instance = harness.getField("INSTANCE").get(null)
    harness.getMethod("run").invoke(instance)
    @Suppress("UNCHECKED_CAST")
    val dump = harness.getField("groupDump").get(instance) as List<String>
    harness.getMethod("dispose").invoke(instance)

    assertTrue("the harness must have composed something; dump = $dump", dump.isNotEmpty())
    val keys = dump.map { it.substringBefore('|') }
    val unitKey = unitContract.hashCode().toString()
    val valueKey = valueContract.hashCode().toString()

    assertTrue(
      "CONTROL: the adapted Unit subject's funKey ($unitKey) must appear as a live GROUP key — that group " +
        "(`ComposableLambdaImpl(FUN_KEY).invoke` → `startRestartGroup(FUN_KEY)`) is the only thing " +
        "`SlotKeyDiffer.captureForKey` can scope the slot gate to. dump = $dump",
      unitKey in keys,
    )
    assertTrue(
      "a VALUE composable's funKey ($valueKey) must be a live GROUP key — the `startReplaceGroup(FUN_KEY)` " +
        "bracket `tryTransformValue` emits is what lets `captureForKey(handle, $valueKey)` return a real " +
        "shape, `install` store a baseline, `pendingGates` arm, and `finishReloadGate` VERIFY instead of " +
        "answering `no-pending-mark` ACCEPT. dump = $dump",
      valueKey in keys,
    )
    val valueSlots = dump.single { it.substringBefore('|') == valueKey }.substringAfter('|')
    val callerSlots = dump.single { it.substringBefore('|') == unitKey }.substringAfter('|')
    assertTrue(
      "the value composable's `remember` slot must sit inside its OWN group — that is what CONTAINS an " +
        "interpreted value body's slot divergence and makes the gate's prefix rule (\"unread baseline slots " +
        "sit untouched at the tail\") sound for this shape. value slots = $valueSlots",
      "State" in valueSlots,
    )
    assertFalse(
      "…and it must no longer sit in the CALLER's own-slot run, or a divergence would still displace the " +
        "caller's later slots. caller slots = $callerSlots",
      "State" in callerSlots,
    )
  }

  /** fqName to reason code, read out of the exclusion sidecar's rendered JSON. */
  private fun exclusionReasonsIn(json: String): Map<String, String> =
    Regex("\"fqName\": \"([^\"]+)\",\\s*\\n\\s*\"reason\": \"([^\"]+)\"")
      .findAll(json).associate { it.groupValues[1] to it.groupValues[2] }

  /** The one non-synthetic Compose-lowered method named [name] (its descriptor carries a `Composer`). */
  private fun composableMethodOf(classBytes: ByteArray, name: String): MethodNode {
    val node = ClassNode()
    ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return node.methods.single { it.name == name && "Landroidx/compose/runtime/Composer;" in it.desc }
  }

  /** Every `owner.name` invoked by [method], in emission order: a compact stand-in for byte identity. */
  private fun callSequence(method: MethodNode): List<String> =
    method.instructions.toList().filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }

  private companion object {
    /** [ReloadableAdapterInjector]'s test-only value-admission override (see its KDoc). */
    const val ADMISSION_PROPERTY = "hotswan.test.valueGroupAdmission"
  }
}
