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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The extension / context-parameter `@Composable` adapter admission, through the real Compose lowering.
 *
 * Extension and context-parameter receivers are the common residual of `RECEIVER_CAPTURE` refusals in real apps,
 * and the reason they would be refused is a key collision, not the capture hazard: a funKey signature built from
 * `Regular` parameters only (`hotswanSourceValueParams`) omits the receiver, so `fun A.Foo(s: String)` and a
 * top-level `fun Foo(s: String)` in the same package would hash to one key.
 *
 * The admission takes both halves, because either alone is unsound:
 *  - the key carries a `^ext:`/`^ctx:` token per receiver ([composableFunKeyString]), re-derived byte-for-byte by
 *    `OpStreamProducer.stableKey` and by the runtime's `hotswanFunKey` + `hotswanExtensionReceiverToken`;
 *  - the receiver is threaded as a leading parameter of the reload block ([hotswanBlockParams]) rather than
 *    captured, so the extracted baseline stays non-capturing (no `_block` swap, so no recompose loop) and the
 *    reloaded body reaches the receiver at `OP_LOAD_PARAM 0`.
 *
 * What is pinned here, and how each claim is observed:
 *
 * | claim | how it is observed |
 * |---|---|
 * | an extension composable that reads its receiver adapts | the shipped `op-stream-adapter-exclusions.json` has no record for it |
 * | ...and reads the right receiver | a real headless composition renders `label:tag`, which is only reachable if block slot `a1` really holds the receiver |
 * | ...without capturing it | that same composition settles within a bounded pump; a captured receiver makes the baseline non-singleton and `recompose()` returns `true` forever |
 * | the key is disjoint from the op-14 curated value-EXIT id | a zero-user-parameter extension's shipped subject key is compared against the op-14 formula spelled out over the same fq-name and receiver |
 * | same name, different receivers give different keys | two subjects manifest entries, both present, neither equal |
 * | anonymous receivers stay refused | see `RealComposeMemberReceiverAdmissionTest`: the widening is of the signature and cannot make a name unique |
 *
 * Every admission claim is paired against `hotswan.test.receiverKeyAdmission=false`, the test-only override of the
 * admission's own switch, so each one is shown to be false with the admission disabled, in the same JVM, on the
 * same fixture.
 */
class RealComposeReceiverKeyAdmissionTest {

  @get:Rule val tmp = TemporaryFolder()

  private val keyOverrideProperty = "hotswan.test.receiverKeyAdmission"

  @After fun clearOverride() {
    System.clearProperty(keyOverrideProperty)
  }

  /**
   * The shapes this admission is about, one per declaration.
   *
   * `Card.Row` deliberately reads its receiver (`label`): that is the read a receiver guard would call a capture
   * and the read the threading has to serve (the common `screenContext`-receiver screen shape). `Panel.Row` is the
   * same name on a different receiver, so the key's discriminating power is checked rather than assumed.
   * `Card.Badge` takes no user parameter, which is the exact shape a naive `"<fq>(<receiverFq>)"` widening would
   * collide with its own op-14 value-EXIT id.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    object Probe {
      @JvmField val out: ArrayList<String> = ArrayList()
    }

    class Card(@JvmField val label: String)
    class Panel(@JvmField val label: String)

    // (A) an EXTENSION composable that READS its receiver — the shape the whole item exists for.
    @Composable fun Card.Row(tag: String) { Probe.out.add(label + ":" + tag) }

    // (B) the SAME fq-name on a different receiver: distinct keys, or one reload serves both.
    @Composable fun Panel.Row(tag: String) { Probe.out.add("P" + label + ":" + tag) }

    // (C) …and the same fq-name with NO receiver at all, whose key must not move.
    @Composable fun Row(tag: String) { Probe.out.add("T:" + tag) }

    // (D) a ZERO-user-parameter extension: `"<fq>(<receiverFq>)"` is the op-14 curated value-EXIT id
    //     formula, so a naive receiver-first widening would have made this composable's own subject key
    //     byte-identical to it.
    @Composable fun Card.Badge() { Probe.out.add("B:" + label) }
  """

  private fun compile(dir: String, contextParameters: Boolean = false): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "rkey$dir".replace("-", ""),
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      contextParameters = contextParameters,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  private fun exclusionsOf(r: RealComposeK2Compiler.Result): String =
    File(r.moduleBuildDir, AdapterSubjectsManifestWriter.EXCLUSIONS_RELATIVE_PATH)
      .takeIf { it.isFile }?.readText() ?: ""

  private fun subjectsOf(r: RealComposeK2Compiler.Result): String =
    File(r.moduleBuildDir, AdapterSubjectsManifestWriter.RELATIVE_PATH)
      .takeIf { it.isFile }?.readText() ?: ""

  /** `fqName -> reasonCode`, scraped from the flat, stable exclusion schema. */
  private fun reasons(json: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val fq = Regex("\"fqName\": \"([^\"]*)\"")
    val reason = Regex("\"reason\": \"([^\"]*)\"")
    for (block in json.substringAfter("\"excluded\"").split("    {")) {
      val n = fq.find(block)?.groupValues?.get(1) ?: continue
      val c = reason.find(block)?.groupValues?.get(1) ?: continue
      out[n] = c
    }
    return out
  }

  // ── 1. The admission ──────────────────────────────────────────────────────────────────────────────────

  @Test fun `an extension composable that reads its receiver is adapted and keyed by it`() {
    val r = compile("admit")
    val json = exclusionsOf(r)
    val subjects = subjectsOf(r)

    assertEquals(
      "an EXTENSION composable that READS its receiver must adapt: the receiver is threaded as the " +
        "block's leading parameter, so the read is remapped like any source param's and nothing is " +
        "captured. Sidecar was:\n$json",
      null,
      reasons(json)["demo.Row"],
    )
    assertTrue(
      "…and it must be published as a reloadable SUBJECT under the WIDENED key — that set is what the iOS " +
        "fast-path gate intersects with producer coverage, so an adapter with no subject entry buys " +
        "nothing. Subjects were:\n$subjects",
      "\"demo.Row(^ext:demo.Card,kotlin.String)\"" in subjects,
    )
  }

  /**
   * The key's whole point: `demo.Row` names three different composables here, and without the receiver token two
   * of them would hash to the same string. All three must be present and pairwise distinct.
   */
  @Test fun `same fq-name on different receivers yields distinct keys and the receiver-free one does not move`() {
    val subjects = subjectsOf(compile("distinct"))
    val keys = Regex("\"(demo\\.Row\\([^\"]*\\))\"").findAll(subjects).map { it.groupValues[1] }.toList()

    assertEquals(
      "all three `demo.Row` composables must be adapted, each under its own key. Subjects were:\n$subjects",
      setOf(
        "demo.Row(kotlin.String)",
        "demo.Row(^ext:demo.Card,kotlin.String)",
        "demo.Row(^ext:demo.Panel,kotlin.String)",
      ),
      keys.toSet(),
    )
    assertEquals(
      "…and no key may appear twice — two entries under one key is a reload cross-wired into the wrong " +
        "composable. Subjects were:\n$subjects",
      keys.size,
      keys.toSet().size,
    )
  }

  /**
   * The collision hazard with op-14. The op-14 curated value-EXIT id is `"<fqName>(<receiverFq>)".hashCode()`
   * (`OpStreamProducer`'s opcode table; `ComposableThunkInjector.resolveCuratedValueExits` registers against exactly
   * that string), so a naive `"<fq>(<receiverFq>,<params...>)"` widening would make a zero-user-parameter
   * extension's subject key byte-identical to its own op-14 id.
   *
   * The `^ext:` marker keeps the two apart, and the op-14 string is spelled out here from the same fq-name and the
   * same receiver type so the comparison is between the two real formulas rather than between a formula and a
   * guess.
   */
  @Test fun `a zero-user-parameter extension's subject key is not its op-14 value-EXIT id`() {
    val subjects = subjectsOf(compile("op14"))

    // The op-14 curated value-EXIT id contract, over this very declaration: fqName + the receiver type alone, every
    // user parameter masked.
    val op14IdString = "demo.Badge(demo.Card)"
    val subjectKey = "demo.Badge(^ext:demo.Card)"

    assertTrue(
      "the zero-user-parameter extension must be adapted under the marked key. Subjects were:\n$subjects",
      "\"$subjectKey\"" in subjects,
    )
    assertTrue(
      "the op-14 id string must NOT appear as a subject key — if it did, one int would address both an " +
        "installed reload body and a registered value-EXIT invoker. Subjects were:\n$subjects",
      "\"$op14IdString\"" !in subjects,
    )
    assertNotEquals(
      "the two formulas must not meet on this declaration — that equality would cross-wire two ids, " +
        "and it is the reason the marker is not merely cosmetic",
      op14IdString,
      subjectKey,
    )
    assertNotEquals(
      "…and not after hashing either, which is the form both ids actually travel in",
      op14IdString.hashCode(),
      subjectKey.hashCode(),
    )
  }

  // ── 2. Non-vacuity ────────────────────────────────────────────────────────────────────────────────────

  /**
   * The same fixture with the admission turned off: every extension declines `RECEIVER_CAPTURE`, no marked key is
   * published, and the one receiver-free `demo.Row` keeps its key, which also shows the three-way key separation
   * above comes from the admission.
   */
  @Test fun `with the admission disabled every extension declines and no marked key is published`() {
    System.setProperty(keyOverrideProperty, "false")
    val r = compile("disabled")
    val json = exclusionsOf(r)
    val subjects = subjectsOf(r)

    assertEquals(
      "with `hotswan.test.receiverKeyAdmission=false` the extension must decline again:\n$json",
      "RECEIVER_CAPTURE",
      reasons(json)["demo.Row"],
    )
    assertEquals(
      "…and so must the zero-user-parameter one:\n$json",
      "RECEIVER_CAPTURE",
      reasons(json)["demo.Badge"],
    )
    assertTrue(
      "no `^ext:` key may reach the subjects manifest with the admission off:\n$subjects",
      "^ext:" !in subjects,
    )
    assertTrue(
      "…while the receiver-free `demo.Row` still adapts under its unchanged key, so the disabled run is a " +
        "real compile and not a blackout:\n$subjects",
      "\"demo.Row(kotlin.String)\"" in subjects,
    )
  }

  // ── 3. The two runtime properties, observed in a real composition ─────────────────────────────────────

  /**
   * The threading, end to end. Two facts are read off one run:
   *
   *  - the receiver arrives, and it is the right one. `rendered` can only read `L1:A` if block slot `a1` holds the
   *    `Card` the call site passed. A dropped receiver would not compile; a mis-slotted one (receiver and source
   *    param swapped) renders `A:L1`, which is why the two are given distinguishable values.
   *  - it is threaded, not captured. A captured receiver makes the extracted baseline a fresh object per
   *    evaluation, so `composableLambda(tracked = true)` sees `block != _block` on every recomposition,
   *    invalidates, and recomposes again forever. A composition that goes quiet within a bounded pump is
   *    therefore a direct observation of block-identity stability.
   *
   * `kept` covers the third thing a wrong param space breaks silently: an unkeyed `remember` returning a fresh
   * value would mean the shell shifted the body's own slots.
   */
  private val compositionFixture = """
    @file:OptIn(InternalComposeApi::class)

    package demo

    import androidx.compose.runtime.AbstractApplier
    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.Composition
    import androidx.compose.runtime.ControlledComposition
    import androidx.compose.runtime.InternalComposeApi
    import androidx.compose.runtime.MutableState
    import androidx.compose.runtime.Recomposer
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.snapshots.ObserverHandle
    import androidx.compose.runtime.snapshots.Snapshot
    import kotlin.coroutines.EmptyCoroutineContext

    object Probe {
      @JvmField val rendered: ArrayList<String> = ArrayList()
      @JvmField var rowRuns: Int = 0
      @JvmField var seq: Int = 0
      @JvmField val kept: ArrayList<Int> = ArrayList()
    }

    class Card(@JvmField val label: String)

    @Composable fun Card.Row(tag: String) {
      Probe.rowRuns++
      Probe.rendered.add(label + ":" + tag)
      Probe.kept.add(remember { ++Probe.seq })
    }

    object Host { @JvmField val card: Card = Card("L1") }

    @Composable fun Root(state: MutableState<String>) { Host.card.Row(state.value) }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      private val tag = mutableStateOf("A")
      private var composition: ControlledComposition? = null
      private var handle: ObserverHandle? = null
      private val pending = LinkedHashSet<Any>()

      fun run(): String {
        val c = Composition(UnitApplier(), Recomposer(EmptyCoroutineContext)) as ControlledComposition
        composition = c
        handle = Snapshot.registerApplyObserver { changed, _ -> pending.addAll(changed) }
        c.setContent { Root(tag) }
        val afterStart = pumpsUntilQuiet()
        tag.value = "B"
        val afterEdit = pumpsUntilQuiet()
        val out =
          "afterStart=" + afterStart + "|afterEdit=" + afterEdit + "|rowRuns=" + Probe.rowRuns +
            "|rendered=" + Probe.rendered.joinToString(",") + "|kept=" + Probe.kept.joinToString(",")
        handle?.dispose(); handle = null
        composition?.dispose(); composition = null
        return out
      }

      private fun pumpsUntilQuiet(): Int {
        var did = 0
        repeat(50) {
          Snapshot.sendApplyNotifications()
          val c = composition ?: return did
          if (pending.isNotEmpty()) {
            val changed = LinkedHashSet(pending)
            pending.clear()
            c.recordModificationsOf(changed)
          }
          if (!c.recompose()) return did
          c.applyChanges()
          did++
        }
        return 50
      }
    }
  """

  @Test fun `a composition holding an adapted extension renders the right receiver and settles`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("settle"),
      moduleName = "rkeysettle",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to compositionFixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // The fixture inlines `remember` from the shipped Compose runtime, a fixture-shape constraint the harness
      // documents.
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    assertTrue(
      "the extension must actually be adapted, or this observes stock Compose. Plugin log was:\n" +
        r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "generated reloadable adapter for `demo.Row`" in it },
    )

    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val harness = loader.loadClass("demo.Harness")
    val out = harness.getMethod("run").invoke(harness.getField("INSTANCE").get(null)) as String
    val fields = out.split("|").associate { it.substringBefore("=") to it.substringAfter("=") }

    assertEquals(
      "the adapted extension must render its RECEIVER's label followed by its parameter. `A:L1` would " +
        "mean the two block slots are swapped; anything without `L1` would mean the receiver never " +
        "arrived. Harness said: $out",
      "L1:A,L1:B",
      fields["rendered"],
    )
    assertNotEquals(
      "the composition must go QUIET after the edit — 50 pumps is the bound, i.e. `_block` is being " +
        "swapped every recomposition, i.e. the baseline captured its receiver instead of taking it as a " +
        "parameter. Harness said: $out",
      "50",
      fields["afterEdit"],
    )
    assertNotEquals(
      "…and quiet on the FIRST composition too. Harness said: $out",
      "50",
      fields["afterStart"],
    )
    assertEquals(
      "the unkeyed `remember` must survive the edit — a shifted slot hands back a fresh value, which is " +
        "what a wrong param space looks like from the composition's side. Harness said: $out",
      "1,1",
      fields["kept"],
    )
  }

  // ── 4. Context parameters ─────────────────────────────────────────────────────────────────────────────

  /**
   * Context parameters (`context(screenContext: ScreenContext) @Composable fun ScreenRoot(...)`) take their own
   * `IrParameterKind`, their own key marker and their own slot, so they get their own fixture rather than riding
   * on the extension one.
   */
  private val contextFixture = """
    package demo

    import androidx.compose.runtime.Composable

    object Probe { @JvmField val out: ArrayList<String> = ArrayList() }

    class ScreenContext(@JvmField val name: String)

    // Reads the context parameter, as typical context-parameter screen roots do.
    context(ctx: ScreenContext)
    @Composable fun ScreenRoot(tag: String) { Probe.out.add(ctx.name + "/" + tag) }

    // …and the shape that never names it, the other common form
    // (`context(_: ScreenContext) @Composable fun DataBoundary(...)`).
    context(_: ScreenContext)
    @Composable fun Boundary(tag: String) { Probe.out.add("b/" + tag) }
  """

  private fun compileContext(dir: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "rctx$dir".replace("-", ""),
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to contextFixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      contextParameters = true,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  @Test fun `context-parameter composables are adapted and keyed by the context type`() {
    val r = compileContext("ctx")
    val json = exclusionsOf(r)
    val subjects = subjectsOf(r)

    assertEquals(
      "a composable that READS its context parameter must adapt — the context rides the block's leading " +
        "slot exactly like an extension receiver. Sidecar was:\n$json",
      null,
      reasons(json)["demo.ScreenRoot"],
    )
    assertEquals(
      "…and so must one that never names it. Sidecar was:\n$json",
      null,
      reasons(json)["demo.Boundary"],
    )
    assertTrue(
      "the context type must be in the key, under the CONTEXT marker — an extension marker here would " +
        "make `context(a: A) fun F(s)` and `fun A.F(s)` one key again. Subjects were:\n$subjects",
      "\"demo.ScreenRoot(^ctx:demo.ScreenContext,kotlin.String)\"" in subjects,
    )
    assertTrue(
      "…for the unnamed one too, whose key must not collapse to the receiver-free string. Subjects " +
        "were:\n$subjects",
      "\"demo.Boundary(^ctx:demo.ScreenContext,kotlin.String)\"" in subjects,
    )
  }

  /** Non-vacuity for the context-parameter admission. */
  @Test fun `with the admission disabled context-parameter composables decline`() {
    System.setProperty(keyOverrideProperty, "false")
    val r = compileContext("ctxdisabled")
    val json = exclusionsOf(r)

    assertEquals(
      "with `hotswan.test.receiverKeyAdmission=false` a context-parameter composable must decline:\n$json",
      "RECEIVER_CAPTURE",
      reasons(json)["demo.ScreenRoot"],
    )
    assertTrue(
      "no `^ctx:` key may reach the subjects manifest with the admission off:\n" + subjectsOf(r),
      "^ctx:" !in subjectsOf(r),
    )
  }
}
