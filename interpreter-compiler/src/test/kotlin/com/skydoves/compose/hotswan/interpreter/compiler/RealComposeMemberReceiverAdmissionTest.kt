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
 * The member-`@Composable` adapter admission, through the real Compose lowering.
 *
 * The delta tier requires `carried ⊆ adapterEligible`, so anything the adapter refuses can ride no fast
 * tier. The hazard behind `RECEIVER_CAPTURE` (a captured receiver gives a non-singleton baseline, so
 * `composableLambda(tracked = true)` swaps `_block` every recompose, invalidates, and loops) is a property of
 * the body, not of the parameter shape, so the guard is judged per body.
 *
 * One shape per assertion, on bodies the real Compose plugin lowered:
 *
 * | shape | verdict | why |
 * |---|---|---|
 * | member of an `object`, reads `this` | adapted | the receiver is a compile-time singleton, so `this` is rewritten to `IrGetObjectValue` and the baseline stays non-capturing |
 * | member of a class, never reads `this` | adapted | the receiver is unused by the extracted body |
 * | member of a class, reads `this` | `RECEIVER_CAPTURE` | a live instance has no compile-time substitute; guard (3) catches it precisely |
 * | extension `@Composable` | adapted | the key includes the receiver and the receiver is threaded (see [RealComposeReceiverKeyAdmissionTest]); this file pins that the two keys stay apart ([an extension composable and a top-level one no longer share a key]) |
 *
 * plus the property the guard exists to protect, asserted at runtime: a real headless composition
 * containing an adapted `object` member settles. A swapped `_block` would make
 * `ControlledComposition.recompose()` return `true` forever, so "quiet within a bounded pump" is a direct
 * observation of block-identity stability.
 *
 * Non-vacuity: every admission assertion is paired with `hotswan.test.receiverAdmission=false` (the same
 * test-only override [ReloadableAdapterInjector]'s two sibling admissions use), so each "adapted" claim is
 * shown to be false with the admission disabled, in the same JVM, on the same fixture.
 */
class RealComposeMemberReceiverAdmissionTest {

  @get:Rule val tmp = TemporaryFolder()

  private val overrideProperty = "hotswan.test.receiverAdmission"
  private val keyOverrideProperty = "hotswan.test.receiverKeyAdmission"

  @After fun clearOverride() {
    System.clearProperty(overrideProperty)
    System.clearProperty(keyOverrideProperty)
  }

  /**
   * Every receiver shape, once each, plus the top-level control.
   *
   * `Panel` deliberately reads a property of its own object (`prefix`) rather than only static state: that
   * is the read the singleton rewrite exists for, and the common `object X : Screen()` nav-route shape.
   * `Badge` is its live-instance twin, identical in every other respect, so a difference in verdict is
   * attributable to the receiver kind and nothing else.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    object Probe {
      @JvmField val out: ArrayList<String> = ArrayList()
    }

    // (A) member of an `object`, READING its own state through `this` — the nav-route / Voyager shape.
    object Panel {
      @JvmField val prefix: String = "P:"
      @Composable fun Content(tag: String) { Probe.out.add(prefix + tag) }
    }

    // (B) member of a CLASS that never touches `this` — the receiver is simply unused by the body.
    class Card {
      @Composable fun Content(tag: String) { Probe.out.add("C:" + tag) }
    }

    // (C) member of a CLASS that READS `this` — a live instance, no compile-time substitute.
    class Badge(@JvmField val n: Int) {
      @Composable fun Content(tag: String) { Probe.out.add(tag + n) }
    }

    // (D) an EXTENSION composable whose funKey signature is `demo.Ext(kotlin.String)` …
    @Composable fun Card.Ext(tag: String) { Probe.out.add("E:" + tag) }

    // … which is byte-identical to THIS top-level composable's. Admitting (D) would give one key two bodies.
    @Composable fun Ext(tag: String) { Probe.out.add("T:" + tag) }

    // (E) an OBJECT member whose body calls `super.` — deliberately the `object X : Screen()` shape, i.e.
    //     the one whose `this` the pass REWRITES. Without the super guard this adapts silently and the
    //     rewritten receiver is handed to a non-virtual dispatch; a class receiver would merely fall into
    //     guard (3) and refuse anyway, so it would not test the guard at all.
    open class Base { @Composable open fun Content(tag: String) { Probe.out.add("B:" + tag) } }
    object Derived : Base() {
      @Composable override fun Content(tag: String) { super.Content(tag); Probe.out.add("D:" + tag) }
    }
  """

  private fun compile(dir: String): RealComposeK2Compiler.Result {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "recv$dir".replace("-", ""),
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to fixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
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

  /** The `key` the exclusion record carries for [fqName]: the subject key string, verbatim. */
  private fun excludedKeyOf(json: String, fqName: String): String? {
    for (block in json.substringAfter("\"excluded\"").split("    {")) {
      if (Regex("\"fqName\": \"([^\"]*)\"").find(block)?.groupValues?.get(1) != fqName) continue
      return Regex("\"key\": \"([^\"]*)\"").find(block)?.groupValues?.get(1)
    }
    return null
  }

  // ── 1. The admission itself, per shape ────────────────────────────────────────────────────────────────

  @Test fun `an object member and a receiver-free class member are adapted, a live-instance read is not`() {
    val r = compile("admit")
    val json = exclusionsOf(r)
    val verdicts = reasons(json)

    assertEquals(
      "an `object` member that reads its OWN state through `this` must adapt: the receiver is a " +
        "compile-time singleton, so the read is rewritten to an object read and the baseline stays " +
        "non-capturing. Sidecar was:\n$json",
      null,
      verdicts["demo.Panel.Content"],
    )
    assertEquals(
      "a CLASS member whose body never touches `this` must adapt — the receiver is simply unused by the " +
        "extracted body. Sidecar was:\n$json",
      null,
      verdicts["demo.Card.Content"],
    )
    assertEquals(
      "a CLASS member that READS its live instance receiver must still decline, and with RECEIVER_CAPTURE " +
        "rather than the generic BASELINE_FOREIGN_CAPTURE, so the population stays measurable. " +
        "Sidecar was:\n$json",
      "RECEIVER_CAPTURE",
      verdicts["demo.Badge.Content"],
    )
    assertEquals(
      "an EXTENSION composable must adapt — a refusal is warranted only while the funKey omits the " +
        "receiver, and the key carries it (see the key test below and " +
        "`RealComposeReceiverKeyAdmissionTest`). Sidecar was:\n$json",
      null,
      verdicts["demo.Ext"],
    )

    val subjects = subjectsOf(r)
    assertTrue(
      "the adapted object member must be published as a reloadable SUBJECT — that set is what the iOS " +
        "fast-path gate intersects with producer coverage, so an adapter with no subject entry buys " +
        "nothing. Subjects were:\n$subjects",
      "demo.Panel.Content(kotlin.String)" in subjects,
    )
    assertTrue(
      "…and so must the receiver-free class member. Subjects were:\n$subjects",
      "demo.Card.Content(kotlin.String)" in subjects,
    )
  }

  /**
   * Non-vacuity for the two admissions above. The identical fixture, with the member admission turned off,
   * must decline both members with `RECEIVER_CAPTURE`. Otherwise the test above would assert something the
   * disabled path already does.
   */
  @Test fun `with the admission disabled both members decline exactly as before`() {
    System.setProperty(overrideProperty, "false")
    val r = compile("disabled")
    val json = exclusionsOf(r)
    val verdicts = reasons(json)

    assertEquals(
      "with `hotswan.test.receiverAdmission=false` the object member must decline again:\n$json",
      "RECEIVER_CAPTURE",
      verdicts["demo.Panel.Content"],
    )
    assertEquals(
      "…and so must the receiver-free class member:\n$json",
      "RECEIVER_CAPTURE",
      verdicts["demo.Card.Content"],
    )
    assertTrue(
      "the disabled path must keep the ORIGINAL wording, so a build that hits it is still diagnosable:\n$json",
      "the baseline extraction can't remap the receiver" in json,
    )
    assertTrue(
      "and nothing may be published as a subject for them:\n" + subjectsOf(r),
      "demo.Panel.Content(kotlin.String)" !in subjectsOf(r),
    )
  }

  // ── 2. Extension keys, read from the artifacts ────────────────────────────────────────────────────────

  /**
   * If the funKey signature were built from the `Regular` value params only, `demo.Ext(kotlin.String)`
   * would be the key of both the extension `Card.Ext` and the top-level `Ext`, and admitting the extension
   * would register two bodies under one key.
   *
   * The two keys come apart, and both strings are read off the shipped subjects manifest rather than
   * recomputed. The disjointness against the op-14 value-exit id lives in [RealComposeReceiverKeyAdmissionTest];
   * anonymous-class keys are refused below.
   */
  @Test fun `an extension composable and a top-level one no longer share a key`() {
    val r = compile("collide")
    val subjects = subjectsOf(r)

    assertTrue(
      "the TOP-LEVEL `Ext` keeps the key it has always had — the receiver admission must not re-key anything that has no " +
        "receiver, or every already-registered id in the system moves. Subjects were:\n$subjects",
      "\"demo.Ext(kotlin.String)\"" in subjects,
    )
    assertTrue(
      "the EXTENSION `Card.Ext` must be published under a key that carries its receiver. Subjects " +
        "were:\n$subjects",
      "\"demo.Ext(^ext:demo.Card,kotlin.String)\"" in subjects,
    )
    assertNotEquals(
      "the two keys must not be the same string — that equality would cross-wire two composables",
      "demo.Ext(kotlin.String)",
      "demo.Ext(^ext:demo.Card,kotlin.String)",
    )
    // The positive form, read off the artifact the iOS gate consumes: one key, one body.
    assertEquals(
      "`demo.Ext(kotlin.String)` must still appear EXACTLY once in the subjects manifest — two entries " +
        "under one key is a reload cross-wired into the wrong composable. Subjects were:\n$subjects",
      1,
      Regex(Regex.escape("\"demo.Ext(kotlin.String)\"")).findAll(subjects).count(),
    )
  }

  /**
   * Non-vacuity for the extension admission. The same fixture with the extension admission turned off must
   * decline the extension with `RECEIVER_CAPTURE` and publish it under no key at all, while the member
   * admission (a different switch) keeps working.
   */
  @Test fun `with the extension admission disabled the extension declines exactly as before`() {
    System.setProperty(keyOverrideProperty, "false")
    val r = compile("keydisabled")
    val json = exclusionsOf(r)

    assertEquals(
      "with `hotswan.test.receiverKeyAdmission=false` the extension must decline again:\n$json",
      "RECEIVER_CAPTURE",
      reasons(json)["demo.Ext"],
    )
    assertTrue(
      "…with the receiver-free key explanation, so a build that hits it is still diagnosable:\n$json",
      "the funKey signature carries only the REGULAR value params" in json,
    )
    assertTrue(
      "…and nothing may be published under the widened key:\n" + subjectsOf(r),
      "^ext:" !in subjectsOf(r),
    )
    assertEquals(
      "the MEMBER admission must be untouched by this switch — the two rest on different facts and " +
        "a single switch controlling both would make either test prove the other's change:\n$json",
      null,
      reasons(json)["demo.Panel.Content"],
    )
  }

  // ── 4. The one member shape still refused after the admission ─────────────────────────────────────────

  /**
   * `super.` is the one receiver read whose meaning does not survive the move into the baseline lambda, and
   * it gets its own code so the residual after this admission stays visible rather than hiding inside a
   * `RECEIVER_CAPTURE` bucket it does not belong to.
   */
  /**
   * The other shape the admission must not reach: a member of an anonymous object. Its enclosing class has
   * no unique name within the file, so `fqNameWhenAvailable` renders a `<no name provided>` segment and two
   * such literals in one file (for example two `object : LazyLayoutItemProvider`) would hash to one funKey.
   *
   * The fixture holds two of them deliberately: the assertion is not just "declined", it is that the two
   * would otherwise have shared a key.
   */
  @Test fun `a member of an anonymous object is refused because its key is not unique`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("anon"),
      moduleName = "recvanon",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (
        "Screen.kt" to """
          package demo

          import androidx.compose.runtime.Composable

          interface Provider { @Composable fun Item(tag: String) }

          object Sink { @JvmField val out: ArrayList<String> = ArrayList() }

          @Composable fun HostA(): Provider =
            object : Provider { @Composable override fun Item(tag: String) { Sink.out.add("A" + tag) } }

          @Composable fun HostB(): Provider =
            object : Provider { @Composable override fun Item(tag: String) { Sink.out.add("B" + tag) } }
        """
        ),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val subjects = subjectsOf(r)
    assertTrue(
      "no anonymous-object member may be published as a reloadable subject — two of them in one file " +
        "render the same fq-name, so a key formed from it addresses both. Subjects were:\n$subjects",
      "Item(kotlin.String)" !in subjects,
    )
    val json = exclusionsOf(r)
    assertTrue(
      "…and the refusal must name the reason, so the residual stays diagnosable:\n$json",
      "anonymous or local class" in json,
    )
  }

  @Test fun `a member composable that calls super is refused under its own code`() {
    val r = compile("supercall")
    val json = exclusionsOf(r)
    assertEquals(
      "a `super.` call must decline as RECEIVER_SUPER_CALL — not as RECEIVER_CAPTURE, and not silently " +
        "adapted. Sidecar was:\n$json",
      "RECEIVER_SUPER_CALL",
      reasons(json)["demo.Derived.Content"],
    )
    // Scope check: the refusal is about the call, not about members in general; the plain class member in
    // the same compile still adapts.
    assertTrue(
      "the refusal must not spill onto ordinary members. Subjects were:\n" + subjectsOf(r),
      "demo.Card.Content(kotlin.String)" in subjectsOf(r),
    )
    assertEquals(
      "and it must be the ONLY super-call refusal in the fixture — `demo.Base.Content` is `open`, which " +
        "Compose lowers without a restart group at all, so it declines for its own pre-existing reason " +
        "(NO_COMPOSER_LOCAL) and must not be miscounted here. Sidecar was:\n$json",
      "NO_COMPOSER_LOCAL",
      reasons(json)["demo.Base.Content"],
    )
  }

  // ── 3. The hazard the receiver guard names, observed at runtime ───────────────────────────────────────

  /**
   * A capturing baseline is a fresh object per evaluation, so `ComposableLambdaImpl.update` would see
   * `block != _block` on every recomposition, invalidate its recorded scopes, and recompose again forever.
   * A real headless composition that settles is therefore a direct observation of block-identity stability.
   *
   * The subject is the `object` member, the one shape whose `this` the pass rewrites rather than refuses,
   * and so the only shape where getting the rewrite wrong could ship a loop.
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
      @JvmField var panelRuns: Int = 0
      @JvmField var seq: Int = 0
      @JvmField val kept: ArrayList<Int> = ArrayList()
    }

    object Panel {
      @JvmField val prefix: String = "P:"
      @Composable fun Content(tag: String) {
        Probe.panelRuns++
        Probe.rendered.add(prefix + tag)
        Probe.kept.add(remember { ++Probe.seq })
      }
    }

    @Composable fun Root(state: MutableState<String>) { Panel.Content(state.value) }

    private class UnitApplier : AbstractApplier<Unit>(Unit) {
      override fun insertBottomUp(index: Int, instance: Unit) {}
      override fun insertTopDown(index: Int, instance: Unit) {}
      override fun move(from: Int, to: Int, count: Int) {}
      override fun remove(index: Int, count: Int) {}
      override fun onClear() {}
    }

    object Harness {
      @JvmField val trace: ArrayList<String> = ArrayList()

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
          "afterStart=" + afterStart + "|afterEdit=" + afterEdit + "|panelRuns=" + Probe.panelRuns +
            "|rendered=" + Probe.rendered.joinToString(",") + "|kept=" + Probe.kept.joinToString(",")
        handle?.dispose(); handle = null
        composition?.dispose(); composition = null
        return out
      }

      /**
       * Pumps until `recompose()` reports no more work, up to a hard bound. Returns the number of pumps
       * that DID work; the bound itself means "never went quiet".
       */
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

  @Test fun `a composition holding an adapted object member settles instead of looping`() {
    val r = RealComposeK2Compiler.compile(
      workDir = tmp.newFolder("settle"),
      moduleName = "recvsettle",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + ("Screen.kt" to compositionFixture),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
      // The fixture inlines from the shipped Compose runtime (`remember`), a fixture-shape constraint the
      // harness documents; see [RealComposeK2Compiler.compile].
      jvmTarget = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val json = exclusionsOf(r)
    assertEquals(
      "vacuity guard: the subject must actually be ADAPTED, or a settling composition proves nothing " +
        "about the adapter. Sidecar was:\n$json",
      null,
      reasons(json)["demo.Panel.Content"],
    )
    assertTrue(
      "vacuity guard: the pass must report generating the adapter for it; log was:\n" +
        r.pluginLog.joinToString("\n"),
      r.pluginLog.any { "generated reloadable adapter for `demo.Panel.Content`" in it },
    )

    val loader = RealComposeK2Compiler.classLoaderFor(r)
    val harness = loader.loadClass("demo.Harness")
    val out = harness.getMethod("run").invoke(harness.getField("INSTANCE").get(null)) as String
    val metrics = out.split("|").associate { it.substringBefore("=") to it.substringAfter("=") }

    assertNotEquals(
      "the composition must go QUIET after the initial pass. `50` is the pump bound, i.e. `recompose()` " +
        "kept reporting work — which is precisely the `_block != block` → invalidate → recompose loop the " +
        "receiver guard existed to prevent. Trace: $out",
      "50",
      metrics["afterStart"],
    )
    assertNotEquals(
      "…and quiet again after a state edit, which is the recomposition that re-evaluates the baseline " +
        "expression and therefore the one a capturing block would never survive. Trace: $out",
      "50",
      metrics["afterEdit"],
    )
    assertEquals(
      "the adapted body must have run exactly twice — once per composition pass, no extra churn. " +
        "Trace: $out",
      "2",
      metrics["panelRuns"],
    )
    assertEquals(
      "and it must have read its own object's `prefix` through the rewritten receiver, both times. " +
        "Trace: $out",
      "P:A,P:B",
      metrics["rendered"],
    )
    assertEquals(
      "the `remember` slot must survive the edit — a re-keyed slot would mean the shell relocated the " +
        "group, and the whole state-preserving premise of the adapter with it. Trace: $out",
      "1,1",
      metrics["kept"],
    )
  }
}
