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

import com.skydoves.compose.hotswan.analyzer.LiteralPatchRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The literal-patch admission oracle: both halves, one JVM, one corpus.
 *
 * Two independent components decide which constants are literal-patchable, and they must agree:
 *
 *  - [LiteralWrapTransformer] (this module) is the authority. It runs on the real, Compose-lowered IR and is
 *    the only thing that ever emits an `Interpreter.literalXxx(key, default)` site. A key it did not emit does
 *    not exist.
 *  - `LiteralPatchRules` (`:plugin`) restates that decision over text, so the IDE's literal fast path never
 *    offers a key nothing backs. It is compiled into this test's source set (see this module's
 *    `copyLiteralPatchRulesMirror`), because the two production modules cannot share a dependency: `:plugin`
 *    is an IntelliJ plugin and must not drag in kotlin-compiler-embeddable.
 *
 * `LiteralPatchContractTest` (in `:plugin`) pins the two rule tables against each other by reading this
 * module's source. That catches a renamed constant; it cannot catch a rule the mirror implements differently,
 * and it is blind to a third party rewriting the IR between them. This test runs the real compile and diffs
 * the keys it actually emitted against the mirror's verdict at the same offsets.
 *
 * ### Why the two directions are not symmetric
 *
 * - mirror rejects what the compiler wrapped: an unnecessary Gradle reload. Slow, correct.
 * - mirror accepts what the compiler did not wrap: a phantom key. On Android `Interpreter.applyLiteralPatch`
 *   returns `typedValues.size` (the count it merged, not the count that names a wrapper), so
 *   `HotSwanService`'s `applied >= changes.size` gate passes, the IDE logs "literal hot reload" and never
 *   runs the fallback. Fast, wrong, silent. (The iOS runtime counts only keys with a registered `literalXxx`
 *   reader, so the same phantom is an honest partial there and falls back.)
 *
 * So [Verdict.IDE_ONLY] is a defect class and [Verdict.COMPILER_ONLY] is a missed optimisation, the latter
 * only where no key manifest is present, since `LiteralDiffAnalyzer` lets a manifest that names the key
 * outrank this scan. Both are pinned, because a table that only pinned the failures would let a fix regress
 * unnoticed.
 *
 * ### The one divergence this test records rather than fixes
 *
 * Compose's own `ComposerLambdaMemoization` rewrites every non-composable lambda literal written inside a
 * `@Composable` body into a `remember`/`Composer.cache` wrapper, capturing or not, named argument or trailing,
 * composable callee or not (rows S13/S14/S16/S17/S18 below all read `compiler=false`). The transformer's
 * `insideRememberInit` counter then refuses everything inside it. The mirror cannot mirror that: in text,
 * `Column { Text("hi") }` and `press { log("hi") }` are the same shape, and only whether the callee's
 * parameter is `@Composable`-typed separates them, a resolution question. Rejecting all lambdas would reject
 * `Column { Text("hi") }`, i.e. essentially the whole feature.
 *
 * The real fix belongs on the compiler side: `insideRememberInit` exists because a value computed in a
 * remember calculation is cached and would never re-read a patch. That reasoning does not apply to a literal
 * inside a lambda the remember merely caches: the closure is cached, but its body (and so the `literalXxx`
 * read) runs on every invocation. Widening the transformer changes shipped bytecode and needs a device e2e,
 * so the divergence is recorded here as [Verdict.IDE_ONLY] so it cannot grow or silently change shape.
 */
class RealComposeLiteralWrapParityTest {

  @get:Rule val tmp = TemporaryFolder()

  /**
   * The transformer resolves `Interpreter.literalXxx` through `pluginContext.referenceFunctions` and no-ops
   * entirely when it cannot (`available`), so the corpus must carry a resolvable `Interpreter`. The parameter
   * names are load-bearing: `buildLookupCall` binds `key` and `default` by name.
   */
  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime

    object Interpreter {
      fun literalString(key: String, default: String): String = default
      fun literalInt(key: String, default: Int): Int = default
      fun literalLong(key: String, default: Long): Long = default
      fun literalFloat(key: String, default: Float): Float = default
      fun literalDouble(key: String, default: Double): Double = default
    }
  """.trimIndent()

  /**
   * One shape per admission rule. Every literal carries a unique needle so the test can name the exact
   * character offset both halves are asked about, the same offset the IDE would put in the patch key.
   */
  private val corpus = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.LaunchedEffect
    import androidx.compose.runtime.mutableStateOf
    import androidx.compose.runtime.remember

    annotation class Tag(val label: String, val weight: Int)

    val topLevel: String = "S1_toplevel"

    // A top-level constant `val` that IS read from a composable. Both halves must answer for it: a
    // constant that is declared but never read does not exercise the shape a real editing session
    // spends most of its time on.
    val readToken: Int = 4290
    @Composable fun STok() { sink(readToken) }

    @Composable fun S2() { sink("S2_plain"); sink(4202) }

    @Composable fun S3() { sink(0); sink(1); sink(true); sink('c'); sink(4203) }

    @Composable fun S4() { sink(remember { "S4_inline_remember" }) }

    @Composable fun S5() {
      val v = remember {
        "S5_multiline_remember"
      }
      sink(v)
    }

    @Composable fun S6(k: Int) {
      val v = remember(k) {
        "S6_keyed_remember"
      }
      sink(v)
    }

    @Composable fun S7() {
      val v = remember<String> {
        "S7_typearg_remember"
      }
      sink(v)
    }

    @Composable fun S8() {
      val v = mutableStateOf<String>("S8_typearg_mutableStateOf")
      sink(v.value)
    }

    @Tag(label = "S9_annotation_arg", weight = 4209)
    @Composable fun S9() { sink("S9_body") }

    fun S10() { host { sink("S10_composable_lambda_in_plain_fun") } }

    @Composable fun S11(label: String = "S11_default_arg") { sink(label) }

    @Composable fun S12() = sink("S12_expression_body")

    @Composable fun S13() { press { sink("S13_noncapturing_lambda") } }

    @Composable fun S14(id: Int) { press { sink(id); sink("S14_capturing_lambda") } }

    @Composable fun S15() {
      Wrapper {
        sink("S15_composable_content_lambda")
      }
    }

    @Composable fun S16() { press(onClick = { sink("S16_named_arg_lambda") }) }

    @Composable fun S17() { val f = { sink("S17_local_val_lambda") }; f() }

    @Composable fun S18() { runIt { sink("S18_lambda_to_plain_fun") } }

    @Composable fun S19(k: Int) {
      val f = remember(k) { { sink("S19_lambda_inside_remember") } }
      f()
    }

    @Composable fun S20() { Wrapper(content = { sink("S20_named_composable_lambda") }) }

    @Composable fun S21() {
      val f = remember<() -> Unit> { { sink("S21_fn_typearg_remember") } }
      f()
    }

    @Composable fun S22() { LaunchedEffect(Unit) { sink("S22_effect_block") } }

    @Composable fun S23() { LaunchedEffect("S23_effect_key") { sink(2323) } }

    fun sink(v: Any?) { }
    fun runIt(body: () -> Unit) { body() }
    fun host(content: @Composable () -> Unit) { }
    @Composable fun press(onClick: () -> Unit) { onClick() }
    @Composable fun Wrapper(content: @Composable () -> Unit) { content() }
  """.trimIndent()

  private enum class Verdict {
    /** Both halves admit it: the literal fast path works and is correct. */
    AGREE_WRAP,

    /** Neither admits it: the edit takes the Gradle reload, correctly. */
    AGREE_SKIP,

    /** The compiler wrapped it, the mirror refuses: an unnecessary full reload. Slow, correct. */
    COMPILER_ONLY,

    /** The mirror would offer a key the compiler never wrapped: silent stale on Android. */
    IDE_ONLY,
  }

  private data class Shape(
    val id: String,
    val needle: String,
    val expected: Verdict,
    val note: String,
  )

  private val shapes = listOf(
    // Compiler-only, and not because anything reads it. A top-level property's own getter is a read site
    // (its body is a `getstatic` on the backing field), so the initialiser is wrapped once, there, even when
    // no call site exists. That is what lets a separately compiled module see a patch at all
    // (`TopLevelConstValGetterShapeTest`). The IDE half refuses the line via `TOP_LEVEL_PROPERTY_PATTERN`
    // unless a manifest names the key, which is the reconciliation.
    Shape("S1", "\"S1_toplevel\"", Verdict.COMPILER_ONLY, "top-level property initializer, NEVER read"),
    // Compiler-only by construction: the compiler inlines a cheap top-level `val` at its read site and stamps a
    // key there, while the scanner sees `Ident(4290)` at file scope and cannot tell it from
    // `val n = compute(4290)`; the rule is the resolved callee's return type, and no char walk reaches that.
    // The manifest is what admits it (see `LiteralDiffAnalyzer`'s admission block); the IDE additionally
    // refuses this line via `TOP_LEVEL_PROPERTY_PATTERN`, a separate gate with its own `<clinit>` rationale
    // (see `LiteralDiffAnalyzerTest`'s pinning test).
    Shape("STok", "4290", Verdict.COMPILER_ONLY, "top-level constant val READ from a composable"),
    Shape("S2s", "\"S2_plain\"", Verdict.AGREE_WRAP, "plain composable body, String"),
    Shape("S2i", "4202", Verdict.AGREE_WRAP, "plain composable body, Int"),
    Shape("S3zero", "sink(0)", Verdict.AGREE_SKIP, "trivial Int 0"),
    Shape("S3one", "sink(1)", Verdict.AGREE_SKIP, "trivial Int 1"),
    Shape("S3bool", "true", Verdict.AGREE_SKIP, "Boolean"),
    Shape("S3i", "4203", Verdict.AGREE_WRAP, "non-trivial Int beside the trivials"),
    Shape("S4", "\"S4_inline_remember\"", Verdict.AGREE_SKIP, "single-line remember { }"),
    Shape("S5", "\"S5_multiline_remember\"", Verdict.AGREE_SKIP, "multi-line remember { }"),
    Shape("S6", "\"S6_keyed_remember\"", Verdict.AGREE_SKIP, "remember(k) { } trailing lambda"),
    Shape("S7", "\"S7_typearg_remember\"", Verdict.AGREE_SKIP, "remember<T> { } — explicit type argument"),
    Shape(
      "S8",
      "\"S8_typearg_mutableStateOf\"",
      Verdict.AGREE_SKIP,
      "mutableStateOf<T>(…) — explicit type argument",
    ),
    Shape("S9a", "\"S9_annotation_arg\"", Verdict.AGREE_SKIP, "annotation argument, String"),
    Shape("S9w", "4209", Verdict.AGREE_SKIP, "annotation argument, Int"),
    Shape("S9b", "\"S9_body\"", Verdict.AGREE_WRAP, "body of an annotated composable"),
    Shape(
      "S10",
      "\"S10_composable_lambda_in_plain_fun\"",
      Verdict.COMPILER_ONLY,
      "composable lambda inside a PLAIN fun — the `setContent { }` shape",
    ),
    Shape(
      "S11",
      "\"S11_default_arg\"",
      Verdict.COMPILER_ONLY,
      "composable default parameter value",
    ),
    Shape("S12", "\"S12_expression_body\"", Verdict.AGREE_WRAP, "expression-bodied composable"),
    Shape(
      "S13",
      "\"S13_noncapturing_lambda\"",
      Verdict.IDE_ONLY,
      "non-capturing plain lambda in a composable — Compose-memoized",
    ),
    Shape(
      "S14",
      "\"S14_capturing_lambda\"",
      Verdict.IDE_ONLY,
      "capturing plain lambda in a composable — Compose-memoized",
    ),
    Shape(
      "S15",
      "\"S15_composable_content_lambda\"",
      Verdict.AGREE_WRAP,
      "composable content lambda — where nearly every real literal lives",
    ),
    Shape(
      "S16",
      "\"S16_named_arg_lambda\"",
      Verdict.IDE_ONLY,
      "plain lambda as a NAMED argument (`onClick = { }`) — Compose-memoized",
    ),
    Shape(
      "S17",
      "\"S17_local_val_lambda\"",
      Verdict.IDE_ONLY,
      "plain lambda bound to a local val — Compose-memoized",
    ),
    Shape(
      "S18",
      "\"S18_lambda_to_plain_fun\"",
      Verdict.IDE_ONLY,
      "plain lambda passed to a NON-composable fun — Compose-memoized anyway",
    ),
    Shape(
      "S19",
      "\"S19_lambda_inside_remember\"",
      Verdict.AGREE_SKIP,
      "lambda VALUE produced by a user remember(k) { }",
    ),
    Shape(
      "S20",
      "\"S20_named_composable_lambda\"",
      Verdict.AGREE_WRAP,
      "composable lambda as a NAMED argument",
    ),
    Shape(
      "S21",
      "\"S21_fn_typearg_remember\"",
      Verdict.AGREE_SKIP,
      "remember<() -> Unit> { } — a type argument carrying its OWN parens",
    ),
    // An effect's block runs once per launch, so the compiler never wraps it (here Compose's lambda memoization
    // refuses it first; on Kotlin/Native a capture-free block is not memoized and the effect rule does).
    Shape("S22", "\"S22_effect_block\"", Verdict.AGREE_SKIP, "literal inside a LaunchedEffect block"),
    // The key is wrapped (it is read every composition), but text cannot tell a key from a block passed inside the
    // parentheses, so the mirror refuses the whole call: a full reload where no manifest decides.
    Shape("S23", "\"S23_effect_key\"", Verdict.COMPILER_ONLY, "literal KEY of a LaunchedEffect"),
  )

  @Test fun `the IDE mirror never admits a literal the real compile left unwrapped`() {
    val measured = measure()

    val ideOnly = measured.filter { it.value == Verdict.IDE_ONLY }.keys.sorted()
    val expectedIdeOnly = shapes.filter { it.expected == Verdict.IDE_ONLY }.map { it.id }.sorted()
    assertEquals(
      "The set of shapes the IDE would offer a key for but the compiler never wrapped has CHANGED.\n" +
        "A new entry is a SILENT STALE: `Interpreter.applyLiteralPatch` counts a phantom key as applied, " +
        "`HotSwanService` sees `applied >= changes.size`, logs \"literal hot reload\" and skips the Gradle " +
        "fallback — the user's edit never reaches the screen.\n" +
        "A removed entry means a known divergence was closed: delete its row's IDE_ONLY expectation.\n" +
        table(measured),
      expectedIdeOnly,
      ideOnly,
    )
  }

  @Test fun `the whole admission table matches, in both directions`() {
    val measured = measure()
    val expected = shapes.associate { it.id to it.expected }
    assertEquals(
      "The compiler↔mirror admission table drifted. COMPILER_ONLY rows cost an unnecessary full reload " +
        "(slow, correct); IDE_ONLY rows are silent stales. Either way the two halves must be reconciled " +
        "deliberately, not by editing this table.\n" + table(measured),
      expected,
      measured,
    )
  }

  /** Compile the corpus for real, then classify every shape by asking both halves about its offset. */
  private fun measure(): Map<String, Verdict> {
    val workDir = tmp.newFolder("literal-parity")
    val r = RealComposeK2Compiler.compile(
      workDir = workDir,
      moduleName = "literalparity",
      sources = mapOf("Interpreter.kt" to interpreterStub, "Corpus.kt" to corpus),
      hotswanPluginOptions = listOf("literalPatching=true"),
      jvmTarget = "11",
    )
    assertTrue("the corpus must compile: ${r.errors}", r.exitOk)

    val wrapped = wrappedOffsets(r.classesDir, CORPUS_FILE)
    // Non-vacuity: if the transformer no-opped (an unresolvable `Interpreter`, a dropped `literalPatching`
    // option, a plugin-order regression) every row would read `compiler=false` and the table would still be
    // "consistent", an all-negative green. Pin the positive control.
    assertTrue(
      "no `Interpreter.literalXxx` site was emitted at all — the literal-wrap pass did not run, and every " +
        "assertion in this class is vacuous. Check `literalPatching=true`, the `Interpreter` stub, and the " +
        "Compose→hotswan plugin order.",
      wrapped.isNotEmpty(),
    )

    val offsets = requireNotNull(LiteralPatchRules.scan(corpus)) {
      "the mirror failed the corpus CLOSED (unbalanced scan). Every literal edit in a file it cannot scan " +
        "falls back to a full reload, so this is a correctness-preserving failure — but it makes the whole " +
        "table vacuous, so it is an error here."
    }

    // `associate` keeps the last entry for a duplicate key, so a shape added with an id another shape already
    // uses would be silently dropped and never checked while the suite stays green. Refuse instead.
    require(shapes.map { it.id }.toSet().size == shapes.size) {
      "duplicate shape id(s): " + shapes.map { it.id }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    }
    return shapes.associate { s ->
      val at = corpus.indexOf(s.needle)
      require(at >= 0) { "needle ${s.needle} not found for ${s.id}" }
      require(corpus.indexOf(s.needle, at + 1) < 0) { "needle ${s.needle} is not unique (${s.id})" }
      // `sink(0)` / `sink(1)` needle the call so the digit is unique; the literal starts after the paren.
      val literalAt = if (s.needle.startsWith("sink(")) at + "sink(".length else at

      val compiler = literalAt in wrapped
      // The full IDE admission, not just `scan`: `LiteralDiffAnalyzer.findLiteralDiffs` refuses a
      // non-wrappable type and a trivial 0/1 before it ever asks `scan` about the offset.
      val raw = s.needle.trim('"').removePrefix("sink(").removeSuffix(")")
      val type = when {
        s.needle.startsWith("\"") -> "string"
        raw == "true" || raw == "false" -> "boolean"
        else -> "int"
      }
      val ide = offsets.isPatchable(literalAt) &&
        LiteralPatchRules.isWrappableType(type) &&
        !LiteralPatchRules.isTrivialConstant(type, raw)

      s.id to when {
        compiler && ide -> Verdict.AGREE_WRAP
        !compiler && !ide -> Verdict.AGREE_SKIP
        compiler -> Verdict.COMPILER_ONLY
        else -> Verdict.IDE_ONLY
      }
    }
  }

  private fun table(measured: Map<String, Verdict>): String = buildString {
    appendLine("shape    expected        measured        note")
    for (s in shapes) {
      val got = measured[s.id]
      val flag = if (got == s.expected) "  " else "→ "
      appendLine("$flag%-7s %-15s %-15s %s".format(s.id, s.expected, got, s.note))
    }
  }

  /**
   * `charOffset -> wrapper name` for every `Interpreter.literalXxx(key, default)` site keyed on [fileName].
   *
   * The emitted shape is `LDC <key>; <the constant>; INVOKE... Interpreter.literalXxx`, so the key is the most
   * recent String constant, except for `literalString`, whose `default` is itself a String LDC and pushes the
   * key one slot back. Same technique (and same caveat) as the runtime's own `LiteralKeyMethodVisitor`. Every
   * emitted class is walked, because Compose hoists non-capturing composable lambdas into a
   * `ComposableSingletons$...` class and their wrappers land there, not in the file facade.
   */
  private fun wrappedOffsets(classesDir: File, fileName: String): Map<Int, String> =
    WrappedLiteralKeys.offsetsIn(classesDir, fileName)

  private companion object {
    const val CORPUS_FILE = "Corpus.kt"
  }
}
