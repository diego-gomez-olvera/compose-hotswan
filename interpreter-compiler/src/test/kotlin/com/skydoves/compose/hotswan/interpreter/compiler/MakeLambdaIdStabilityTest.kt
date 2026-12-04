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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The op-19 lambda id must not embed a source position.** This is the injector half; the producer half is
 * `MakeLambdaIdStabilityTest` in `:interpreter-compiler-pre`.
 *
 * ## Why position matters
 * An id built from the lambda's absolute `startOffset` re-keys every capturing lambda below any earlier edit in
 * the file: the baseline binary registered the factory under the old offset, the reload's op-stream addresses
 * the new one, `isLambdaRegistered` returns false and the enclosing composable's whole stream is refused at
 * install, losing the fast path for code nobody touched.
 *
 * ## Why this test needs the real Compose plugin
 * A capturing non-composable lambda is what Compose's `ComposerLambdaMemoization` wraps in `remember(caps){…}`
 * with the wrapped lambda's own offsets, so which of the pair gets registered is decided by the innermost-wins
 * rule, and only [RealComposeK2Compiler] produces that wrapper at all. Asserting against a stub compile would
 * pin a shape production never sees.
 *
 * ## What is asserted, and against what
 * The subject is production's **actually registered id set**: the generated registrar is loaded and run and
 * `HotSwanLambdaRegistry.registered` read back. For each fixture lambda the test asserts membership under the
 * oracle's independently derived id (the production contact) and then compares identities across two
 * compiles. Two compiles cannot share a work directory, so the `<path>` ingredient unavoidably differs while in
 * reality it is one file; every other ingredient is compared directly, with a witness that `startOffset`
 * really did shift.
 */
class MakeLambdaIdStabilityTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * One file, three variants via three placeholders. Everything under test sits below `EditSite`, so widening
   * `EditSite`'s label shifts every later `startOffset`.
   */
  private val appFileName = "Screen.kt"
  private val template = """
    package demo

    import androidx.compose.runtime.Composable

    var sunk: Int = -1

    fun sink(n: Int) { sunk = n }

    @Composable fun Button(onClick: () -> Unit, label: String) { }

    // The EDIT SITE — earlier in the file than every lambda under test, and not one of them.
    @Composable fun EditSite() { Button(onClick = { sink(1) }, label = "<<LABEL>>") }

    // (1) a CAPTURING lambda — the band the defect actually killed.
    @Composable fun Untouched(id: Int) { Button(onClick = { sink(id)<<EXTRA>> }, label = "Go") }

    // (2) a ZERO-capture lambda — the Stage-1 band, same property.
    @Composable fun UntouchedZeroCap() { Button(onClick = { sink(99) }, label = "Go") }

    // (3) the DUPLICATED pair — byte-identical texts, which must not be registered at all.
    @Composable fun DupeA() { Button(onClick = { sink(<<DUPEA>>) }, label = "Go") }
    @Composable fun DupeB() { Button(onClick = { sink(42) }, label = "Go") }
  """

  /** `dupeA = "42"` makes the pair byte-identical; anything else makes both texts unique. */
  private fun source(label: String = "A", extra: String = "", dupeA: String = "7"): String =
    template.replace("<<LABEL>>", label).replace("<<EXTRA>>", extra).replace("<<DUPEA>>", dupeA)

  /** host declaration -> the capture signature the two halves sign its lambda with. */
  private val subjects = mapOf(
    "Untouched" to "id:kotlin.Int",
    "UntouchedZeroCap" to "",
    "DupeA" to "",
    "DupeB" to "",
  )

  /**
   * Property 1: an edit earlier in the file leaves every untouched lambda's registered identity unchanged,
   * while the position-based ingredient provably moved.
   */
  @Test fun `an edit earlier in the file leaves an untouched lambda's registered id unchanged`() {
    val base = compileVariant("idstab-base", source())
    // 16 extra characters in a different declaration's label: every offset below it shifts by 16.
    val earlier = compileVariant("idstab-earlier", source(label = "AAAAAAAAAAAAAAAAA"))

    for ((host, sig) in subjects) {
      val b = base.subject(host, sig)
      val e = earlier.subject(host, sig)

      // Witness: the edit really did move these lambdas' absolute offsets, so nothing below can pass
      // vacuously on a fixture that happens not to shift.
      assertNotEquals(
        "$host's lambda startOffset must actually SHIFT under the earlier edit, or this test proves nothing",
        b.spanStart,
        e.spanStart,
      )
      // `subject(...)` already asserted that production registered exactly the oracle's id for this
      // compile's own path+text, so equality of the remaining ingredients is equality of the registered id.
      assertEquals("$host is untouched, so its span text must be identical", b.spanText, e.spanText)
      assertEquals(
        "$host is untouched, so its registered op-19 id must survive an edit earlier in the same file (its " +
          "startOffset moved ${b.spanStart} -> ${e.spanStart}, which must not re-key it)",
        b.canonicalId,
        e.canonicalId,
      )
    }
  }

  /** Property 2: editing the lambda itself still moves its own id, so edited code never binds a stale factory. */
  @Test fun `editing a lambda still moves its own registered id, surgically`() {
    val base = compileVariant("idstab-self-base", source())
    val edited = compileVariant("idstab-self-edited", source(extra = "; sink(id)"))

    assertNotEquals(
      "an EDITED lambda must be registered under a DIFFERENT id — the interpreter may never run edited code, " +
        "so the reload has to miss the baseline factory and fall back",
      base.subject("Untouched", "id:kotlin.Int").canonicalId,
      edited.subject("Untouched", "id:kotlin.Int").canonicalId,
    )
    // …and the edit is surgical: the untouched neighbours below it keep their identity.
    for (host in listOf("UntouchedZeroCap", "DupeA", "DupeB")) {
      assertEquals(
        "$host sits BELOW the edited lambda and must keep its registered id",
        base.subject(host, "").canonicalId,
        edited.subject(host, "").canonicalId,
      )
    }
  }

  /**
   * Property 3: two byte-identical lambda texts in one file get distinct ids, through the real Compose
   * lowering. Position is gone from the key, so they would otherwise collide, and byte-identical text does not
   * imply an equivalent compiled body: [ComposableThunkInjector]'s `lambdaCaptureSig` renders a capture's
   * classifier only, and `{}` carries no capture information while standing for any arity. Sharing one
   * baseline factory between two such lambdas would be a silent mis-bind, so each key widens to a window of
   * surrounding text that names one place. The control is the same fixture with the duplicate broken, where
   * both are registered distinctly.
   */
  @Test fun `two byte-identical lambdas in one file get DISTINCT ids via widened windows`() {
    val unique = compileVariant("idstab-dupe-unique", source(dupeA = "7"))
    assertNotEquals(
      "CONTROL: with distinct texts both are registered, distinctly",
      unique.subject("DupeA", "").canonicalId,
      unique.subject("DupeB", "").canonicalId,
    )

    val duplicated = compileVariant("idstab-dupe-identical", source(dupeA = "42"))
    val (startA, textA) = MakeLambdaFingerprintOracle.spanOf(duplicated.src, "DupeA", "Button(")
    val (startB, textB) = MakeLambdaFingerprintOracle.spanOf(duplicated.src, "DupeB", "Button(")
    assertEquals("the fixture's two lambdas must be byte-identical for this test to mean anything", textA, textB)
    assertNotEquals("…and they must genuinely be two different lambdas", startA, startB)
    // The bare text is ambiguous, so the key cannot be it: each must widen to a window naming one place.
    assertFalse(
      "the bare duplicated text must NOT be unique, or this test proves nothing",
      MakeLambdaFingerprintOracle.spanTextIsUniqueInFile(duplicated.src, textA),
    )
    val windowA = MakeLambdaFingerprintOracle.uniqueSpanText(duplicated.src, startA, startA + textA.length)
    val windowB = MakeLambdaFingerprintOracle.uniqueSpanText(duplicated.src, startB, startB + textB.length)
    assertNotNull("DupeA must find a unique window", windowA)
    assertNotNull("DupeB must find a unique window", windowB)
    assertNotEquals("…and the two windows must differ — that is what keeps the ids apart", windowA, windowB)
    // Both are still registered (no coverage lost to the duplicate) and under different ids, so one baseline
    // factory can never be handed to two lambdas whose compiled bodies could differ.
    val idA = MakeLambdaFingerprintOracle.fpString(duplicated.path, windowA!!, "").hashCode()
    val idB = MakeLambdaFingerprintOracle.fpString(duplicated.path, windowB!!, "").hashCode()
    assertNotEquals("the two duplicated lambdas must NOT share an id", idA, idB)
    assertTrue("DupeA must still be registered (ids = ${duplicated.registered})", idA in duplicated.registered)
    assertTrue("DupeB must still be registered (ids = ${duplicated.registered})", idB in duplicated.registered)
    // The neighbours with unique texts are unaffected: widening is per-lambda, not per-file.
    assertEquals(
      "a lambda with a UNIQUE text keeps its id even when another pair in the file is duplicated",
      unique.subject("UntouchedZeroCap", "").canonicalId,
      duplicated.subject("UntouchedZeroCap", "").canonicalId,
    )
  }

  /**
   * The cross-module pin: this module's [MakeLambdaFingerprintOracle] and `:interpreter-compiler-pre`'s
   * `MakeLambdaFingerprintMirror` are independent re-derivations of one formula, so both assert these same
   * values. If either drifts, one of the two modules goes red; this is the only mechanism that can catch a
   * drift between the halves, since neither module depends on the other.
   */
  @Test fun `the fingerprint oracle matches the cross-module golden`() {
    val o = MakeLambdaFingerprintOracle
    assertEquals(o.GOLDEN_SPAN_KEY, o.spanKey(o.GOLDEN_PATH, o.GOLDEN_SPAN_TEXT))
    assertEquals(o.GOLDEN_FP_STRING, o.fpString(o.GOLDEN_PATH, o.GOLDEN_SPAN_TEXT, o.GOLDEN_CAPTURE_SIG))
    // The hashed form too, so a drift in the hashing step cannot hide behind matching strings.
    val end = o.GOLDEN_SPAN_START + o.GOLDEN_SPAN_TEXT.length
    assertEquals(
      o.GOLDEN_FP_ID,
      o.fingerprint(o.GOLDEN_PATH, o.GOLDEN_SRC, o.GOLDEN_SPAN_START, end, o.GOLDEN_CAPTURE_SIG),
    )
    // …and the left-extension itself: a unique span keys as itself, a duplicated one widens until it names one
    // place. Pinning the widened literal is what stops the two modules' extension rules from drifting apart.
    assertEquals(
      o.GOLDEN_SPAN_TEXT,
      o.uniqueSpanText(o.GOLDEN_SRC, o.GOLDEN_SPAN_START, end),
    )
    assertEquals(
      o.GOLDEN_DUP_WIDENED,
      o.uniqueSpanText(o.GOLDEN_SRC, o.GOLDEN_DUP_SPAN_START, o.GOLDEN_SRC.length),
    )
  }

  // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

  /** One compile's registered id set plus the source it was built from. */
  private inner class Variant(val registered: Set<Int>, val path: String, val src: String) {

    fun subject(host: String, captureSig: String): Subject {
      val (start, text) = MakeLambdaFingerprintOracle.spanOf(src, host, "Button(")
      // The production contact: the id must be registered under the shared formula for this compile's own
      // path and text. Everything the stability assertions compare rests on this having held.
      val expected = MakeLambdaFingerprintOracle.fingerprint(path, src, start, start + text.length, captureSig)
      assertTrue(
        "$host's lambda must be registered under the shared fingerprint (wanted $expected, span `$text`, " +
          "sig `$captureSig`); registered ids were $registered",
        expected in registered,
      )
      val window = requireNotNull(MakeLambdaFingerprintOracle.uniqueSpanText(src, start, start + text.length)) {
        "$host has no unique span window"
      }
      return Subject(start, text, MakeLambdaFingerprintOracle.fpString(CANONICAL, window, captureSig).hashCode())
    }
  }

  private inner class Subject(
    val spanStart: Int,
    val spanText: String,
    /** The registered id recomputed against one canonical path, so two temp-dir compiles are comparable. */
    val canonicalId: Int,
  )

  private fun compileVariant(name: String, appSource: String): Variant {
    val workDir = tmp.newFolder(name)
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "app-$name",
      sources = RealComposeK2Compiler.hotswanRuntimeStub + (appFileName to appSource),
      hotswanPluginOptions = listOf("reloadAdapterBlanket=true"),
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val registered = RealComposeK2Compiler.runRegistrarAndCollectLambdas(r).keys.toSet()
    val srcFile = File(File(workDir, "src"), appFileName)
    return Variant(registered, srcFile.absolutePath, srcFile.readText())
  }

  private companion object {
    const val CANONICAL = "/canonical/Screen.kt"
  }
}
