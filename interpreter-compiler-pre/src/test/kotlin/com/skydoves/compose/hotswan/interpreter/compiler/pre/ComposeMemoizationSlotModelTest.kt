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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.tree.MethodNode
import java.io.File

/**
 * What a lambda argument costs in slots, and what that cost is a function of.
 *
 * `ComposerLambdaMemoization` rewrites a lambda in argument position into memoized storage written into
 * the enclosing group. The op-stream producer runs before that pass and cannot see those slots, so an
 * interpreted body is short of its compiled baseline at the tail of its own-slot run (which is why
 * `CompositionShape.ownSlotsAlignWith` checks prefix alignment rather than equality). Modelling the cost
 * in the producer requires knowing what it depends on, so this test measures it against the real Compose
 * lowering (`enabled=false`, so none of our passes run):
 *
 *  1. Per capture: the cost is `1 + (captures the enclosing function's `$dirty` bits do not cover)`, so
 *     two locals cost three and two params still cost one.
 *  2. The capture-free row is platform-aware: a capture-free plain lambda costs 1 on the JVM and 0 on
 *     Kotlin/Native, which hands it on as a hoisted static. It is the only row that differs by platform.
 *  3. Callee inlineness: a lambda passed to an `inline` callee is spliced into the caller, never becomes a
 *     `Function` object, and costs zero whatever it captures. In real code that is most lambda arguments.
 *  4. A `suspend` lambda argument (op 42) costs exactly what a plain one costs.
 *  5. "Covered" is relative to the lowered function the capture site sits in, not to the composable: a
 *     scoped content lambda's own binders are `$dirty`-carried; an enclosing composable's parameter is
 *     not, inside any content lambda.
 *
 * `OpStreamProducer.memoizationSlotCost` is this table as code, and
 * `the producer's cost model reproduces the measured table exactly` pins the two against each other so
 * the model is re-checked on every Compose upgrade.
 *
 * A count-only operand cannot carry what the install gate compares: each own slot's value type, which the
 * baseline's memoization tail takes from the captures (see
 * `ComposeMemoizationSlotCensusNativeTest.aCountOnlyMemoSlotOperandCannotReproduceTheBaselineSlotTypes`).
 * A wrong count, or a right count in the wrong slots, makes the interpreted body misaligned rather than
 * merely short, which is worse than the gap it closes.
 */
class ComposeMemoizationSlotModelTest {

  /**
   * Every subject is a `Unit` composable whose body is one call taking one lambda, so its whole own-slot run
   * is the memoization cost and nothing else. `PlainCalls` is the control: same shape, no lambda, zero cost.
   */
  private val corpus = """
    package demo

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.LaunchedEffect

    object Sink { @JvmField var last: String = "" }

    @Composable fun Leaf(text: String) { Sink.last = text }
    @Composable fun Clickable(text: String, onClick: () -> Unit) { Sink.last = text }
    @Composable fun Container(content: @Composable () -> Unit) { content() }
    // The INLINE counterparts of the same two callees. Every real Compose layout (`Column`/`Row`/`Box`) and
    // most modifier factories are inline, so whether an inline callee's lambda argument costs anything is
    // not a curiosity — it is the majority row of any real corpus.
    @Composable inline fun InlineClickable(text: String, onClick: () -> Unit) { Sink.last = text; onClick() }
    @Composable inline fun InlineContainer(content: @Composable () -> Unit) { content() }

    @Composable fun PlainCalls() { Leaf("x") }
    // ── PLAIN (non-composable) lambdas, by what they capture ───────────────────────────────────────
    @Composable fun ZeroCapture() { Clickable("a", onClick = { }) }
    @Composable fun OneParamCapture(a: String) { Clickable("b", onClick = { Sink.last = a }) }
    @Composable fun TwoParamCapture(a: String, b: String) { Clickable("c", onClick = { Sink.last = a + b }) }
    @Composable fun OneLocalCapture(seed: String) {
      val p = seed + "1"
      Clickable("d", onClick = { Sink.last = p })
    }
    @Composable fun TwoLocalCapture(seed: String) {
      val p = seed + "1"
      val q = seed + "2"
      Clickable("e", onClick = { Sink.last = p + q })
    }
    // ── @Composable content lambdas — a DIFFERENT mechanism (singleton hoisting / rememberComposableLambda)
    @Composable fun HoistedContent() { Container { Leaf("f") } }
    @Composable fun CapturingContent(label: String) { Container { Leaf(label) } }
    // ── the same four shapes behind an INLINE callee — the CALLEE-INLINENESS axis
    @Composable fun InlineZeroCapture() { InlineClickable("g", onClick = { }) }
    @Composable fun InlineOneLocalCapture(seed: String) {
      val p = seed + "1"
      InlineClickable("h", onClick = { Sink.last = p })
    }
    @Composable fun InlineTwoLocalCapture(seed: String) {
      val p = seed + "1"
      val q = seed + "2"
      InlineClickable("i", onClick = { Sink.last = p + q })
    }
    @Composable fun InlineCapturingContent(label: String) { InlineContainer { Leaf(label) } }

    // ── ROW A — what a capture costs INSIDE a content lambda, by WHERE the capture comes from ──────
    // The enclosing composable's `${'$'}dirty` is not the lambda's: a `@Composable` lambda is lowered to its
    // own method with its own `${'$'}changed`/`${'$'}dirty` prologue, so "covered" has to be re-asked one level
    // down. Both shapes the producer distinguishes are here: an ARITY-0 content lambda (op 6) and a
    // SCOPED one (ops 18/39/40), whose binders are its own value parameters.
    object Sc { @JvmField var tag: String = "t" }
    @Composable fun ScopedContainer(content: @Composable Sc.() -> Unit) { Sc.content() }
    @Composable fun ParamScopedContainer(content: @Composable (String) -> Unit) { content("p") }
    @Composable fun Scoped2Container(content: @Composable (String, String) -> Unit) { content("p", "q") }

    @Composable fun ScopedRecvBinderCapture() {
      ScopedContainer { Clickable("A1", onClick = { Sink.last = tag }) }
    }
    @Composable fun ScopedParamBinderCapture() {
      ParamScopedContainer { s -> Clickable("A2", onClick = { Sink.last = s }) }
    }
    @Composable fun Scoped2BothBindersCapture() {
      Scoped2Container { s, t -> Clickable("A2b", onClick = { Sink.last = s + t }) }
    }
    @Composable fun PlainContentOuterParamCapture(outer: String) {
      Container { Clickable("A3", onClick = { Sink.last = outer }) }
    }
    @Composable fun ScopedContentOuterParamCapture(outer: String) {
      ParamScopedContainer { _ -> Clickable("A4", onClick = { Sink.last = outer }) }
    }
    @Composable fun ScopedContentLocalCapture() {
      ParamScopedContainer { s -> val p = s + "1"; Clickable("A5", onClick = { Sink.last = p }) }
    }
    @Composable fun ScopedContentZeroCapture() {
      ParamScopedContainer { _ -> Clickable("A6", onClick = { }) }
    }
    @Composable fun ScopedBinderPlusLocal() {
      ParamScopedContainer { s -> val p = s + "1"; Clickable("A7", onClick = { Sink.last = s + p }) }
    }
    @Composable fun ScopedBinderPlusOuterParam(outer: String) {
      ParamScopedContainer { s -> Clickable("A8", onClick = { Sink.last = s + outer }) }
    }
    @Composable fun NestedContentOuterBinderCapture() {
      ParamScopedContainer { s -> ParamScopedContainer { t -> Clickable("A9", onClick = { Sink.last = s + t }) } }
    }

    // ── ROW B — SUSPEND lambdas (op 42). `SuspendTaker` isolates suspend-ness from every other axis:
    // same non-inline callee shape as `Clickable`, only the function type differs. `LaunchedEffect` is
    // the real-world shape the row exists for, and it must agree with the isolated one.
    @Composable fun SuspendTaker(key: Any?, block: suspend () -> Unit) { Sink.last = "s" }

    @Composable fun SuspendZeroCapture() { SuspendTaker(Unit) { Sink.last = "b0" } }
    @Composable fun SuspendOneParamCapture(a: String) { SuspendTaker(Unit) { Sink.last = a } }
    @Composable fun SuspendTwoParamCapture(a: String, b: String) { SuspendTaker(Unit) { Sink.last = a + b } }
    @Composable fun SuspendOneLocalCapture(seed: String) {
      val p = seed + "1"
      SuspendTaker(Unit) { Sink.last = p }
    }
    @Composable fun SuspendTwoLocalCapture(seed: String) {
      val p = seed + "1"
      val q = seed + "2"
      SuspendTaker(Unit) { Sink.last = p + q }
    }
    @Composable fun LaunchedZeroCapture() { LaunchedEffect(Unit) { Sink.last = "le0" } }
    @Composable fun LaunchedOneParamCapture(a: String) { LaunchedEffect(Unit) { Sink.last = a } }
    @Composable fun LaunchedOneLocalCapture(seed: String) {
      val p = seed + "1"
      LaunchedEffect(Unit) { Sink.last = p }
    }
  """

  private val subjects = listOf(
    "PlainCalls", "ZeroCapture", "OneParamCapture", "TwoParamCapture",
    "OneLocalCapture", "TwoLocalCapture", "HoistedContent", "CapturingContent",
    "InlineZeroCapture", "InlineOneLocalCapture", "InlineTwoLocalCapture", "InlineCapturingContent",
  )

  /** Row A: measured one level down, inside the content lambda's own body window. */
  private val nestedSubjects = listOf(
    "ScopedRecvBinderCapture", "ScopedParamBinderCapture", "Scoped2BothBindersCapture",
    "PlainContentOuterParamCapture", "ScopedContentOuterParamCapture",
    "ScopedContentLocalCapture", "ScopedContentZeroCapture",
    "ScopedBinderPlusLocal", "ScopedBinderPlusOuterParam", "NestedContentOuterBinderCapture",
  )

  /** Row B: measured at the top level like the other rows; only the function type differs. */
  private val suspendSubjects = listOf(
    "SuspendZeroCapture",
    "SuspendOneParamCapture",
    "SuspendTwoParamCapture",
    "SuspendOneLocalCapture",
    "SuspendTwoLocalCapture",
    "LaunchedZeroCapture",
    "LaunchedOneParamCapture",
    "LaunchedOneLocalCapture",
  )

  @Test fun `the memoization slot cost is one cache plus one slot per capture the dirty bits do not cover`() {
    val costs = measure(emptyList())
    println("MEMOIZATION SLOT MODEL (Compose defaults): $costs")

    assertEquals("control: a body with no lambda argument must cost nothing", 0, costs.getValue("PlainCalls"))
    assertEquals(
      "a capture-free `@Composable` content lambda is hoisted to a `ComposableSingletons` static — THIS is " +
        "the row the standing table's 'zero captures → 0, hoisted to a singleton' actually describes",
      0,
      costs.getValue("HoistedContent"),
    )
    assertEquals(
      "a CAPTURING `@Composable` content lambda costs exactly one — `rememberComposableLambda`'s cache — no " +
        "matter how many captures it has, because the captures ride the lambda's `tracked` argument",
      1,
      costs.getValue("CapturingContent"),
    )

    // The per-capture rule, stated as the four rows that distinguish it from a per-shape constant.
    assertEquals(
      "captures that the enclosing function's `\$dirty` bits already track cost NOTHING beyond the cache, " +
        "so ONE tracked param and TWO tracked params must cost the same",
      costs.getValue("OneParamCapture"),
      costs.getValue("TwoParamCapture"),
    )
    assertEquals(
      "a LOCAL is not carried by `\$dirty`, so each one adds its own `Composer.changed(local)` slot ahead of " +
        "the cache: one local = cache + 1",
      costs.getValue("OneParamCapture") + 1,
      costs.getValue("OneLocalCapture"),
    )
    assertEquals(
      "…and two locals = cache + 2. This is the row the standing 0/1/2 table never had, and it is what " +
        "makes the cost a FUNCTION of the captures rather than a constant per shape.",
      costs.getValue("OneParamCapture") + 2,
      costs.getValue("TwoLocalCapture"),
    )
  }

  /**
   * The capture-free row has two mechanisms. A capture-free `@Composable` content lambda is hoisted to a
   * `ComposableSingletons` static and costs 0 (`HoistedContent`); a capture-free plain lambda costs 1 on the
   * JVM (`ZeroCapture`). Kotlin/Native measures 0 for the plain row. Ruled out as the cause:
   *
   *  1. the source shape: `ComposeSlotShapeOracleTest`'s `MemoZeroCaptureKnShape` transplants the native
   *     fixture's exact shape (two params, a statement before the call, a lambda writing a top-level
   *     object's field) onto the JVM corpus and still measures 1;
   *  2. the `StrongSkipping` feature flag: disabling it moves nothing in this corpus (asserted below). The
   *     option does reach the plugin: an unknown option key fails the compile and an unknown feature name
   *     warns, while `featureFlag=-StrongSkipping` is accepted silently. Every capture here is stable (a
   *     `String`); an unstable capture is the row the flag does move (the next test), which is why the
   *     producer shares no key with a module built without it;
   *  3. a version skew: both builds are on the same Kotlin line, so both get the same Compose compiler.
   *
   * The difference is a Kotlin/Native lowering one (it hands the capture-free lambda on as a hoisted
   * static), so `OpStreamProducer.memoizationSlotCost` takes `targetIsNative` and applies it to this row
   * only, as asserted in `the producer's cost model reproduces the measured table exactly`.
   *
   * A wrong count is not a smaller version of the right one: it stops the interpreted body being a prefix
   * of the baseline and makes it misaligned, which either reverts correct reloads or lets a `remember` read
   * a foreign slot. So no row may be modelled without being measured.
   */
  @Test fun `the capture-free plain lambda costs a slot, and StrongSkipping is not the mechanism`() {
    val default = measure(emptyList())
    val noStrongSkipping = measure(listOf("featureFlag=-StrongSkipping"))
    println(
      "STRONG-SKIPPING DIFFERENTIAL\n  default            : $default\n  -StrongSkipping    : $noStrongSkipping",
    )

    assertEquals(
      "a capture-free PLAIN lambda costs ONE slot on JVM — this is the row the standing table read as 0 by " +
        "borrowing the `@Composable` lambda's singleton-hoisting explanation",
      1,
      default.getValue("ZeroCapture"),
    )
    assertNotEquals(
      "…and the two mechanisms must MEASURE differently here, or 'the row conflates them' is unfounded",
      default.getValue("ZeroCapture"),
      default.getValue("HoistedContent"),
    )
    assertEquals(
      "`StrongSkipping` is NOT the mechanism for these rows: disabling it must leave the whole table unmoved. " +
        "Their captures are all stable; for an unstable one the flag IS load-bearing (the next test), a " +
        "per-module user build option the producer reads (`ComposeStrongSkipping.read`).\n" +
        "default=$default\n-StrongSkipping=$noStrongSkipping",
      default,
      noStrongSkipping,
    )
  }

  /**
   * With strong skipping off, Compose memoizes a lambda only when every capture is stable. A lambda capturing
   * `Holder(var x: Int)` pays its memoization slots with the flag on and none without it, while its stable
   * twin pays the same either way. The producer models the flag-on layout, so a key the compiled body shares
   * cannot be promised in a module built without it.
   */
  @Test fun `strong skipping moves an unstable capture's memoization slots and a stable capture's not`() {
    val source = """
      package demo

      import androidx.compose.runtime.Composable

      object Sink { @JvmField var last: String = "" }
      class Holder(var x: Int)

      @Composable fun Clickable(text: String, onClick: () -> Unit) { Sink.last = text }

      @Composable fun UnstableCapture(h: Holder) { Clickable("u", onClick = { h.x++ }) }
      @Composable fun StableCapture(a: String) { Clickable("s", onClick = { Sink.last = a }) }
    """.trimIndent()
    fun costs(options: List<String>): Map<String, Int> {
      val compiled = RealComposePreK2Compiler.compile(
        workDir = File("build/memo-slot-model/strong-skipping-${System.nanoTime()}").apply { mkdirs() },
        moduleName = "memo-slot-strong-skipping",
        sources = mapOf("Corpus.kt" to source),
        prePluginOptions = listOf("enabled=false"),
        composePluginOptions = options,
        jvmTargetOverride = "11",
      )
      assertTrue("compile with composeOptions=$options failed: ${compiled.errors}", compiled.exitOk)
      val index = ComposeSlotShapeOracle.ClassIndex(listOf(compiled.classesDir))
      return listOf("UnstableCapture", "StableCapture").associateWith { name ->
        val method = requireNotNull(index.resolve("demo.$name(p)").entry) { "could not resolve $name" }.method
        ComposeSlotShapeOracle.bodyWindow(ComposeSlotShapeOracle.actualShapeOf(method)).count { it.kind in SLOT_ISH }
      }
    }
    val on = costs(emptyList())
    val off = costs(listOf("featureFlag=-StrongSkipping"))
    assertTrue("with strong skipping an unstable capture's lambda is memoized: on=$on", on.getValue("UnstableCapture") > 0)
    assertEquals("without it, not at all: off=$off", 0, off.getValue("UnstableCapture"))
    assertEquals("a stable capture's lambda is memoized the same either way", on.getValue("StableCapture"), off.getValue("StableCapture"))
  }

  /**
   * Callee inlineness. Every row above passes its lambda to a non-inline callee, which creates a real
   * `Function` object for `ComposerLambdaMemoization` to memoize. A lambda passed to an `inline` callee is
   * spliced into the caller, so there is nothing to cache and nothing to pay. `Column`/`Row`/`Box` and the
   * modifier factories are inline, so this is the most common lambda-argument shape in real code.
   *
   * A cost model keyed only on `(isComposableLambda, captures)` would over-charge every inline call site.
   * The assertions are equalities against the non-inline rows, so a future Compose that starts memoizing
   * inline arguments fails here.
   */
  @Test fun `a lambda passed to an INLINE callee costs nothing, whatever it captures`() {
    val costs = measure(emptyList())
    println("CALLEE-INLINENESS AXIS: $costs")

    assertEquals(
      "a capture-free plain lambda passed to an INLINE callee is spliced into the caller — no `Function` " +
        "object exists, so there is nothing to memoize",
      0,
      costs.getValue("InlineZeroCapture"),
    )
    assertEquals(
      "…and capturing a local does not change that: the local is just a local of the caller once inlined",
      0,
      costs.getValue("InlineOneLocalCapture"),
    )
    assertEquals(
      "…nor do two of them, so the per-capture rule does not apply across the inline boundary at all",
      0,
      costs.getValue("InlineTwoLocalCapture"),
    )
    assertEquals(
      "a `@Composable` content lambda passed to an INLINE callee is inlined too, so it costs nothing even " +
        "though the same lambda costs one (`rememberComposableLambda`) behind a NON-inline callee",
      0,
      costs.getValue("InlineCapturingContent"),
    )
    // …and the controls, so "inline costs nothing" is attributable to inlineness and not to the shapes.
    assertNotEquals(
      "control: the NON-inline counterpart of `InlineZeroCapture` must cost something, or this measures " +
        "nothing at all",
      costs.getValue("InlineZeroCapture"),
      costs.getValue("ZeroCapture"),
    )
    assertNotEquals(
      "control: the NON-inline counterpart of `InlineCapturingContent` must cost something",
      costs.getValue("InlineCapturingContent"),
      costs.getValue("CapturingContent"),
    )
  }

  /**
   * The producer's model must equal the measurement, subject for subject.
   *
   * `OpStreamProducer.memoizationSlotCost` is the table above as code (the `OP_MEMO_SLOTS (48)` operand
   * carries its output). Pinning it against numbers measured off a real Compose lowering, rather than a
   * hand-copied list, re-checks the model on every Compose upgrade.
   *
   * [SHAPES] is the one hand-written part: the classification the producer derives from IR (is the callee
   * inline, is the lambda `@Composable`, what does it capture, and how much of that does the enclosing
   * `$dirty` carry). This test holds the classification fixed and tests the arithmetic. It is the
   * non-adapted lowering's table; what the producer emits follows the adapted one
   * (`OpStreamProducer.lambdaMemoOps`).
   *
   * `targetIsNative = false` throughout: this harness compiles for the JVM, so it can only pin the JVM
   * column. The one platform-aware row (a capture-free plain lambda) is asserted here at its JVM value of
   * 1, and its Kotlin/Native value of 0 is asserted from the model, since no native lowering is readable
   * from this module.
   */
  @Test fun `the producer's cost model reproduces the measured table exactly`() {
    val measured = measure(emptyList())
    val modelled = SHAPES.mapValues { (_, s) ->
      OpStreamProducer.memoizationSlotCost(
        calleeIsInline = s.calleeIsInline,
        isComposableLambda = s.isComposableLambda,
        capturesAnything = s.capturedParams + s.capturedLocals > 0,
        uncoveredCaptures = s.capturedLocals,
        targetIsNative = false,
      )
    }
    println("MODEL vs MEASUREMENT\n  measured: $measured\n  modelled: $modelled")
    assertEquals(
      "`OpStreamProducer.memoizationSlotCost` must equal what Compose actually lowers, subject for subject. " +
        "A row that disagrees is a row the operand would emit a WRONG count for — which does not make the " +
        "interpreted body less short, it makes it MISALIGNED, and that either reverts a correct reload or " +
        "lets `OP_REMEMBER_VALUE_SLOT` adopt a foreign slot.",
      measured.filterKeys { it in SHAPES },
      modelled,
    )
    // The Kotlin/Native column of the one platform-aware row, which no JVM lowering can show.
    assertEquals(
      "the capture-free PLAIN lambda is the ONLY row that differs by platform: Kotlin/Native hands the " +
        "capture-free lambda on as a hoisted static and pays nothing, where the JVM pays one cache slot",
      0,
      OpStreamProducer.memoizationSlotCost(
        calleeIsInline = false,
        isComposableLambda = false,
        capturesAnything = false,
        uncoveredCaptures = 0,
        targetIsNative = true,
      ),
    )
    // …and it must be the only one: every other row must be platform-invariant, or "platform-aware in
    // exactly one row" is a claim rather than a property.
    val platformSensitive = SHAPES.filterValues { s ->
      fun cost(native: Boolean) = OpStreamProducer.memoizationSlotCost(
        calleeIsInline = s.calleeIsInline,
        isComposableLambda = s.isComposableLambda,
        capturesAnything = s.capturedParams + s.capturedLocals > 0,
        uncoveredCaptures = s.capturedLocals,
        targetIsNative = native,
      )
      cost(true) != cost(false)
    }
    assertEquals(
      "exactly one shape may read differently on Kotlin/Native — the capture-free plain lambda. Anything " +
        "else here means the model grew a second platform dependency nobody measured.",
      listOf("ZeroCapture"),
      platformSensitive.keys.toList(),
    )
  }

  /**
   * The operand is built only from descriptors, and a site that pays nothing emits nothing. The count is
   * `descriptors.size` (a bare count cannot be passed), and an empty list stays byte-identical to a stream
   * without the model. Which sites pay what is pinned against the adapted lowering in
   * `OpStreamProducerMemoSlotGoldenTest`.
   */
  @Test fun `the memoization-slot operand is built from its descriptors and is empty for a free site`() {
    assertEquals(emptyList<Int>(), OpStreamProducer.memoSlotOps(emptyList()))
    val shapes: List<List<Int>> = listOf(
      listOf(0),
      listOf(OpStreamProducer.MEMO_SLOT_CACHE_COMPOSABLE),
      listOf(OpStreamProducer.MEMO_SLOT_ARM, 0),
      listOf(OpStreamProducer.MEMO_SLOT_ARM, 1, 0),
    )
    for (descriptors in shapes) {
      assertEquals(listOf(48, descriptors.size) + descriptors, OpStreamProducer.memoSlotOps(descriptors))
    }
  }

  /**
   * The operand's layout. `memoSlotOps` is the only place `[48, …]` is built, so the header and descriptor
   * arithmetic is asserted here, where a layout slip is a red test rather than a device-side mis-walk.
   *
   * It checks the invariant easiest to get wrong in both halves at once: the count operand is
   * `descriptors.size` and sits at index 1, so `opWidth` reads it from `i + 1` (ops 4 and 37 read theirs
   * from `i + 2`).
   */
  @Test fun `the memoization-slot operand lays out as a count header then one descriptor per slot`() {
    val descriptors = listOf(OpStreamProducer.MEMO_SLOT_ARM, 1, 0)
    val emitted = OpStreamProducer.memoSlotOps(descriptors).toIntArray()
    assertEquals(
      "the operand is `[48, n, d0 … d(n-1)]`, so its total width is 2 + n",
      emitted.size,
      OpStreamProducer.opWidth(emitted, 0),
    )
    assertEquals(
      "the oracle's mirror must agree, or the differential walks a different stream than the producer wrote",
      OpStreamProducer.opWidth(emitted, 0),
      ComposeSlotShapeOracle.opWidth(emitted, 0),
    )
    // A truncated operand must return null (⇒ the loop-group pass aborts) rather than read past the end,
    // exactly like the other two variable-width ops.
    assertNull(OpStreamProducer.opWidth(intArrayOf(48), 0))
    assertNull(ComposeSlotShapeOracle.opWidth(intArrayOf(48), 0))
  }

  /**
   * Row B: a `suspend` lambda argument (op 42) costs exactly what a plain one costs.
   *
   * `LaunchedEffect`'s block is a lambda argument to a non-inline composable, so the plain-lambda row would
   * charge it; this checks that `ComposerLambdaMemoization` treats a `SuspendFunction` argument the same
   * way. Two subjects keep the answer attributable to suspend-ness rather than to `LaunchedEffect`:
   * `SuspendTaker` is `Clickable` with only the function type changed, and `LaunchedEffect` is the
   * real-world shape. Both reproduce the plain-lambda row (`1 + (captures `$dirty` does not carry)`), so
   * op 42 needs no row of its own:
   *
   * ```
   * SuspendZeroCapture      [SLOT, CALL<SuspendTaker>]                    = 1   (== ZeroCapture)
   * SuspendOneParamCapture  [SLOT, CALL<SuspendTaker>]                    = 1   (== OneParamCapture)
   * SuspendTwoParamCapture  [SLOT, CALL<SuspendTaker>]                    = 1   (== TwoParamCapture)
   * SuspendOneLocalCapture  [CHANGED, SLOT, CALL<SuspendTaker>]           = 2   (== OneLocalCapture)
   * SuspendTwoLocalCapture  [CHANGED, CHANGED, SLOT, CALL<SuspendTaker>]  = 3   (== TwoLocalCapture)
   * ```
   *
   * The memoized suspend lambda's slot reads as a bare `SLOT`, not `SLOT<λ>`: a suspend lambda is always
   * generated as a class (it extends `ContinuationImpl`), never as an `invokedynamic` or a hoisted
   * `Function` static, so `ComposeSlotShapeOracle.lambdaMemoAt`'s discriminator does not fire. Anything
   * that counts bare `SLOT`s as `remember`s also counts suspend-lambda memoization slots. This is asserted
   * below.
   */
  @Test fun `a suspend lambda argument costs exactly what a plain lambda argument costs`() {
    val m = compileAndMeasure(emptyList())
    val c = m.own
    println(
      "SUSPEND ROW\n" + m.shapes.filterKeys { it in suspendSubjects }.entries.joinToString("\n") {
        "  ${it.key}\n     ${it.value}"
      },
    )

    assertEquals(
      "a capture-free `suspend` lambda costs what a capture-free plain lambda costs — ONE on JVM. If this " +
        "ever diverges, op 42 has grown a row of its own and the producer's model needs a `isSuspendLambda` " +
        "input it does not have today.",
      c.getValue("ZeroCapture"),
      c.getValue("SuspendZeroCapture"),
    )
    assertEquals(
      "…captures the enclosing `\$dirty` carries stay free, one param or two",
      listOf(c.getValue("OneParamCapture"), c.getValue("TwoParamCapture")),
      listOf(c.getValue("SuspendOneParamCapture"), c.getValue("SuspendTwoParamCapture")),
    )
    assertEquals(
      "…and each UNCOVERED capture adds its own `Composer.changed(local)` slot, exactly as for a plain " +
        "lambda: one local = 2, two locals = 3. So `1 + uncovered` holds for op 42 with no new row.",
      listOf(c.getValue("OneLocalCapture"), c.getValue("TwoLocalCapture")),
      listOf(c.getValue("SuspendOneLocalCapture"), c.getValue("SuspendTwoLocalCapture")),
    )
    // The real-world shape must agree with the isolated one, or the row measures `SuspendTaker` and not
    // suspend-ness. `LaunchedEffect` is non-inline and its block is `suspend CoroutineScope.() -> Unit`.
    assertEquals(
      "`LaunchedEffect` — the shape this row exists for — must read the same as the isolated subject",
      listOf(
        c.getValue("SuspendZeroCapture"),
        c.getValue("SuspendOneParamCapture"),
        c.getValue("SuspendOneLocalCapture"),
      ),
      listOf(
        c.getValue("LaunchedZeroCapture"),
        c.getValue("LaunchedOneParamCapture"),
        c.getValue("LaunchedOneLocalCapture"),
      ),
    )
    // The suspend memo slot is not tagged `SLOT<λ>`, so a bare-`SLOT` count is not purely `remember` work.
    // Asserted so it cannot quietly stop being true.
    assertTrue(
      "a memoized SUSPEND lambda's slot is a bare `SLOT`, not `SLOT<λ>` — the oracle's lambda-memo " +
        "discriminator looks for an `invokedynamic`/hoisted-`Function` build between the slot read and its " +
        "write, and a suspend lambda is neither. Shape was: ${m.shapes["SuspendZeroCapture"]}",
      m.shapes.getValue("SuspendZeroCapture").contains("SLOT,") &&
        !m.shapes.getValue("SuspendZeroCapture").contains("SLOT<λ>"),
    )
  }

  /**
   * Row A: "covered" is a property of the lowered function the capture site sits in, not of the composable.
   *
   * When the capture site is inside a `@Composable` content lambda, which captures does that body's
   * `$dirty` carry? A `@Composable` lambda is lowered to its own method with its own `$changed`/`$dirty`
   * prologue, so one level down "covered" means a value parameter of the lambda, not of the adapted
   * composable. Measured as the delta between the shape read with content descent and without (see
   * [compileAndMeasure]):
   *
   * ```
   * ScopedRecvBinderCapture          +[SLOT<λ>]            = 1   receiver binder  (`Sc.() -> Unit`)
   * ScopedParamBinderCapture         +[SLOT<λ>]            = 1   param binder     (`(String) -> Unit`)
   * Scoped2BothBindersCapture        +[SLOT<λ>]            = 1   both binders: still 1, like two params
   * ScopedContentZeroCapture         +[SLOT<λ>]            = 1   control: capture-free
   * ScopedContentLocalCapture        +[CHANGED, SLOT<λ>]   = 2   control: a local of the lambda
   * ScopedBinderPlusLocal            +[CHANGED, SLOT<λ>]   = 2   binder free, local charged
   * PlainContentOuterParamCapture    +[CHANGED, SLOT<λ>]   = 2   arity-0 content λ, enclosing param
   * ScopedContentOuterParamCapture   +[CHANGED, SLOT<λ>]   = 2   scoped content λ, enclosing param
   * ScopedBinderPlusOuterParam       +[CHANGED, SLOT<λ>]   = 2   binder free, enclosing param charged
   * NestedContentOuterBinderCapture  +[MEMO, CHANGED, SLOT<λ>] = 3  depth 2: the outer λ's binder is charged
   * ```
   *
   * A scoped binder is `$dirty`-carried: it costs exactly what a tracked parameter costs, and two binders
   * cost no more than one, so ops 18/39/40 may treat indices `0..arity-1` as covered.
   *
   * An enclosing parameter is not covered inside an arity-0 content lambda: `PlainContentOuterParamCapture`
   * costs 2, not 1. Threading the enclosing `params` array into an op-6 sub-stream is an interpreter
   * convenience; the compiled lambda's `$dirty` carries the lambda's own binders and nothing else. Treating
   * such a capture as covered would under-count every `Container { … outerParam … }` site by one, which is
   * exactly the misalignment the cost model exists to prevent.
   *
   * `NestedContentOuterBinderCapture` closes the rule by induction: at depth 2 the inner lambda's own binder
   * is free and the outer lambda's binder is charged, so "covered" is always relative to the immediately
   * enclosing lowered function.
   */
  @Test fun `inside a content lambda only its OWN binders are dirty-carried`() {
    val m = compileAndMeasure(emptyList())
    val n = m.nested
    println(
      "NESTED-CAPTURE ROW\n" + m.shapes.filterKeys { it in nestedSubjects }.entries.joinToString("\n") {
        "  ${it.key}\n     ${it.value}"
      },
    )

    val free = n.getValue("ScopedContentZeroCapture")
    assertEquals("control: a capture-free lambda one level down costs the capture-free row", 1, free)

    assertEquals(
      "A SCOPED content lambda's own binders ARE `\$dirty`-carried: capturing the receiver (`Sc.() -> Unit`) " +
        "costs what capturing nothing costs, so a binder capture comes out " +
        "COVERED, with no slot of its own.",
      free,
      n.getValue("ScopedRecvBinderCapture"),
    )
    assertEquals(
      "…the same for a value binder (`(String) -> Unit`), which is the op-18 shape",
      free,
      n.getValue("ScopedParamBinderCapture"),
    )
    assertEquals(
      "…and for BOTH binders of an op-40 shape at once — two covered captures cost no more than one, " +
        "exactly like `TwoParamCapture` at the top level",
      free,
      n.getValue("Scoped2BothBindersCapture"),
    )

    assertEquals(
      "control: a LOCAL of the content lambda is NOT carried, so it adds its own `changed` slot — proving " +
        "the three equalities above are 'covered', not 'this measurement is blind one level down'",
      free + 1,
      n.getValue("ScopedContentLocalCapture"),
    )
    assertEquals(
      "…and a covered binder alongside an uncovered local charges exactly the local",
      n.getValue("ScopedContentLocalCapture"),
      n.getValue("ScopedBinderPlusLocal"),
    )

    assertEquals(
      "An ARITY-0 (op-6) content lambda capturing the ENCLOSING composable's parameter " +
        "costs TWO, not one. The shape is NOT covered just because the " +
        "sub-stream threads the outer `params` unshifted — that is the interpreter's parameter array, " +
        "not the compiled lambda's `\$dirty`, which carries only the lambda's own binders (of which an " +
        "arity-0 lambda has none). Emitting the asserted count would under-count every such site by one.",
      free + 1,
      n.getValue("PlainContentOuterParamCapture"),
    )
    assertEquals(
      "…and the same inside a SCOPED content lambda, where the enclosing param arrives shifted to `arity+i`",
      free + 1,
      n.getValue("ScopedContentOuterParamCapture"),
    )
    assertEquals(
      "…covered binder + uncovered enclosing param = exactly one charge, which separates the two axes",
      free + 1,
      n.getValue("ScopedBinderPlusOuterParam"),
    )

    assertEquals(
      "at depth 2 the rule holds by induction: the inner lambda's own binder is free and the OUTER lambda's " +
        "binder is CHARGED (the +1 over the depth-1 figure is the enclosing lambda's own " +
        "`rememberComposableLambda`, whose content lambda now captures). So 'covered' is always relative to " +
        "the immediately-enclosing lowered function — never to the composable at the root.",
      n.getValue("ScopedContentOuterParamCapture") + 1,
      n.getValue("NestedContentOuterBinderCapture"),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * One compile, read two ways.
   *
   * [own] is the subject's own body window: the enclosing group's slot run, which is what the top-level
   * rows measure. [nested] is what the subject's `@Composable` content lambda pays inside its own body,
   * obtained as the difference between the shape read with content descent and the shape read without: the
   * oracle splices each content lambda's [ComposeSlotShapeOracle.lambdaBodyWindow] in after the call that
   * consumes it, and that window has the lambda's own `$dirty` prologue already stripped at the same
   * `shouldExecute` boundary [ComposeSlotShapeOracle.bodyWindow] uses. So a capture the lambda's `$dirty`
   * carries lands before the boundary and is invisible here, and a capture it does not carry lands after it
   * and is counted: the covered/uncovered discrimination row A needs, one level down.
   */
  private data class Measured(
    val own: Map<String, Int>,
    val nested: Map<String, Int>,
    val shapes: Map<String, String> = emptyMap(),
  )

  /** Compile [corpus] with [composePluginOptions] and read each subject's own-slot cost off the lowering. */
  private fun measure(composePluginOptions: List<String>): Map<String, Int> =
    compileAndMeasure(composePluginOptions).own

  private fun compileAndMeasure(composePluginOptions: List<String>): Measured {
    val workDir = File("build/memo-slot-model/run-${System.nanoTime()}").apply { mkdirs() }
    val compiled = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "memo-slot-model",
      sources = mapOf("Corpus.kt" to corpus),
      // The pre-plugin's own passes off: the bytecode must be the untouched Compose lowering.
      prePluginOptions = listOf("enabled=false"),
      composePluginOptions = composePluginOptions,
      jvmTargetOverride = "11",
    )
    assertTrue(
      "compile with composeOptions=$composePluginOptions failed: ${compiled.errors}",
      compiled.exitOk,
    )
    val index = ComposeSlotShapeOracle.ClassIndex(listOf(compiled.classesDir))
    fun methodOf(name: String): MethodNode {
      // `resolve` matches on simple name + source-param count, so a synthetic key with the right arity is
      // enough: the corpus has no overloads.
      val arity = ARITY.getValue(name)
      val key = "demo.$name(" + List(arity) { "p" }.joinToString(",") + ")"
      return requireNotNull(index.resolve(key).entry) {
        "could not resolve `$key` in the lowering — ${index.resolve(key).why}"
      }.method
    }
    fun slots(shape: List<ComposeSlotShapeOracle.Tok>) =
      ComposeSlotShapeOracle.bodyWindow(shape).count { it.kind in SLOT_ISH }

    val all = subjects + suspendSubjects + nestedSubjects
    return Measured(
      own = all.associateWith { slots(ComposeSlotShapeOracle.actualShapeOf(methodOf(it))) },
      nested = nestedSubjects.associateWith { name ->
        val m = methodOf(name)
        slots(ComposeSlotShapeOracle.actualShapeOf(m, index)) - slots(ComposeSlotShapeOracle.actualShapeOf(m))
      },
      shapes = (nestedSubjects + suspendSubjects).associateWith { name ->
        val m = methodOf(name)
        val shallow = ComposeSlotShapeOracle.bodyWindow(ComposeSlotShapeOracle.actualShapeOf(m))
        val deep = ComposeSlotShapeOracle.bodyWindow(ComposeSlotShapeOracle.actualShapeOf(m, index))
        "own : $shallow\n     deep: $deep"
      },
    )
  }

  /**
   * One lambda site, as the producer would classify it. [capturedParams] are captures the enclosing
   * composable's `$dirty` bits carry (its own value parameters); [capturedLocals] are the ones they do not.
   */
  data class Shape(
    val calleeIsInline: Boolean = false,
    val isComposableLambda: Boolean = false,
    val capturedParams: Int = 0,
    val capturedLocals: Int = 0,
  )

  private companion object {
    /** Source-param arity per subject: what `ClassIndex.resolve` disambiguates on. */
    val ARITY = mapOf(
      "PlainCalls" to 0, "ZeroCapture" to 0, "OneParamCapture" to 1, "TwoParamCapture" to 2,
      "OneLocalCapture" to 1, "TwoLocalCapture" to 1, "HoistedContent" to 0, "CapturingContent" to 1,
      "InlineZeroCapture" to 0, "InlineOneLocalCapture" to 1, "InlineTwoLocalCapture" to 1,
      "InlineCapturingContent" to 1,
      // Row A
      "ScopedRecvBinderCapture" to 0, "ScopedParamBinderCapture" to 0, "Scoped2BothBindersCapture" to 0,
      "PlainContentOuterParamCapture" to 1, "ScopedContentOuterParamCapture" to 1,
      "ScopedContentLocalCapture" to 0, "ScopedContentZeroCapture" to 0,
      "ScopedBinderPlusLocal" to 0, "ScopedBinderPlusOuterParam" to 1,
      "NestedContentOuterBinderCapture" to 0,
      // Row B
      "SuspendZeroCapture" to 0, "SuspendOneParamCapture" to 1, "SuspendTwoParamCapture" to 2,
      "SuspendOneLocalCapture" to 1, "SuspendTwoLocalCapture" to 1,
      "LaunchedZeroCapture" to 0, "LaunchedOneParamCapture" to 1, "LaunchedOneLocalCapture" to 1,
    )

    /**
     * The producer-side classification of each subject, read off the corpus source above: the input
     * `OpStreamProducer.memoizationSlotCost` takes. `PlainCalls` has no lambda at all and is therefore not a
     * subject of the model.
     */
    val SHAPES: Map<String, Shape> = mapOf(
      "ZeroCapture" to Shape(),
      "OneParamCapture" to Shape(capturedParams = 1),
      "TwoParamCapture" to Shape(capturedParams = 2),
      "OneLocalCapture" to Shape(capturedLocals = 1),
      "TwoLocalCapture" to Shape(capturedLocals = 2),
      "HoistedContent" to Shape(isComposableLambda = true),
      "CapturingContent" to Shape(isComposableLambda = true, capturedParams = 1),
      "InlineZeroCapture" to Shape(calleeIsInline = true),
      "InlineOneLocalCapture" to Shape(calleeIsInline = true, capturedLocals = 1),
      "InlineTwoLocalCapture" to Shape(calleeIsInline = true, capturedLocals = 2),
      "InlineCapturingContent" to
        Shape(calleeIsInline = true, isComposableLambda = true, capturedParams = 1),
    )

    /** Tokens that occupy a slot in the enclosing group: the same set the oracle's gate uses. */
    val SLOT_ISH = setOf(
      ComposeSlotShapeOracle.Kind.SLOT,
      ComposeSlotShapeOracle.Kind.CHANGED,
      ComposeSlotShapeOracle.Kind.MEMO,
    )
  }
}
