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
 * `NON_COMPOSABLE_CALL` must name the deepest cause, not the outermost callee.
 *
 * A flat detail ("`X(…)` is a plain (non-@Composable) call, a side effect the op-stream cannot reproduce")
 * names whichever frame the ladder happened to stop on. For an `isKeyboardOpen`-style read it would record
 * `androidx.compose.runtime.State.<get-value>(…)`, and every clause of that is wrong: reading a `State` is
 * not a side effect, and `stateValueGetterHopOps` has a dedicated hop for it whose allowlist contains
 * `androidx.compose.runtime.State`. What refused was the hop's receiver, silently.
 *
 * A histogram grouped on a flat string ranks causes by symptom. These tests pin the decomposition on shapes
 * whose real cause is known by construction, and pin the two places where naming the true cause means not
 * naming the nearest failing thing.
 */
class ProducerPlainCallDeepCauseTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  private val fixture = """
    package demo
    import androidx.compose.runtime.Composable

    @Composable fun Text(text: String) {}

    class Box(val value: Int)
    fun boxOf(items: Set<String>): Box = Box(items.size)
    fun consumeSet(items: Set<String>): String = items.first()

    // (1) A REAL-WORLD SHAPE, reduced. The outer frame is the property getter `Box.<get-value>`; the real
    //     wall is the SPREAD several frames below it, inside the receiver. A `return <chain>.value` tail
    //     is the exact position an `isKeyboardOpen`-style helper bails in, and one a `val`-only check misses.
    @Composable fun ReturnReceiverBlocker(arr: Array<String>): Int {
      return boxOf(setOf(*arr)).value
    }

    // (2) STATEMENT position, an ARGUMENT is the blocker. `consumeSet` IS admitted by the auto-factory
    //     guard (public, stable `String` return, no lambda), so the encoding — i.e. the argument — is
    //     genuinely what refused, and the descent is the right answer here.
    @Composable fun StatementArgBlocker(arr: Array<String>) {
      consumeSet(setOf(*arr))
    }

    // (3) THE DISCRIMINATOR. `reifiedWith` is inline with a REIFIED type parameter, which the auto-factory
    //     guard refuses OUTRIGHT — before any argument is encoded. Its lambda is also unpushable, so a
    //     parts-first describer reports the lambda and a reader sizes a "push lambdas" fix that would
    //     convert this body by zero. The frame must win.
    //
    //     The property under test is the ORDERING (frame before parts), not the callee, so the callee is
    //     one the same gate refuses: `repeat` has an encoding of its own (`OP_REPEAT`, op-49) and inline
    //     functions taking lambdas are admitted, so a reified one stands in.
    inline fun <reified T> reifiedWith(v: T, block: T.() -> Unit) { v.block() }
    @Composable fun FrameRefusedBeforeArgs() {
      reifiedWith(2) { }
    }

    // (4) THE UNIT WAIVER. A statement-position call waives the Unit refusal AND the stability gate
    //     (`isAutoRegisterableFactory(allowUnitReturn = true)`), so what really refuses a private Unit
    //     callee is VISIBILITY. A describer reusing the value-side one blames "it returns Unit".
    // A Unit callee refused by a real gate (its vararg). A private one would not do: a file-private callee
    // is registrable from its own file.
    fun beep(vararg times: Int) { }
    @Composable fun UnitWaiverBlocker() { beep() }

    // (5) An unstable return IS a real gate in both positions, and must still be named as one.
    fun unstable(n: Int): Any = n
    @Composable fun UnstableReturnBlocker() { unstable(1) }

    // (6) The `val` position, which had a patch of its own. It must report ONE deepest cause, not two.
    @Composable fun ValInitBlocker(arr: Array<String>) {
      val label = consumeSet(setOf(*arr))
      Text(label)
    }

    // (7) A body that converts, in the same compile as all of the above: the probes must leave no residue.
    @Composable fun Converts() { Text("ok") }
  """

  private fun sidecarJson(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("plain-call-deep-cause"),
      moduleName = "pre-plain-call-deep-cause",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      // The fixture calls `with`/`setOf` (inline stdlib), which needs the JVM 11 target.
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val f = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH)
    assertTrue(
      "the producer exclusion sidecar must be written to $f; messages: ${r.messages.joinToString("\n")}",
      f.isFile,
    )
    return f.readText()
  }

  /** The recorded text for [simpleName]. A plain text probe, as in the argument deep-cause test. */
  private fun detailsOf(json: String, simpleName: String): String {
    val at = json.indexOf("\"fqName\": \"demo.$simpleName\"")
    assertTrue("no record for demo.$simpleName in the sidecar", at >= 0)
    val next = json.indexOf("\"fqName\": \"demo.", at + 1)
    return if (next < 0) json.substring(at) else json.substring(at, next)
  }

  /**
   * [simpleName]'s recorded blockers as `reason to detail`. The record-level `detail` repeats the primary
   * blocker verbatim, and a body routinely carries several blockers (the documented rewind cascade), so a
   * probe over the whole record double-counts, which is what one of these tests measures.
   */
  private fun blockersOf(json: String, simpleName: String): List<Pair<String, String>> {
    val blockers = detailsOf(json, simpleName).substringAfter("\"blockers\": [")
    return Regex("\\{\"reason\": \"([A-Z_]+)\", \"detail\": \"(.*?)\", \"line\":")
      .findAll(blockers).map { it.groupValues[1] to it.groupValues[2] }.toList()
  }

  /** The "deepest cause" clause of [simpleName]'s plain-call blocker. */
  private fun deepCauseOf(json: String, simpleName: String): String {
    val plain = blockersOf(json, simpleName).single { it.first == "NON_COMPOSABLE_CALL" }.second
    return Regex("deepest cause: (.*)").find(plain)?.groupValues?.get(1)?.trim()
      ?: error("no deepest cause recorded for $simpleName; got: $plain")
  }

  @Test
  fun `a tail return whose RECEIVER is the blocker names the receiver, not the getter it hangs on`() {
    val d = detailsOf(sidecarJson(), "ReturnReceiverBlocker")
    assertTrue("the bail must still be filed as NON_COMPOSABLE_CALL; got: $d", d.contains("NON_COMPOSABLE_CALL"))
    assertTrue("the outermost frame is still named, as context; got: $d", d.contains("<get-value>"))
    assertTrue(
      "…but the recorded CAUSE must be the receiver, which is what an accessor's read hop pushes first; " +
        "got: $d",
      d.contains("deepest cause: its receiver did not push"),
    )
    assertTrue(
      "…and the descent must reach the SPREAD, several frames below the receiver — stopping at the " +
        "receiver call would be the same conflation one level down; got: $d",
      d.contains("vararg"),
    )
  }

  @Test
  fun `a statement call whose ARGUMENT is the blocker names the argument`() {
    val d = detailsOf(sidecarJson(), "StatementArgBlocker")
    assertTrue(
      "an admitted callee's refusal really is its argument encoding, and the argument must be named; got: $d",
      d.contains("deepest cause: argument `items` did not push"),
    )
    assertTrue("…down to the spread itself; got: $d", d.contains("vararg"))
  }

  @Test
  fun `a callee the admission guard refuses outright is named BEFORE its unpushable lambda`() {
    // The ordering argument. `reifiedWith(2) { }` has a lambda and a frame the guard refuses; only the frame
    // is actionable. A parts-first describer passes every other test in this class and fails this one.
    val d = detailsOf(sidecarJson(), "FrameRefusedBeforeArgs")
    assertTrue(
      "the frame must be named as refused BEFORE the arguments; got: $d",
      d.contains("refused BEFORE its arguments are ever encoded"),
    )
    assertTrue(
      "…and by the gate that really fires: inline with a reified type parameter; got: $d",
      d.contains("inline with a reified type parameter"),
    )
    assertFalse(
      "the lambda is a symptom here — making lambdas pushable converts this body by zero; got: $d",
      d.contains("lambda literal"),
    )
  }

  @Test
  fun `a Unit callee refused by a real gate is blamed on that gate, not on returning Unit`() {
    // The statement-position route waives the Unit refusal (`allowUnitReturn`), so blaming Unit names a
    // gate this route does not have. An implementation that reuses the value-side `calleeEncodingRefusal`
    // fails here.
    val d = detailsOf(sidecarJson(), "UnitWaiverBlocker")
    assertTrue("the gate that really refuses it; got: $d", d.contains("VARARG"))
    assertFalse(
      "the Unit refusal is waived for a statement-position call and must not be reported; got: $d",
      d.contains("returns Unit"),
    )
  }

  @Test
  fun `an unstable return is still named, so the waiver did not swallow a real gate`() {
    val d = detailsOf(sidecarJson(), "UnstableReturnBlocker")
    assertTrue(
      "a non-Unit return keeps the stability gate in both positions; got: $d",
      d.contains("carries no @Stable/@Immutable contract"),
    )
  }

  @Test
  fun `a val initializer reports exactly one deepest cause, not two`() {
    // Only one "deepest cause" may be appended. The descent lives in the one place all three positions pass
    // through, so a second copy would only double the message.
    val plain = blockersOf(sidecarJson(), "ValInitBlocker").single { it.first == "NON_COMPOSABLE_CALL" }.second
    assertEquals(
      "exactly one deepest cause may be recorded against the plain-call blocker; got: $plain",
      1,
      Regex("deepest cause:").findAll(plain).count(),
    )
    assertTrue("…and it must still be the real one; got: $plain", plain.contains("vararg"))
  }

  @Test
  fun `every plain-call bail carries a deepest cause and they are not one shared label`() {
    // Each bail must carry its own cause; identical labels would make a histogram rank this bucket by
    // symptom.
    val json = sidecarJson()
    val names = listOf(
      "ReturnReceiverBlocker",
      "StatementArgBlocker",
      "FrameRefusedBeforeArgs",
      "UnitWaiverBlocker",
      "UnstableReturnBlocker",
    )
    val causes = names.map { deepCauseOf(json, it) }
    assertTrue("none may be blank; got: $causes", causes.all { it.isNotBlank() })
    assertEquals("the five causes must be DISTINCT; got: $causes", 5, causes.toSet().size)
    assertFalse(
      "and none may be the honest-but-uninformative fallback: these are all determinable; got: $causes",
      causes.any { it.contains("could not be determined") },
    )
  }

  @Test
  fun `the probe leaks no staged op into a body that converts`() {
    // `stackablePushOps` stages ops as a side effect and this diagnosis probes it. `classifyBail` is also
    // reached from `noteInnerBail`, on nested conversions that can still recover and ship a model, so a
    // leaked staged op would corrupt a published stream. The observable proof here is that a converting body
    // in the same compile stays covered and unrecorded; `ProducerDiagnosisParityTest` is the structural pin.
    val json = sidecarJson()
    assertFalse(
      "a covered declaration must not appear in the EXCLUSION sidecar at all; got: $json",
      json.contains("\"fqName\": \"demo.Converts\""),
    )
    assertFalse(
      "nor may the leaf \u0060Text\u0060, the other converting body in the same compile; got: $json",
      json.contains("\"fqName\": \"demo.Text\""),
    )
    assertTrue("…and both converting bodies must be counted as covered; got: $json", json.contains("\"covered\": 2"))
  }
}
