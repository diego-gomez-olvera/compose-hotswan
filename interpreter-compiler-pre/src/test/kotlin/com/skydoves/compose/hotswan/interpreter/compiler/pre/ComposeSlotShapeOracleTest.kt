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
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Acceptance gate for the differential oracle: it must independently re-derive the three known
 * divergences (memoization tail, value-composable groupless-ness, `startDefaults` group) with no hints.
 * If it cannot, the approach is wrong.
 *
 * "With no hints" is enforced structurally:
 *
 *  * [ComposeSlotShapeOracle] contains no knowledge of the three divergences. It knows the op encoding,
 *    the interpreter's composer contract, and how to read `Composer` calls out of bytecode. Its
 *    `Finding.label` is derived mechanically from the LCS diff.
 *  * The corpus below contains the shapes (a lambda in argument position, a value composable, a
 *    `@Composable`-valued default), because a divergence cannot be re-derived from a corpus that does not
 *    exercise it. It does not contain the expected answers.
 *  * Every assertion reads a computed quantity out of the report (extra-token counts, group counts, the
 *    token alphabet), and the whole report is printed so a claim can be checked against the raw output.
 *
 * The corpus is compiled once (`@BeforeClass`) with the real Compose compiler plus the pre-plugin in
 * manifest-only mode (`enabled=false`), so the bytecode is the untouched Compose lowering and the manifest
 * is the bare producer output.
 */
class ComposeSlotShapeOracleTest {

  @Test fun `the harness observed a real Compose lowering and a real producer manifest`() {
    // Anti-vacuity, first: every assertion below is worthless if the compile silently produced stubs.
    assertTrue("compile must succeed: ${compiled.errors}", compiled.exitOk)
    assertTrue("the manifest must exist at ${compiled.opStreamManifest}", compiled.opStreamManifest.isFile)
    assertEquals("the producer must report a trustworthy walk", "ok", manifest.status)
    assertTrue(
      "the producer must have converted SOMETHING, or there is nothing to compare; decls=${manifest.decls.size}",
      manifest.covered.isNotEmpty(),
    )
    assertTrue("the class index must have found lowered methods", index.size > 0)
    assertTrue(
      "the bytecode must be Compose-LOWERED — a restart group somewhere proves the plugin ran",
      census.any { it.hasRestartGroup },
    )
    // …and the pre-plugin's own IR passes must be off, or the "actual" side is not Compose's output.
    // `CallSiteKeyInjector` wraps every `@Composable` call site in a movable group, so a body with two calls
    // and no source-level `key(…)` is the sharpest detector for it having run.
    val plainCalls = requireNotNull(census.firstOrNull { ".PlainCalls(" in it.key }) { report }
    assertEquals(
      "with `enabled=false` the call-site key-wrap pass must not have run — a movable group here would be " +
        "hotswan's, which would make the whole 'actual' side not Compose's output.\n$report",
      0,
      plainCalls.actualFull.count { it.kind == ComposeSlotShapeOracle.Kind.START_MOVABLE },
    )
    println(report)
  }

  /**
   * ## Re-derivation 1: the memoization tail
   *
   * `ComposerLambdaMemoization` runs after the producer's vantage and rewrites a lambda in argument
   * position into memoized storage. The oracle knows nothing about that pass; it just diffs. For a
   * declaration whose op-stream pushes a lambda, the actual side must carry slot-ish tokens the prediction
   * does not, and the count must vary by lambda shape.
   */
  @Test fun `re-derivation 1 - a lambda in argument position costs actual-only slots the producer cannot see`() {
    val subjects = listOf(
      "MemoHoistedContent", "MemoZeroCapture", "MemoParamCapture", "MemoLocalCapture", "MemoCapturingContent",
      "PlainCalls",
      // the scaling and isolation rows (see `ComposeMemoizationSlotModelTest`)
      "MemoZeroCaptureKnShape", "MemoTwoParamCapture", "MemoTwoLocalCapture", "MemoParamAndLocalCapture",
    )
    val costs = subjects.associateWith { name ->
      val f = requireNotNull(census.firstOrNull { ".$name(" in it.key }) {
        "corpus regression: `$name` is not in the census.\n$report"
      }
      f.actual.count { it.kind in SLOT_ISH }
    }
    println("MEMOIZATION SLOT CENSUS (actual side, body window): $costs")

    assertEquals(
      "control: a body with NO lambda argument must cost no slot at all, or every number below is measuring " +
        "something other than memoization.\n$report",
      0,
      costs.getValue("PlainCalls"),
    )
    assertEquals(
      "a capture-free `@Composable` content lambda is hoisted to a `ComposableSingletons` static, so it must " +
        "cost NOTHING.\n$report",
      0,
      costs.getValue("MemoHoistedContent"),
    )
    assertTrue(
      "a lambda capturing a \$dirty-tracked PARAMETER must cost MORE than the hoisted shape — that " +
        "difference IS the memoization tail, re-derived from bytecode with no table consulted.\n$report",
      costs.getValue("MemoParamCapture") > costs.getValue("MemoHoistedContent"),
    )
    assertTrue(
      "a lambda capturing a LOCAL must cost MORE than one capturing only tracked params (Compose adds a " +
        "`changed(local)` slot ahead of the cache).\n$report",
      costs.getValue("MemoLocalCapture") > costs.getValue("MemoParamCapture"),
    )
    assertTrue(
      "a CAPTURING `@Composable` content lambda must also cost something the producer does not model.\n$report",
      costs.getValue("MemoCapturingContent") > 0,
    )

    // The isolation row: the Kotlin/Native slot test (`ComposeMemoizationSlotCensusTest`) reports zero for a
    // capture-free plain lambda where this reports one. `MemoZeroCaptureKnShape` is that fixture's exact
    // shape, so if the two numbers agree here the source shape is not the variable.
    // `ComposeMemoizationSlotModelTest` covers the compiler-flag and version candidates.
    assertEquals(
      "the Kotlin/Native slot test's fixture shape must cost the same here as the minimal one, or the JVM↔KN " +
        "difference comes from the source shape, not from the platform.\n$report",
      costs.getValue("MemoZeroCapture"),
      costs.getValue("MemoZeroCaptureKnShape"),
    )
    // The scaling rows make the slot cost a function of the captures rather than a per-shape constant.
    assertEquals(
      "captures already carried by `\$dirty` cost nothing beyond the cache, so one and two tracked params " +
        "must cost the same.\n$report",
      costs.getValue("MemoParamCapture"),
      costs.getValue("MemoTwoParamCapture"),
    )
    assertEquals(
      "each capture NOT carried by `\$dirty` adds its own `changed(capture)` slot, so two locals must cost " +
        "one more than one local.\n$report",
      costs.getValue("MemoLocalCapture") + 1,
      costs.getValue("MemoTwoLocalCapture"),
    )
    assertEquals(
      "…and mixing a tracked param with a local costs only the local's extra slot.\n$report",
      costs.getValue("MemoLocalCapture"),
      costs.getValue("MemoParamAndLocalCapture"),
    )

    // …and where a prediction exists, the cost must show up as ACTUAL_ONLY edits, so the diff itself names
    // it. A prefix-aligned finding is one the runtime slot gate admits (silent stale); one that is not is one
    // it reverts.
    val diffs = subjects.mapNotNull { name -> differential.firstOrNull { ".$name(" in it.key } }
    assertTrue(
      "at least one memoization subject must be COVERED by the producer, or the tail is only ever visible " +
        "in the census and never in a diff.\n$report",
      diffs.isNotEmpty(),
    )
    val tailBearers = diffs.filter { f ->
      f.edits.any { it.side == ComposeSlotShapeOracle.Edit.Side.ACTUAL_ONLY && it.tok.kind in SLOT_ISH }
    }
    assertTrue(
      "a covered lambda-passing composable must diff with ACTUAL_ONLY slot tokens — that is the memoization " +
        "tail stated as a divergence.\ncovered subjects = ${diffs.map { it.key to it.label }}\n$report",
      tailBearers.isNotEmpty(),
    )
  }

  /**
   * ## Re-derivation 2: value composables have no group at all
   *
   * The oracle counts group openings per declaration and tells a value composable from a `Unit` one only by
   * the JVM return type. The claim must therefore fall out of the count: every value composable opens zero
   * groups while `Unit` composables open at least one, so `SlotKeyDiffer.captureForKey`, which matches
   * `group.key == funKey`, has nothing to anchor to for a value-returning subject.
   */
  @Test fun `re-derivation 2 - value composables open no group while Unit composables do`() {
    val values = census.filter { it.returnsValue }
    // `InlineContainer` is `@Composable inline fun`. An inline composable has no group of its own because it
    // has no separate identity (its body merges into the caller's group), not because of its return type.
    // It is excluded as a confound and pinned positively just below.
    val units = census.filter { !it.returnsValue && ".InlineContainer(" !in it.key }
    val inlineContainer = requireNotNull(census.firstOrNull { ".InlineContainer(" in it.key }) { report }
    assertEquals(
      "an `@Composable inline fun` must open no group of its own.\n$report",
      0,
      inlineContainer.actualGroupOpens,
    )
    assertTrue(
      "…and have no restart group either — it cannot restart, having no scope of its own.\n$report",
      !inlineContainer.hasRestartGroup,
    )
    assertTrue("corpus regression: no value composables\n$report", values.isNotEmpty())
    assertTrue("corpus regression: no Unit composables\n$report", units.isNotEmpty())

    println(
      "GROUP CENSUS  value: " + values.joinToString { "${it.simpleName}=${it.actualGroupOpens}" } +
        "  |  unit: " + units.joinToString { "${it.simpleName}=${it.actualGroupOpens}" },
    )

    val valuesWithGroups = values.filter { it.actualGroupOpens > 0 }
    assertTrue(
      "EVERY value composable must lower with ZERO `start*Group` calls — that is why the value adapter has " +
        "no funKey-keyed group to gate on. Offenders: ${valuesWithGroups.map { it.simpleName to it.actualGroupOpens }}\n$report",
      valuesWithGroups.isEmpty(),
    )
    assertTrue(
      "control: `Unit` composables MUST open a group, or 'value composables have none' says nothing.\n$report",
      units.all { it.actualGroupOpens > 0 },
    )
    // Corollary: a `remember` inside a value composable is a bare
    // `rememberedValue()/updateRememberedValue()` pair written into the caller's group.
    val rememberingValue = values.firstOrNull { f -> f.actual.any { it.kind == ComposeSlotShapeOracle.Kind.SLOT } }
    assertTrue(
      "a value composable that `remember`s must show bare SLOT tokens with NO enclosing group — the slots " +
        "land in whatever group the caller happens to be in.\n$report",
      rememberingValue != null,
    )
    assertEquals(
      "…and that declaration must still have zero groups of its own.\n$report",
      0,
      rememberingValue!!.actualGroupOpens,
    )
  }

  /**
   * ## Re-derivation 3: the `startDefaults` group
   *
   * A `@Composable`/CompositionLocal-valued default parameter makes Compose open a `startDefaults` group in
   * the callee. The producer has no `startDefaults` op, so an interpreted body of such a composable is one
   * group short before it even begins.
   *
   * The control: a composable with a constant default must not have the group, so the difference is
   * attributable to the default's shape.
   */
  @Test fun `re-derivation 3 - a Composable-valued default opens a defaults group the producer never emits`() {
    val withComposableDefault = requireNotNull(census.firstOrNull { ".WithComposableDefault(" in it.key }) {
      "corpus regression: WithComposableDefault missing\n$report"
    }
    val withConstDefault = requireNotNull(census.firstOrNull { ".WithConstDefault(" in it.key }) {
      "corpus regression: WithConstDefault missing\n$report"
    }
    println(
      "DEFAULTS CENSUS  composable-valued=${withComposableDefault.actualFull.map { it.kind }}\n" +
        "                 const-valued    =${withConstDefault.actualFull.map { it.kind }}",
    )

    assertTrue(
      "a `@Composable`-valued default must lower with a `startDefaults` group.\n$report",
      withComposableDefault.actualFull.any { it.kind == ComposeSlotShapeOracle.Kind.START_DEFAULTS },
    )
    assertTrue(
      "control: a CONSTANT default must NOT open one — otherwise the group is not attributable to the " +
        "default's shape and this test proves nothing.\n$report",
      withConstDefault.actualFull.none { it.kind == ComposeSlotShapeOracle.Kind.START_DEFAULTS },
    )
    assertTrue(
      "no PREDICTED shape anywhere in the corpus may contain a defaults group — the producer has no op for " +
        "it, so every such callee it converts is structurally one group short.\n$report",
      differential.none { f ->
        f.predicted.any {
          it.kind == ComposeSlotShapeOracle.Kind.START_DEFAULTS || it.kind == ComposeSlotShapeOracle.Kind.END_DEFAULTS
        }
      },
    )
  }

  /**
   * ## The loop group is coalescable
   *
   * Compose emits a loop's group as a coalescable one, materialised only when a later sibling in the same
   * group would otherwise be displaced: it emits the group if and only if something that touches the slot
   * table follows the loop in the same group (a composable call, another loop, a bare `remember`, or a value
   * composable, whose slot lands in the caller's group; see re-derivation 2). A statement that touches
   * nothing (`LoopThenPlainStatement`) does not count, and neither do slots written inside the loop body
   * (`LoopWithSlot`). When the loop is the last such thing in its group, Compose emits nothing.
   *
   * `LoopThenRemember` / `LoopThenValueComposable` are the shapes where an ungrouped loop would let an extra
   * group displace a slot rather than only a subtree; Compose materialises the group for both.
   *
   * Why it matters: an extra group re-identifies the loop's whole subtree, so every `remember` inside the
   * loop body would reset on each reload. `SlotKeyDiffer` compares only the funKey root's own slots and
   * ignores the group dimension, so the runtime gate would admit that silently.
   *
   * `OpStreamProducer.realizeLoopGroups` settles each site over the finished stream and writes
   * `LOOP_GROUP_NONE` where Compose emits nothing. Three assertions, in increasing strength: Compose's rule
   * is unchanged (if a future Compose emits the group unconditionally, `LoopForEach` flips to 1); the
   * producer's per-shape count equals it; and every loop shape the producer converts diffs with no group
   * edits at all.
   */
  @Test fun `Compose emits a loop group only when a sibling FOLLOWS the loop - and the producer agrees`() {
    val expected = mapOf(
      // the loop is the last slot-table-touching thing in its group → no group
      "LoopForEach" to 0,
      "LoopForEachIndexed" to 0,
      "LoopFor" to 0,
      "LoopWithSlot" to 0,
      "SiblingThenLoop" to 0,
      "LoopThenPlainStatement" to 0,
      "RepeatLoop" to 0,
      // something that touches the slot table follows the loop → Compose emits the group
      "LoopThenSibling" to 1,
      "LoopForThenSibling" to 1,
      "LoopWithSiblings" to 1,
      "LoopThenRemember" to 1,
      "LoopThenValueComposable" to 1,
      "RepeatThenSibling" to 1,
      // a `@Composable` lambda value after the loop: its invoke opens a restart group (op-52), a cached declaration
      // is `rememberComposableLambda`'s slot (op-53); a capture-free declaration is a static read and touches nothing
      "LoopThenAliasedLambdaCall" to 1,
      "LoopThenLocalLambdaDecl" to 1,
      "LoopThenLocalLambdaDeclOnly" to 1,
      "LoopThenFreeLocalLambdaDecl" to 0,
      // two sibling loops: the first is protected, the second is last ⇒ exactly one group between them
      "LoopThenLoop" to 1,
    )
    val measured = expected.keys.associateWith { name ->
      val f = requireNotNull(census.firstOrNull { ".$name(" in it.key }) { "corpus regression: $name\n$report" }
      f.actual.count { it.kind == ComposeSlotShapeOracle.Kind.START_REPLACE }
    }
    println("LOOP GROUP CENSUS (actual side): $measured")
    assertEquals("Compose's loop-group rule moved — re-measure before trusting OP_FOREACH\n$report", expected, measured)

    // …and the producer's realization agrees, shape for shape. Which shapes it converts is read off the
    // manifest, not hardcoded: the producer bails on `LoopFor` (an imperative loop) and `LoopThenRemember`
    // (assigns a var), so they pin Compose's rule but cannot themselves be compared.
    val converted = expected.keys.filter { name -> differential.any { ".$name(" in it.key } }
    assertTrue("the producer must convert at least one ungrouped loop shape\n$report", converted.isNotEmpty())
    assertTrue(
      "the producer must convert at least one GROUPED and one UNGROUPED shape, or 'it agrees' is vacuous\n$report",
      converted.any { expected.getValue(it) == 0 } && converted.any { expected.getValue(it) == 1 },
    )
    val predictedGroups = converted.associateWith { name ->
      differential.first { ".$name(" in it.key }.predicted.count { it.detail == "loop" }
    }
    println("LOOP GROUP CENSUS (predicted side): $predictedGroups")
    assertEquals(
      "the producer's loop-group realization must equal Compose's, shape for shape — an extra group " +
        "re-identifies the loop's subtree and a missing one lets a length change displace later siblings.\n$report",
      converted.associateWith { expected.getValue(it) },
      predictedGroups,
    )

    // The strongest form: no loop shape may diff with a group edit on either side. This catches a
    // realization that is right in count but wrong in position.
    val groupKinds = setOf(
      ComposeSlotShapeOracle.Kind.START_REPLACE,
      ComposeSlotShapeOracle.Kind.END_REPLACE,
    )
    val offenders = (converted + listOf("LoopInIfThenSibling"))
      .mapNotNull { name -> differential.firstOrNull { ".$name(" in it.key } }
      .filter { f -> f.edits.any { it.tok.kind in groupKinds } }
    assertTrue(
      "no converted loop shape may diff with a group edit. Offenders: ${offenders.map { it.key to it.label }}\n$report",
      offenders.isEmpty(),
    )
    // `LoopInIfThenSibling` is the boundary shape: the loop is last inside an `if` arm (its own replace
    // group) while a sibling follows the `if`. It is asserted through the diff above rather than through the
    // group counts, because its START_REPLACE count conflates the arms' groups with the loop's.
    val inIf = differential.firstOrNull { ".LoopInIfThenSibling(" in it.key }
    println(
      "LOOP-IN-IF: " +
        (inIf?.let { "${it.label}  predicted=${it.predicted}  actual=${it.actual}" } ?: "not converted"),
    )
  }

  /**
   * ## The loop-group rule at the content-lambda boundary
   *
   * In real apps a loop usually sits inside a content sub-stream rather than in a declaration's own
   * op-stream (`Row { options.forEachIndexed { … } }`). The differential above cannot see that class:
   * `predictedShapeOf` deliberately does not inline a content sub-stream, because that content runs in the
   * callee's group.
   *
   * With the content wrap on, `realizeLoopGroups` treats a content sub-stream as its own group context
   * (`siblingFollows = false`): what follows the call that takes the lambda is not a sibling of what is
   * inside it. If Compose realized the group there, the interpreted body would be one group short, which
   * displaces later siblings, so the rule is measured directly off the lambda's own bytecode.
   *
   * The two subjects differ in exactly one thing: whether a call follows the loop inside the lambda.
   */
  @Test fun `a loop last in a content lambda gets no group - one with a sibling after it does`() {
    val alone = loopGroupsInLambdaOf("LoopInContent")
    val followed = loopGroupsInLambdaOf("LoopInContentThenSibling")
    println("CONTENT-LAMBDA LOOP GROUPS  LoopInContent=$alone  LoopInContentThenSibling=$followed")

    assertTrue(
      "corpus regression: no lambda class found for the content subjects — the measurement is vacuous.\n$report",
      alone >= 0 && followed >= 0,
    )
    assertEquals(
      "a loop that is the LAST thing in a `@Composable` content lambda must get NO group — a content lambda " +
        "is its own group context, which is what `realizeLoopGroups` assumes for a content sub-stream. This " +
        "is the most common real-world loop shape.\n$report",
      0,
      alone,
    )
    assertEquals(
      "…and the control: a call FOLLOWING the loop inside the same lambda must materialise it, or the two " +
        "numbers are not measuring the coalescable rule at all.\n$report",
      1,
      followed,
    )
  }

  /**
   * `startReplaceGroup` calls across every lambda body Kotlin generated for `$name`, or `-1` when there is
   * none, i.e. the group count of that function's content lambda. Read straight off the class files rather
   * than through [ComposeSlotShapeOracle.ClassIndex], which resolves declarations and would return the
   * enclosing function (whose own body has no group here).
   *
   * Kotlin 2.x compiles lambdas with `invokedynamic` by default, so a lambda body is a private static
   * synthetic method named `<fn>$lambda$<n>` on the file class. Lambda classes are scanned too, so a
   * `-Xlambdas=class` build measures the same thing. The function's restart lambda matches the same prefix
   * and is deliberately included: it contains no groups, so it cannot move the number.
   */
  private fun loopGroupsInLambdaOf(name: String): Int {
    val prefix = "$name\$lambda$"
    var found = false
    var groups = 0
    compiled.classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
      val node = ComposeSlotShapeOracle.readClass(f) ?: return@forEach
      val ownedByName = "\$$name\$" in node.name
      for (m in node.methods) {
        if (!ownedByName && !m.name.startsWith(prefix)) continue
        found = true
        groups += ComposeSlotShapeOracle.actualShapeOf(m)
          .count { it.kind == ComposeSlotShapeOracle.Kind.START_REPLACE }
      }
    }
    return if (found) groups else -1
  }

  /**
   * ## Content descent: the instrument's own blind spot
   *
   * Without descent, both sides stop at a content lambda, so a declaration whose body is `Container { … }`
   * compares one token against one token and reads `MATCH` no matter what is inside. That is silence, not
   * agreement, and it is where most loops in a real app live.
   *
   * Two things have to hold, and they pull in opposite directions:
   *  1. descent must reveal: at least one corpus declaration must diff clean shallow and dirty descended;
   *  2. descent must not invent: the predicted side walks into a content sub-stream unconditionally, so an
   *     actual-side lambda body the oracle failed to resolve would turn that content into phantom
   *     `PREDICTED_ONLY` tokens. Every such body is tagged [ComposeSlotShapeOracle.Kind.LAMBDA_UNRESOLVED],
   *     and this asserts there are none.
   */
  @Test fun `content descent reveals what the shallow instrument called MATCH - and invents nothing`() {
    val revealed = differential.filter { deep ->
      deep.diverges && shallowDifferential.first { it.key == deep.key }.let { !it.diverges }
    }
    println("REVEALED BY DESCENT: " + revealed.map { it.simpleName to it.label })
    assertTrue(
      "descent must reveal at least one divergence the shallow instrument reported as clean, or the corpus " +
        "does not exercise it and no descended result can be trusted.\n$report",
      revealed.isNotEmpty(),
    )
    // …and the control pair: the same defect must read clean shallow and dirty descended, so "descent
    // reveals" is attributable to the depth of the defect and not to some other change.
    val shallowTail = shallowDifferential.first { ".TailInsideContent(" in it.key }
    val deepTail = differential.first { ".TailInsideContent(" in it.key }
    assertTrue(
      "the shallow instrument must call the wrapped defect MATCH — that is the blind spot being closed.\n" +
        "shallow=${shallowTail.label}\n$report",
      !shallowTail.diverges,
    )
    assertTrue(
      "…and the descended one must find it, with the SAME token class the unwrapped shape shows.\n" +
        "deep=${deepTail.label}\n$report",
      deepTail.edits.any {
        it.side == ComposeSlotShapeOracle.Edit.Side.ACTUAL_ONLY && it.tok.kind in SLOT_ISH
      },
    )
    val unread = census.filter { f ->
      f.actualFull.any { it.kind == ComposeSlotShapeOracle.Kind.LAMBDA_UNRESOLVED }
    }
    assertTrue(
      "every `@Composable` lambda body must be resolvable, or the predicted side's content descent has no " +
        "counterpart on the actual side and the diff INVENTS divergence. Offenders: ${unread.map { it.key }}\n$report",
      unread.isEmpty(),
    )
    // …and the converse control: descent must not turn a clean diff dirty for a shape with no content at all.
    val noContent = differential.filter { f -> f.predicted.none { it.detail == "content" } }
    assertEquals(
      "a declaration with no content lambda must diff IDENTICALLY under both instruments — otherwise descent " +
        "is changing something other than content.\n$report",
      noContent.map { it.key to it.label },
      noContent.map { d -> shallowDifferential.first { it.key == d.key }.let { it.key to it.label } },
    )
  }

  /**
   * ## An inline callee's content lambda does not follow the content-lambda loop rule
   *
   * `a loop last in a content lambda gets no group` measures a non-inline callee (`Container`), where the
   * content really is its own lambda body: last in the lambda means no group. Every real Compose layout is
   * `@Composable inline fun`, and the same two shapes behind one give different numbers:
   *
   * | shape | non-inline callee | inline callee |
   * |---|---|---|
   * | loop last in the content lambda | 0 | **1** |
   * | a call follows the loop | 1 | 1 |
   *
   * So Compose materialises the loop group for an inline callee's content unconditionally. The group
   * brackets the loop alone (in the `…ThenSibling` shape the trailing `Leaf` sits outside it), so it is the
   * loop's coalescable group and not the inline lambda's: when it closes the inlined lambda's scope, Compose
   * cannot see whether the inline callee emits anything after `content()`, and realizes conservatively.
   *
   * This test pins Compose's behaviour and prints the producer's answer; the producer side is gated by
   * `the loop group realized inside a content sub-stream is a DELIBERATE divergence`.
   */
  @Test fun `NEW - a loop last in an INLINE callee's content lambda DOES get a group`() {
    val alone = requireNotNull(census.firstOrNull { ".LoopInInlineContent(" in it.key }) { report }
    val followed = requireNotNull(census.firstOrNull { ".LoopInInlineContentThenSibling(" in it.key }) { report }
    val counts = mapOf(
      "LoopInInlineContent" to alone.actual.count { it.kind == ComposeSlotShapeOracle.Kind.START_REPLACE },
      "LoopInInlineContentThenSibling" to
        followed.actual.count { it.kind == ComposeSlotShapeOracle.Kind.START_REPLACE },
    )
    println("INLINE-CONTENT LOOP GROUPS: $counts")
    assertEquals(
      "Compose's inline-content loop rule moved. Both shapes must materialise exactly one loop group — the " +
        "'last in the lambda' escape that holds for a NON-inline callee does not hold here.\n$report",
      mapOf("LoopInInlineContent" to 1, "LoopInInlineContentThenSibling" to 1),
      counts,
    )
    // The group must bracket the loop, not the inlined lambda: in the `…ThenSibling` shape the trailing call
    // is outside it. Otherwise the pair above would equally fit "the inline lambda gets a group", which is a
    // different (and harmless) fact.
    val kinds = followed.actual.map { it.kind }
    assertEquals(
      "the trailing sibling must sit AFTER the group closes, or this measures the inlined lambda's group " +
        "rather than the loop's.\nshape=$kinds\n$report",
      listOf(
        ComposeSlotShapeOracle.Kind.START_REPLACE,
        ComposeSlotShapeOracle.Kind.CALL,
        ComposeSlotShapeOracle.Kind.END_REPLACE,
        ComposeSlotShapeOracle.Kind.CALL,
      ),
      kinds,
    )
    // …and the producer's own answer for this shape, so the comparison is stated in the producer's terms.
    val predictedLoopGroups = differential.firstOrNull { ".LoopInInlineContent(" in it.key }
      ?.predicted?.count { it.detail == "loop" }
    println("INLINE-CONTENT LOOP GROUPS (predicted side): $predictedLoopGroups  ← Compose says 1")
  }

  /**
   * ## The allow-list: the one place the producer is deliberately not the compiled shape
   *
   * This corpus is compiled with the content wrap's kill switch (`wrapContent` off). With the wrap on, as it
   * ships, a non-inline callee's content is a `ComposableLambdaImpl` and the divergence below is gone (see
   * `with the content wrap on no content-loop divergence remains`).
   *
   * With the wrap off, `realizeLoopGroups` threads `siblingFollows = true` into every bare content
   * sub-stream, so a loop that is last inside a content lambda keeps its group. Against the compiled
   * baseline of a non-inline callee that is a divergence (`a loop last in a content lambda gets no group`
   * measures 0 there), allowed on purpose for a runtime reason:
   *
   *  * A compiled call site's content is a `@Composable` lambda argument, so it becomes a
   *    `ComposableLambdaImpl` whose `invoke` opens a restart group. Everything the content emits therefore
   *    sits one level down, inside a group of its own.
   *  * The interpreted path builds a raw `(Composer, Int) -> Unit` and threads it straight into the callee's
   *    content parameter. Nothing on that path opens a group, so the content's ops are direct children of the
   *    callee's group (on a real `Recomposer` and slot table: compiled depth 4 vs interpreted depth 3, for
   *    both op-6 and op-18).
   *  * That group does protective work: with a loop last inside a callee that emits after `content()`, the
   *    callee's trailing sibling group is displaced and its `remember` comes back a new instance. A realized
   *    loop group restores the level the interpreted path lost.
   *
   * So the producer models the interpreted body here, not the compiled one. The allow-list is exactly one
   * declaration and is asserted to be exhaustive, so the same threading cannot silently add groups to
   * shapes nobody measured.
   *
   * The inline half needs no allow-list: Compose materialises an inline callee's content loop group
   * unconditionally (`NEW - a loop last in an INLINE callee's content lambda DOES get a group`), so for
   * `LoopInInlineContent` (the shape every `Column`/`Row`/`Box` takes) the same threading makes the
   * producer agree.
   */
  @Test fun `the loop group realized inside a content sub-stream is a DELIBERATE divergence`() {
    fun predictedLoopGroupEdits(f: ComposeSlotShapeOracle.Finding) = f.edits.filter {
      it.side == ComposeSlotShapeOracle.Edit.Side.PREDICTED_ONLY &&
        it.tok.kind == ComposeSlotShapeOracle.Kind.START_REPLACE && it.tok.detail == "loop"
    }
    val offenders = differential.filter { predictedLoopGroupEdits(it).isNotEmpty() }
    println("ALLOW-LISTED CONTENT-LOOP DIVERGENCES: " + offenders.map { it.simpleName to it.label })

    assertEquals(
      "the deliberate content-loop divergence must be EXACTLY the non-inline shape. Anything else here is " +
        "the threading leaking into a shape that was never measured — re-measure before allow-listing it.\n" +
        "$report",
      listOf("LoopInContent"),
      offenders.map { it.simpleName },
    )
    // …and it must be a group divergence only: the realized group may not displace anything in the diff.
    val loopInContent = differential.first { ".LoopInContent(" in it.key }
    assertEquals(
      "the allow-listed divergence must be exactly one predicted-only group PAIR. More than that means the " +
        "group landed somewhere other than around the loop.\n$report",
      listOf(
        ComposeSlotShapeOracle.Kind.START_REPLACE,
        ComposeSlotShapeOracle.Kind.END_REPLACE,
      ),
      loopInContent.edits
        .filter { it.side == ComposeSlotShapeOracle.Edit.Side.PREDICTED_ONLY }
        .map { it.tok.kind },
    )
    // The converse, and the reason the change is worth its allow-list: the inline shape agrees.
    val inline = differential.first { ".LoopInInlineContent(" in it.key }
    assertTrue(
      "an INLINE callee's content loop must diff with NO group edit on either side — Compose realizes " +
        "that group unconditionally, and unless the content sub-streams are threaded `siblingFollows = " +
        "true` the producer emits none, a whole-group divergence on the single most common " +
        "layout shape there is.\ninline=${inline.label}\n$report",
      inline.edits.none {
        it.tok.kind == ComposeSlotShapeOracle.Kind.START_REPLACE ||
          it.tok.kind == ComposeSlotShapeOracle.Kind.END_REPLACE
      },
    )
  }

  /**
   * The same corpus with the content wrap on, as it ships: a content its callee does not inline is built as
   * a `ComposableLambdaImpl`, a group of its own, so a loop last in it opens none, as in the compiled lambda
   * body, and the allow-listed divergence above is gone. The inline shape keeps agreeing: its content stays
   * bare.
   */
  @Test fun `with the content wrap on no content-loop divergence remains`() {
    val wrapped = RealComposePreK2Compiler.compile(
      workDir = File("build/slot-shape-oracle/corpus-wrap-${System.nanoTime()}").apply { mkdirs() },
      moduleName = "slot-shape-oracle-wrap",
      sources = mapOf("Corpus.kt" to CORPUS),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true", "wrapContent=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${wrapped.errors}", wrapped.exitOk)
    val wManifest = ComposeSlotShapeOracle.parseManifest(wrapped.opStreamManifest)
    val (findings, text) = buildReport(wManifest, ComposeSlotShapeOracle.ClassIndex(listOf(wrapped.classesDir)))
    val wDifferential = findings.filter { wManifest.streams.containsKey(it.key.hashCode()) }
    // Positive controls: both shapes converted, so an empty list below is a measurement, not an absence.
    assertTrue("LoopInContent converts\n$text", wDifferential.any { ".LoopInContent(" in it.key })
    assertTrue("LoopInInlineContent converts\n$text", wDifferential.any { ".LoopInInlineContent(" in it.key })
    val offenders = wDifferential.filter { f ->
      f.edits.any {
        it.tok.kind == ComposeSlotShapeOracle.Kind.START_REPLACE && it.tok.detail == "loop"
      }
    }
    assertEquals("no loop group may diverge on either side with the wrap on\n$text", emptyList<String>(), offenders.map { it.simpleName })
  }

  /**
   * A `@Composable` lambda value against the real lowering: a cached op-53 is `rememberComposableLambda`'s MEMO where
   * the declaration sits, an uncached one writes nothing (a static read), and op-52 over the local runs the body there.
   */
  @Test fun `a local composable lambda value diffs clean`() {
    for (name in listOf(
      "LoopThenAliasedLambdaCall",
      "LoopThenLocalLambdaDecl",
      "LoopThenLocalLambdaDeclOnly",
      "LoopThenFreeLocalLambdaDecl",
    )) {
      val f = requireNotNull(differential.firstOrNull { ".$name(" in it.key }) { "the producer must convert $name\n$report" }
      assertTrue("$name must diff clean: ${f.label}\n$report", !f.diverges)
    }
  }

  /**
   * The oracle must not invent divergence where there is none: a body whose every construct the producer
   * models exactly has to come out MATCH. Without this, "it finds divergences" is unfalsifiable.
   */
  @Test fun `a body the producer models exactly diffs clean`() {
    assertTrue(
      "at least one covered declaration must diff CLEAN, or the oracle is simply reporting noise.\n$report",
      differential.any { !it.diverges },
    )
    println("CLEAN: " + differential.filter { !it.diverges }.map { it.simpleName })
  }

  /** Every stream in the manifest must decode with the mirrored operand widths; a mis-walk invents findings. */
  @Test fun `every produced op-stream decodes with the mirrored operand widths`() {
    val undecodable = differential.filter { f ->
      f.predicted.any { it.kind == ComposeSlotShapeOracle.Kind.UNDECODABLE }
    }
    assertTrue(
      "an op-stream the oracle cannot walk makes its prediction meaningless. Offenders: " +
        undecodable.map { it.key to it.predicted.filter { t -> t.kind == ComposeSlotShapeOracle.Kind.UNDECODABLE } } +
        "\n$report",
      undecodable.isEmpty(),
    )
  }

  private val ComposeSlotShapeOracle.Finding.simpleName: String
    get() = key.substringBefore('(').substringAfterLast('.')

  private companion object {
    /** Tokens that occupy a slot in the enclosing group. */
    val SLOT_ISH = setOf(
      ComposeSlotShapeOracle.Kind.SLOT,
      ComposeSlotShapeOracle.Kind.CHANGED,
      ComposeSlotShapeOracle.Kind.MEMO,
    )

    lateinit var compiled: RealComposePreK2Compiler.Result
    lateinit var manifest: ComposeSlotShapeOracle.Manifest
    lateinit var index: ComposeSlotShapeOracle.ClassIndex

    /** Every eligible composable resolvable in bytecode, covered or not. Prediction is empty when uncovered. */
    lateinit var census: List<ComposeSlotShapeOracle.Finding>

    /** The subset with a real producer prediction: the differential proper. */
    lateinit var differential: List<ComposeSlotShapeOracle.Finding>

    /**
     * The same differential computed without content descent. Kept so "descent revealed X" is a comparison
     * of two measurements rather than a claim.
     */
    lateinit var shallowDifferential: List<ComposeSlotShapeOracle.Finding>
    lateinit var report: String

    /**
     * The corpus. Every callee is declared here because the harness classpath carries only
     * `compose-runtime`, so the shapes are exact and nothing is hidden behind a widget.
     */
    private val CORPUS = """
      package demo

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.MutableState
      import androidx.compose.runtime.compositionLocalOf
      import androidx.compose.runtime.key
      import androidx.compose.runtime.mutableStateOf
      import androidx.compose.runtime.remember

      object Sink { @JvmField var last: String = "" }

      val LocalTint = compositionLocalOf { 7 }

      // ── the leaves everything else addresses ─────────────────────────────────────────────────────
      @Composable fun Leaf(text: String) { Sink.last = text }
      @Composable fun Clickable(text: String, onClick: () -> Unit) { Sink.last = text }
      @Composable fun Container(content: @Composable () -> Unit) { content() }

      // ── SHAPE A: a lambda in argument position, in its four capture flavours ─────────────────────
      // The four shapes the runtime slot test covers, plus a capture-free PLAIN lambda as a fifth data point.
      @Composable fun MemoHoistedContent() { Container { Leaf("d") } }
      @Composable fun MemoZeroCapture() { Clickable("a", onClick = { }) }
      @Composable fun MemoParamCapture(label: String) { Clickable("b", onClick = { Sink.last = label }) }
      @Composable fun MemoLocalCapture(seed: String) {
        val local = seed + "!"
        Clickable("c", onClick = { Sink.last = local })
      }
      @Composable fun MemoCapturingContent(label: String) { Container { Leaf(label) } }
      // The Kotlin/Native slot test's `MemoZeroCapture`, copied shape-for-shape — two params, a statement before
      // the call, and a capture-free PLAIN lambda writing a top-level object's field. It exists to ISOLATE
      // the variable behind the JVM/KN difference on this row (see that test's KDoc): if this
      // costs the same as `MemoZeroCapture`, the lambda's SHAPE is not the difference.
      @Composable fun MemoZeroCaptureKnShape(seed: String, label: String) {
        Sink.last = seed
        Clickable(label, onClick = { Sink.last = "z" })
      }
      // How the cost SCALES — the rows a producer-side model has to get right per capture rather than per
      // shape.
      @Composable fun MemoTwoParamCapture(a: String, b: String) {
        Clickable("x", onClick = { Sink.last = a + b })
      }
      @Composable fun MemoTwoLocalCapture(seed: String) {
        val p = seed + "1"
        val q = seed + "2"
        Clickable("x", onClick = { Sink.last = p + q })
      }
      @Composable fun MemoParamAndLocalCapture(seed: String) {
        val p = seed + "1"
        Clickable("x", onClick = { Sink.last = p + seed })
      }

      // ── SHAPE B: value composables (a non-Unit return) ──────────────────────────────────────────
      @Composable fun rememberCounter(seed: Int): MutableState<Int> = remember { mutableStateOf(seed) }
      @Composable fun currentTint(): Int = LocalTint.current
      @Composable fun derivedLabel(seed: String): String = seed + LocalTint.current

      // ── SHAPE C: default parameters — one `@Composable`-valued, one constant (the control) ───────
      @Composable fun WithComposableDefault(tint: Int = LocalTint.current) { Leaf("t" + tint) }
      @Composable fun WithConstDefault(label: String = "k") { Leaf(label) }

      // ── ordinary bodies, so a clean diff is possible and the alphabet is exercised ───────────────
      @Composable fun PlainCalls() { Leaf("x"); Leaf("y") }
      @Composable fun WithRemember() { val s = remember { mutableStateOf(0) }; Leaf("r") }
      @Composable fun Conditional(flag: Boolean) { if (flag) { Leaf("t") } else { Leaf("f") } }
      @Composable fun Keyed(id: String) { key(id) { Leaf(id) } }
      // The three loop spellings, side by side — the producer converts only the `forEach` family, so whether
      // Compose groups them identically is a load-bearing question, not a curiosity.
      @Composable fun LoopForEach(items: List<String>) { items.forEach { Leaf(it) } }
      @Composable fun LoopForEachIndexed(items: List<String>) { items.forEachIndexed { _, s -> Leaf(s) } }
      @Composable fun LoopFor(items: List<String>) { for (s in items) { Leaf(s) } }
      @Composable fun LoopForThenSibling(items: List<String>) { for (s in items) { Leaf(s) }; Leaf("tail") }
      // …and the COUNT spelling (`OP_REPEAT`). op-49 is built on the claim that Compose lowers a `repeat`
      // exactly like a `forEach` — same coalescable loop group, same rule about a following sibling. That
      // claim is only worth what this oracle says it is, so both sides of the rule get a row.
      @Composable fun RepeatLoop(n: Int) { repeat(n) { Leaf("x") } }
      @Composable fun RepeatThenSibling(n: Int) { repeat(n) { Leaf("x") }; Leaf("tail") }
      // …and one whose body writes a RAW slot per iteration, which is the case a wrapping group would exist
      // for if Compose emitted one at all.
      @Composable fun LoopWithSlot(items: List<String>) {
        items.forEach { s -> val kept = remember { s }; Leaf(kept) }
      }
      // The EXACT shape `OpStreamInterpreter`'s OP_FOREACH KDoc describes a loop group on — a loop
      // with SIBLINGS on both sides, which is the case a wrapping group would protect. Verbatim so the
      // producer's claim is tested against its own stated evidence rather than a shape of our choosing.
      @Composable fun LoopWithSiblings(items: List<String>) {
        Leaf("head")
        items.forEach { Leaf(it) }
        Leaf("tail")
      }
      // …and the two one-sided variants, which is what pins WHICH side of the loop the group protects.
      @Composable fun SiblingThenLoop(items: List<String>) { Leaf("head"); items.forEach { Leaf(it) } }
      @Composable fun LoopThenSibling(items: List<String>) { items.forEach { Leaf(it) }; Leaf("tail") }
      // The two GROUPLESS slot writers that can follow a loop — a bare `remember`, and a value composable
      // (which this oracle re-derives as having no group of its own). If Compose does not materialise the
      // loop group for these, the interpreted body's extra group displaces a slot rather than just a subtree.
      @Composable fun LoopThenRemember(items: List<String>) {
        items.forEach { Leaf(it) }
        val tail = remember { "t" }
        Sink.last = tail
      }
      @Composable fun LoopThenValueComposable(items: List<String>) {
        items.forEach { Leaf(it) }
        val c = rememberCounter(0)
        Sink.last = "v" + c.value
      }
      // Two SIBLING loops. The first is followed by the second — whose own group is itself coalescable — so
      // this is what pins whether a FOLLOWING LOOP counts as a slot-table touch. If it does not, the first
      // loop's length change would displace the second loop's flat iterations.
      @Composable fun LoopThenLoop(a: List<String>, b: List<String>) {
        a.forEach { Leaf(it) }
        b.forEach { Leaf(it) }
      }
      // A `@Composable` lambda value after a loop: invoked alone (op-52 over a local holding a param), declared
      // capturing and invoked (a cached op-53), declared capture-free (an uncached op-53). The first two must count as
      // touching the slot table; the third is the control that an uncached op-53 does not. The first holds a PARAM,
      // not a lambda it builds: the actual side splices a lambda built in the body at the next composable call after
      // it, so one declared before the loop would read as the loop's first row.
      @Composable fun LoopThenAliasedLambdaCall(items: List<String>, content: @Composable () -> Unit) {
        val c = content
        items.forEach { Leaf(it) }
        c()
      }
      @Composable fun LoopThenLocalLambdaDecl(items: List<String>, label: String) {
        items.forEach { Leaf(it) }
        val c = @Composable { Leaf(label) }
        c()
      }
      @Composable fun LoopThenLocalLambdaDeclOnly(items: List<String>, label: String) {
        items.forEach { Leaf(it) }
        val c = @Composable { Leaf(label) }
      }
      @Composable fun LoopThenFreeLocalLambdaDecl(items: List<String>) {
        items.forEach { Leaf(it) }
        val c = @Composable { Leaf("x") }
      }
      // A statement that FOLLOWS the loop and writes nothing to the slot table — the control that separates
      // "something follows" from "something that TOUCHES THE SLOT TABLE follows".
      @Composable fun LoopThenPlainStatement(items: List<String>) {
        items.forEach { Leaf(it) }
        Sink.last = "x"
      }
      // The loop is last inside an `if` ARM — which is its OWN replace group — while a sibling follows the
      // `if`. This is what pins that the rule is about the enclosing GROUP, not about the whole body.
      @Composable fun LoopInIfThenSibling(flag: Boolean, items: List<String>) {
        if (flag) { items.forEach { Leaf(it) } }
        Leaf("tail")
      }
      // THE DOMINANT REAL SHAPE — `Column { events.forEachIndexed { … } }`, `Row { options
      // .forEachIndexed { … } }`. The loop is the only statement of a `@Composable` CONTENT lambda, which
      // the producer models as its own sub-stream. Both variants capture a param so neither is hoisted to a
      // `ComposableSingletons` static, i.e. each gets a real lambda class whose body can be read.
      @Composable fun LoopInContent(items: List<String>) { Container { items.forEach { Leaf(it) } } }
      @Composable fun LoopInContentThenSibling(items: List<String>) {
        Container { items.forEach { Leaf(it) }; Leaf("t") }
      }
      // …and the SAME two shapes behind an INLINE callee. Every real Compose layout (`Column`/`Row`/`Box`)
      // is `@Composable inline fun`, so its content is inlined into the CALLER's method and the loop ends up
      // in the caller's group, not in a lambda's. Whether that changes Compose's coalescable decision is the
      // difference between `realizeLoopGroups` being right and being wrong for the dominant real shape, so it
      // is measured rather than assumed.
      @Composable inline fun InlineContainer(content: @Composable () -> Unit) { content() }
      @Composable fun LoopInInlineContent(items: List<String>) {
        InlineContainer { items.forEach { Leaf(it) } }
      }
      @Composable fun LoopInInlineContentThenSibling(items: List<String>) {
        InlineContainer { items.forEach { Leaf(it) }; Leaf("t") }
      }
      @Composable fun ConsumesLocal() { Leaf("l" + LocalTint.current) }
      @Composable fun Nested() { Container { Container { Leaf("n") } } }
      // THE DESCENT CONTROL PAIR — the SAME defect at two depths. `MemoZeroCapture`'s memoization slot is
      // visible to any instrument; wrapped in a content lambda it is visible only to a DESCENDING one, because
      // the shallow instrument compares `CALL<content>` against `CALL<Container>` and reads MATCH. This
      // miniature is what makes "descent reveals things" falsifiable here, without building a whole sample
      // app.
      @Composable fun TailInsideContent() { Container { Clickable("a", onClick = { }) } }
    """

    @BeforeClass
    @JvmStatic
    fun analyzeCorpus() {
      val workDir = File("build/slot-shape-oracle/corpus-${System.nanoTime()}").apply { mkdirs() }
      compiled = RealComposePreK2Compiler.compile(
        workDir = workDir,
        moduleName = "slot-shape-oracle",
        sources = mapOf("Corpus.kt" to CORPUS),
        // Manifest pass only: the key-wrap pass is off, so the emitted bytecode is the untouched Compose
        // lowering (the "actual") and the manifest is the bare producer output (the "predicted").
        prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
        // The fixture inlines `remember`/`forEach` from the shipped JVM-11 jars.
        jvmTargetOverride = "11",
      )
      if (!compiled.exitOk) {
        report = "COMPILE FAILED:\n" + compiled.errors.joinToString("\n")
        manifest = ComposeSlotShapeOracle.Manifest(emptyMap(), emptyList(), "?", "?")
        index = ComposeSlotShapeOracle.ClassIndex(emptyList())
        census = emptyList()
        differential = emptyList()
        shallowDifferential = emptyList()
        return
      }
      manifest = ComposeSlotShapeOracle.parseManifest(compiled.opStreamManifest)
      index = ComposeSlotShapeOracle.ClassIndex(listOf(compiled.classesDir))
      val (findings, text) = buildReport(manifest, index)
      census = findings
      differential = findings.filter { manifest.streams.containsKey(it.key.hashCode()) }
      shallowDifferential = buildReport(manifest, index, descend = false).first
        .filter { manifest.streams.containsKey(it.key.hashCode()) }
      report = text
    }

    /** Analyze every declaration the manifest lists and render the report. */
    fun buildReport(
      manifest: ComposeSlotShapeOracle.Manifest,
      index: ComposeSlotShapeOracle.ClassIndex,
      descend: Boolean = true,
    ): Pair<List<ComposeSlotShapeOracle.Finding>, String> {
      val findings = mutableListOf<ComposeSlotShapeOracle.Finding>()
      val unresolved = mutableListOf<String>()
      val empty = ComposeSlotShapeOracle.OpStreamJson(0, IntArray(0), emptyList(), 0)
      for (decl in manifest.decls) {
        val resolution = index.resolve(decl.key)
        val entry = resolution.entry
        if (entry == null) {
          if (decl.covered) unresolved += "${decl.key} — ${resolution.why}"
          continue
        }
        val stream = manifest.streams[decl.funKey] ?: empty
        // Content descent is on by default: the curated corpus is the regression gate, so it gates the
        // instrument that ships, which walks into content lambdas on both sides.
        findings += ComposeSlotShapeOracle.analyze(
          decl.key,
          entry.owner,
          entry.method,
          stream,
          if (descend) index else null,
        )
      }
      val covered = findings.filter { manifest.streams.containsKey(it.key.hashCode()) }
      val text = buildString {
        append("╔══ DIFFERENTIAL ORACLE — ").append(manifest.module).append(" (status=").append(manifest.status)
          .append(")\n")
        append("║  declarations=").append(manifest.decls.size)
          .append("  covered=").append(manifest.covered.size)
          .append("  resolved-composables=").append(findings.size)
          .append("  with-prediction=").append(covered.size)
          .append("  unresolved-covered=").append(unresolved.size).append('\n')
        append("╠══ A. DIFFERENTIAL (declarations the producer converted)\n")
        for (f in covered.sortedBy { it.key }) append(f.render())
        append("╠══ B. ACTUAL-SIDE STRUCTURAL CENSUS (every composable, converted or not)\n")
        append(
          String.format("║  %-58s %-6s %-7s %-7s %-6s %s%n", "declaration", "value", "restart", "groups", "slots", "shape"),
        )
        for (f in findings.sortedBy { it.key }) {
          append(
            String.format(
              "║  %-58s %-6s %-7s %-7d %-6d %s%n",
              f.key.take(58),
              if (f.returnsValue) "yes" else "-",
              if (f.hasRestartGroup) "yes" else "NO",
              f.actualGroupOpens,
              f.actualFull.count {
                it.kind == ComposeSlotShapeOracle.Kind.SLOT ||
                  it.kind == ComposeSlotShapeOracle.Kind.CHANGED ||
                  it.kind == ComposeSlotShapeOracle.Kind.MEMO
              },
              f.actualFull.joinToString(" ") { it.kind.name },
            ),
          )
        }
        if (unresolved.isNotEmpty()) {
          append("╠══ C. COVERED BUT NOT RESOLVABLE IN BYTECODE (").append(unresolved.size).append(")\n")
          for (u in unresolved.take(60)) append("║  ").append(u).append('\n')
        }
        if (findings.size <= 40) {
          // Small corpora print the un-reduced call list too: every token above must be explainable from it,
          // which is what stops a token-mapping bug from being read as a producer defect.
          append("╠══ D. RAW CALL SEQUENCES (the un-reduced evidence behind every token above)\n")
          for (f in findings.sortedBy { it.key }) {
            append("║  ").append(f.key).append("\n║      ").append(f.rawCalls.joinToString(" ")).append('\n')
          }
        }
        append("╚══\n")
      }
      return findings to text
    }
  }
}
