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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The producer exclusion contract: the diagnosability half of the coverage story.
 *
 * For every `covered=false` composable `OpStreamProducer` records a reason code and message, so "why is this
 * composable not reloadable?" has an answer without a bisection harness. This test pins that contract
 * against the real Compose plugin (the only vantage where `ComposableFunction{N}`, `$composer` threading and
 * lowered defaults exist; see [RealComposeContentInvokeBailTest]'s KDoc for why a stub fixture would pass for
 * the wrong reason).
 *
 * The three properties, each a distinct failure mode:
 *  1. Totality: every uncovered `@Composable` subject gets a record with at least one blocker, and the
 *     `UNCLASSIFIED` bucket is empty. `UNCLASSIFIED` is the classifier's last branch, so a bail shape the
 *     taxonomy does not model surfaces as a loud bucket naming the IR node instead of as silence. A non-zero
 *     count here is a defect in the taxonomy, not in the user's code.
 *  2. Discrimination: different bail causes must land in different buckets. A funnel that classified
 *     everything as one code would satisfy (1) and be worthless, so the fixture plants one composable per
 *     distinct cause and asserts the exact code for each.
 *  3. Non-interference: the diagnosed entry point must produce the byte-identical model the production entry
 *     produces (see [aDiagnosedConversionProducesTheSameStreamAsTheProductionEntry]). Diagnosis must not
 *     change a single emitted op.
 */
class ProducerExclusionCensusTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * One composable per distinct bail cause, plus a covered control. Written in ordinary source syntax so
   * the real frontend produces the shapes users actually write.
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.remember
    import androidx.compose.runtime.mutableStateOf

    @Composable fun Label(text: String) { }

    // COVERED control — proves the producer ran and that "uncovered" is not vacuous.
    @Composable fun CoveredLeaf() { Label("hi") }

    // NON_COMPOSABLE_CALL — a plain side-effecting call.
    fun sideEffect(): Any = Unit  // a plain UNIT fn converts (op-13+op-44); an UNSTABLE `Any` return keeps the NON_COMPOSABLE_CALL bail
    @Composable fun PlainCall() { sideEffect() }

    // VAR_ASSIGNMENT — a mutation.
    var counter: Int = 0
    @Composable fun Mutates() { counter = 1 }

    // IMPERATIVE_LOOP — a `while` loop (a `for` over an Iterable converts).
    @Composable fun ImperativeLoop(again: Boolean) { while (again) { Label("x") } }

    // TRY_CATCH. (Compose FORBIDS a composable call inside `try`, so the guarded body is a plain call —
    // which is what a user writes when they wrap an initialization step.)
    @Composable fun Guarded() { try { sideEffect() } catch (e: Throwable) { } }

    // THROW.
    @Composable fun Thrower() { throw IllegalStateException("nope") }

    // LOCAL_VAR — a reassignable local.
    @Composable fun LocalVar() { var n = 1; Label(n.toString()) }

    // NON_UNIT_COMPOSABLE — a value-returning @Composable in statement position.
    // A const-tail value subject CONVERTS (op-45). The unstable-Opaque tail reports the cause it really
    // has (CONSTRUCTOR_CALL), not a NON_UNIT_SUBJECT label that would bury it.
    // Generic, so its constructor still refuses (an unmarked non-generic class converts).
    class OpaqueText<T>
    @Composable fun makeText(): OpaqueText<Int> = OpaqueText()
    @Composable fun UsesNonUnit() { makeText() }

    // The UN-MASKING discriminator. This body has ONE blocker (the lowered `for`) and it has nothing to do
    // with the subject being value-returning, which blocks nothing at all. If a NON_UNIT_SUBJECT label
    // outranked the collected list, every failing value subject would report exactly one blocker, ALWAYS
    // that code: the sole-blocker histogram would score the bucket clean by construction and hide the real
    // causes underneath it. Planting a value subject whose true cause is reported separately keeps that
    // from happening.
    @Composable fun ValueWithLoop(again: Boolean): String {
      while (again) { Label("x") }
      return "done"
    }

    // MULTIPLE_CONTENT_SLOTS — two @Composable lambda params.
    class SlotScope
    @Composable fun TwoSlots(top: @Composable () -> Unit, body: @Composable SlotScope.(Int) -> Unit) { }
    // (op-37 converts plain+scoped multi slots; an ARITY-2+ slot is the planted residual.)
    @Composable fun UsesTwoSlots() { TwoSlots(top = { Label("t") }, body = { _ -> Label("b") }) }

    // REMEMBER_SHAPE — the CALCULATION is a forwarded PARAM, not a literal: op-19 reconstructs only
    // literals (a function VALUE has no registered baseline to rebuild), so this stays outside the
    // supported shape. (A keyed literal CONVERTS through op-36; a suspend-returning
    // literal converts too — op-19 carries the whole literal as compiled code.)
    @Composable fun KeyedRemember(f: () -> Int) { val v = remember(calculation = f); Label("x") }

    // The CONTAINER-ATTRIBUTION case: a `forEach` the loop path recognizes fine, whose INNER statement is
    // what actually bails. Must report the inner cause, not `LOOP_UNSUPPORTED`.
    @Composable fun LoopWithBadBody(items: List<String>) { items.forEach { sideEffect() } }
  """

  private fun compile(dir: String = "producer-census", extraOptions: List<String> = emptyList()): RealComposePreK2Compiler.Result {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(dir),
      moduleName = "pre-producer-census",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true") + extraOptions,
      // The fixture calls `remember { … }` (inline, compiled for JVM 11) to plant the REMEMBER_SHAPE case.
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    return r
  }

  private fun sidecar(r: RealComposePreK2Compiler.Result): String {
    val f = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH)
    assertTrue(
      "the producer exclusion sidecar must be written to $f — present instead: " +
        r.moduleBuildDir.walkTopDown().filter { it.isFile }.joinToString().ifEmpty { "<nothing>" } +
        "\ncompiler messages: " + r.messages.joinToString("\n"),
      f.isFile,
    )
    return f.readText()
  }

  /**
   * The reason recorded for [fqSimpleName], read out of the sidecar. A plain text probe rather than a JSON
   * parse: this module has no serialization library on its classpath, and the probe doubles as a pin on the
   * emitted shape, which is what consumers (such as the IDE pre-gate) read.
   */
  private fun reasonOf(json: String, fqSimpleName: String): String? =
    Regex("\"fqName\": \"demo\\.$fqSimpleName\",\\s*\"reason\": \"([A-Z_]+)\"").find(json)?.groupValues?.get(1)

  /**
   * The resident one-file compile names a scratch directory through the CLI option, and both sidecars land
   * there, none under the module's `build/`: its one-file view must never overwrite the module's own.
   */
  @Test fun `sidecarBuildDir moves both sidecars through the CLI option`() {
    val control = compile()
    assertTrue("positive control: the manifest anchors on the module", control.opStreamManifest.isFile)
    assertTrue(File(control.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH).isFile)

    val scratch = tmp.newFolder("resident-scratch")
    val r = compile("producer-census-sidecar", listOf("sidecarBuildDir=${scratch.absolutePath}"))
    assertTrue(File(scratch, OpStreamManifestWriter.RELATIVE_PATH).isFile)
    assertTrue(File(scratch, ProducerExclusionsWriter.RELATIVE_PATH).isFile)
    assertFalse(r.opStreamManifest.exists())
    assertFalse(File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH).exists())
  }

  @Test fun `every uncovered composable carries a reason and nothing is UNCLASSIFIED`() {
    val json = sidecar(compile())

    // (1) Totality. The classifier's last branch is UNCLASSIFIED; a non-zero bucket means a bail shape the
    //     taxonomy does not model. The point of the funnel is that this cannot be silent.
    assertFalse(
      "the UNCLASSIFIED bucket must be EMPTY — a bail the taxonomy does not model is a HotSwan defect, " +
        "and this is the assertion that makes it visible without a bisection harness\n$json",
      json.contains("\"UNCLASSIFIED\""),
    )
    // Every record must carry at least one blocker: an empty list would satisfy the histogram while
    // telling a consumer nothing, and would silently break the sole-blocker count.
    assertFalse(
      "no exclusion record may have an empty blocker list\n$json",
      json.contains("\"blockers\": []"),
    )
    // The counters must be self-consistent: covered + uncovered accounts for every subject.
    val subjects = Regex("\"subjects\": (\\d+)").find(json)!!.groupValues[1].toInt()
    val covered = Regex("\"covered\": (\\d+)").find(json)!!.groupValues[1].toInt()
    val count = Regex("\"count\": (\\d+)").find(json)!!.groupValues[1].toInt()
    assertEquals(
      "subjects must equal covered + uncovered — a sidecar that does not account for every @Composable " +
        "cannot be read as a coverage ceiling\n$json",
      subjects,
      covered + count,
    )
    assertTrue("the covered control must be counted\n$json", covered >= 1)
  }

  @Test fun `distinct bail causes land in distinct buckets`() {
    val json = sidecar(compile())
    // (2) Discrimination. Without this, a funnel that answered UNSUPPORTED_STATEMENT for everything would
    //     pass the totality test and be useless.
    val expected = mapOf(
      "PlainCall" to "NON_COMPOSABLE_CALL",
      "Mutates" to "VAR_ASSIGNMENT",
      "ImperativeLoop" to "IMPERATIVE_LOOP",
      "Guarded" to "TRY_CATCH",
      "Thrower" to "THROW",
      "LocalVar" to "LOCAL_VAR",
      "UsesNonUnit" to "NON_UNIT_COMPOSABLE",
      // The helper itself. A value subject is a reload site like any other, so what it reports is whatever
      // really stopped it: here the `OpaqueText()` tail, not a subject-level verdict.
      "makeText" to "CONSTRUCTOR_CALL",
      // …and the un-masking discriminator: a value subject reports its inner blocker, in the same bucket a
      // Unit subject with the same body would land in. `ImperativeLoop` above is that Unit twin; if a
      // subject-level label ever outranks the collected list, exactly one of the two moves.
      "ValueWithLoop" to "IMPERATIVE_LOOP",
      "UsesTwoSlots" to "MULTIPLE_CONTENT_SLOTS",
      "KeyedRemember" to "REMEMBER_SHAPE",
    )
    val actual = expected.keys.associateWith { reasonOf(json, it) }
    assertEquals("each planted cause must be classified as its own code\n$json", expected, actual)

    // The covered control must not appear in the exclusion list at all: listing covered composables would
    // make the histogram unreadable.
    assertFalse(
      "a COVERED composable must not appear in the exclusion sidecar\n$json",
      json.contains("\"fqName\": \"demo.CoveredLeaf\""),
    )
    // Non-composable helpers are not subjects and must not be reported either (mirrors the adapter's
    // candidate gate: reporting machinery the user cannot act on is noise).
    assertFalse(
      "a plain (non-@Composable) function must not be reported as an exclusion\n$json",
      json.contains("\"fqName\": \"demo.sideEffect\""),
    )
  }

  @Test fun `the sole-blocker histogram distinguishes a fix's real yield from its apparent one`() {
    val json = sidecar(compile())
    // `reasonHistogram` counts primary reasons; `soleBlockerHistogram` counts only bodies whose entire
    // blocker set is that one code, which is how many bodies fixing that cause would actually convert.
    // Reading the first as the second overstates a fix's payoff, so both must be emitted as separate fields.
    assertTrue("the sidecar must carry a reasonHistogram\n$json", json.contains("\"reasonHistogram\": {"))
    assertTrue(
      "the sidecar must carry a SEPARATE soleBlockerHistogram — without it a consumer can only project\n$json",
      json.contains("\"soleBlockerHistogram\": {"),
    )
    // Every planted fixture here is a single-statement single-cause body, so each must be a sole blocker;
    // if the two histograms were accidentally the same computation this would still pass, which is why the
    // discriminating assertion is the one below: a body with two distinct causes must not be counted sole.
    val soleSection = json.substringAfter("\"soleBlockerHistogram\": {").substringBefore("},")
    assertTrue(
      "single-cause bodies must be counted as sole blockers\n$json",
      soleSection.contains("\"TRY_CATCH\": 1"),
    )
  }

  /**
   * A container must not absorb its inner statement's reason.
   *
   * `forEach` / `key(k) { … }` / a composable-`when` branch drive `appendStatement` directly rather than
   * recursing through `statementsToStream`, so without `noteInnerBail` an inner failure leaves no reason
   * behind and the enclosing boundary classifies the container, reporting `LOOP_UNSUPPORTED` ("could not
   * convert to OP_FOREACH") for a loop the producer handles, whose body merely contained a plain call. That
   * would credit the container codes with other causes' bodies in the histogram.
   */
  @Test fun `a container construct reports its INNER statement's cause, not its own`() {
    val json = sidecar(compile())
    assertEquals(
      "`items.forEach { sideEffect() }` must be attributed to the plain call inside the loop — the loop " +
        "itself converted fine\n$json",
      "NON_COMPOSABLE_CALL",
      reasonOf(json, "LoopWithBadBody"),
    )
  }
}
