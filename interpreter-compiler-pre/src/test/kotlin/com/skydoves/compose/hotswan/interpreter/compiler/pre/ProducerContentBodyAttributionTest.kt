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
 * What `CONTENT_BODY_UNSUPPORTED` attributes: the caller's own lambda, never the callee's body.
 *
 * Many callers of one shared wrapper composable can carry the same `CONTENT_BODY_UNSUPPORTED` detail string.
 * That does not mean the wrapper's own unconvertible line blocks them all: a registrar-visible callee is
 * never inline-expanded at a call site, so the producer emits an op naming it and converts only the content
 * lambda the caller wrote. The callee's own body cannot reach the caller's verdict; the callers share a
 * detail string because they share a wrapper, not because they share a cause.
 *
 * The same string is reachable from more than one place in `classifyCall`, so the two callers below differ
 * in exactly one variable, what their own lambda body contains, over a byte-identical wrapper whose own body
 * carries an unconvertible constructor call. Under a transitive reading both would be excluded; under the
 * real mechanism only one is.
 */
class ProducerContentBodyAttributionTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * `PreviewBox` is a preview container reduced to its essential parts: public, so `isRegistrarVisible`
   * holds and the call is never inline-expanded; exactly one arity-0 `@Composable` content slot; and an own
   * body whose first statement is an `IrConstructorCall` no `ArgSource` classifier accepts. `Opaque` is
   * generic, so `ctorCallOps` declines it (its unmarked, non-generic twin converts).
   */
  private val fixture = """
    package demo

    import androidx.compose.runtime.Composable

    @Composable fun Label(text: String) { }
    fun sideEffect(): Any = Unit

    class Opaque<T>(val n: T)

    // The WRAPPER. Its own body does not convert, and the constructor call is its sole blocker, as a
    // `coil3.ColorImage(…)` is in a real-world preview container.
    @Composable fun PreviewBox(content: @Composable () -> Unit) {
      Opaque(1)
      content()
    }

    // Caller A: a trivially convertible lambda body over that same broken wrapper.
    @Composable fun CallerSimple() { PreviewBox { Label("hi") } }

    // Caller B: the identical call. The ONLY difference is that its own lambda body carries a plain call.
    @Composable fun CallerOwnBlocker() { PreviewBox { sideEffect() } }

    // An arity-3 content slot: genuinely past every encoding, so it IS a CONTENT_ARITY refusal and its
    // message is the one under test.
    @Composable fun Wide3(content: @Composable (Int, Int, Int) -> Unit) { content(1, 2, 3) }
    @Composable fun CallerWide3() { Wide3 { _, _, _ -> Label("w") } }
  """

  private fun sidecar(): String {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder("content-body-attribution"),
      moduleName = "pre-content-body-attribution",
      sources = mapOf("Screen.kt" to fixture),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val f = File(r.moduleBuildDir, ProducerExclusionsWriter.RELATIVE_PATH)
    assertTrue("the producer exclusion sidecar must be written to $f", f.isFile)
    return f.readText()
  }

  private fun reasonOf(json: String, simpleName: String): String? =
    Regex("\"fqName\": \"demo\\.$simpleName\",\\s*\"reason\": \"([A-Z_]+)\"").find(json)?.groupValues?.get(1)

  /**
   * The discriminator. `CallerSimple` must be covered even though the wrapper it calls is not, and
   * `CallerOwnBlocker` must be excluded for the cause it contains.
   */
  @Test fun `a caller of an unconvertible wrapper is covered when its OWN lambda body converts`() {
    val json = sidecar()

    // The wrapper is uncovered for its own constructor call. Without this control a producer that had
    // silently covered everything would satisfy the assertion below for entirely the wrong reason.
    assertEquals(
      "the wrapper's own body must bail at the constructor call. If this is not CONSTRUCTOR_CALL the " +
        "fixture no longer reproduces the shape it was written for\n$json",
      "CONSTRUCTOR_CALL",
      reasonOf(json, "PreviewBox"),
    )

    // The wrapper's refusal must name the gate that fired, not a missing feature: `ctorCallOps` exists, so a
    // message claiming the ladder has no constructor classifier would misdirect anyone reading the
    // exclusions. A message is code that ages, so it gets an assertion like any other behaviour.
    val detail = Regex("\"fqName\": \"demo\\.PreviewBox\",.*?\"detail\": \"(.*?)\"", RegexOption.DOT_MATCHES_ALL)
      .find(json)?.groupValues?.get(1).orEmpty()
    assertTrue(
      "the refusal must name the gate that fired (here the class being generic), not claim the ladder has no " +
        "constructor classifier at all. It has had one since `ctorCallOps` existed\n$detail",
      detail.contains("GENERIC"),
    )
    assertFalse(
      "the withdrawn sentence must not come back\n$detail",
      detail.contains("no classifier in the ArgSource ladder"),
    )

    // …and its caller is covered anyway: the callee's own blocker does not propagate, so fixing it returns
    // the callee alone.
    assertFalse(
      "a caller whose own content lambda converts must NOT be excluded merely because the wrapper it calls " +
        "is uncovered. A registrar-visible callee is not inlined, so its body is not the caller's problem. " +
        "If this fails, CONTENT_BODY_UNSUPPORTED really is transitive and such previews are " +
        "reclaimable only through the constructor path\n$json",
      json.contains("\"fqName\": \"demo.CallerSimple\""),
    )

    // The twin, differing in exactly one variable: its own body carries the blocker, and now it is excluded.
    // It is attributed to the inner cause, not to CONTENT_BODY_UNSUPPORTED, because a content body that is
    // actually walked leaves a `noteInnerBail` record and that record outranks the container's own label
    // (the property `ProducerExclusionCensusTest` pins for `forEach`).
    //
    // That outranking keeps the code readable: a body that fails during the walk reports the code it failed
    // at, so a bare `CONTENT_BODY_UNSUPPORTED` with no inner code means the body was never walked at all and
    // the refusal is at the content-lambda shape level rather than anywhere inside it.
    assertEquals(
      "a caller whose own lambda body IS walked must report the code it failed at, so that a bare " +
        "CONTENT_BODY_UNSUPPORTED remains a reliable signal that the body was never walked\n$json",
      "NON_COMPOSABLE_CALL",
      reasonOf(json, "CallerOwnBlocker"),
    )

    // The arity message must agree with the converter. `appendContentCall` bails on `contentArity !in 0..2`
    // (arity 2 rides op-40), so the message must name every arity that converts. A diagnostic that disagrees
    // with the code it describes gets read as a design bound.
    val wideDetail = Regex("\"fqName\": \"demo\\.CallerWide3\",.*?\"detail\": \"(.*?)\"", RegexOption.DOT_MATCHES_ALL)
      .find(json)?.groupValues?.get(1).orEmpty()
    assertEquals(
      "an arity-3 content slot is a real CONTENT_ARITY refusal\n$json",
      "CONTENT_ARITY",
      reasonOf(json, "CallerWide3"),
    )
    assertTrue(
      "the arity message must name every arity that converts, op-40 included\n$wideDetail",
      wideDetail.contains("2 (op-40)"),
    )
    assertFalse(
      "the withdrawn bound must not come back: arity 2 converts\n$wideDetail",
      wideDetail.contains("only 0 (op-6) and 1 (op-18) convert"),
    )

    // Set equality over the whole exclusion list, not membership: with only the assertions above, a shape
    // silently falling out of scope would make every one of them vacuous and nothing would go red.
    assertEquals(
      "the exclusion sidecar must account for all six subjects, and exactly two of them are covered. `Wide3` is " +
        "excluded on its own account (it invokes its content lambda directly), which is why adding an " +
        "arity fixture moved `count` and not `covered`\n$json",
      "subjects=6 covered=2 count=4",
      Regex("\"subjects\": (\\d+),\\s*\"covered\": (\\d+),\\s*\"count\": (\\d+)").find(json)
        ?.let { "subjects=${it.groupValues[1]} covered=${it.groupValues[2]} count=${it.groupValues[3]}" },
    )
    assertEquals(
      "the excluded set must be exactly the wrapper and the caller that carries its own blocker\n$json",
      listOf("demo.CallerOwnBlocker", "demo.CallerWide3", "demo.PreviewBox", "demo.Wide3"),
      // `[A-Za-z0-9_]+`, not `[A-Za-z]+`: an extractor that drops fqNames containing a digit (`Wide3`) would
      // turn this set-equality check back into a membership check.
      Regex("\"fqName\": \"(demo\\.[A-Za-z0-9_]+)\"").findAll(json).map { it.groupValues[1] }.toList().sorted(),
    )
  }
}
