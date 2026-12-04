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
@file:OptIn(org.jetbrains.kotlin.K1Deprecation::class)

package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.cli.common.config.addKotlinSourceRoot
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.config.addJvmClasspathRoots
import org.jetbrains.kotlin.cli.jvm.config.configureJdkClasspathRoots
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JVMConfigurationKeys
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Goldens for collection loops (`OP_FOREACH` = 30) and `key(…)` object-keyed groups (31/32).
 *
 * `items.forEach { Row(it) }` is an `IrCall` to a plain `kotlin.collections` function, so without these ops
 * it would fall through the producer's `isComposable()` exit gate and bail the whole body, leaving every
 * list-rendering screen uncoverable. These goldens pin the exact emitted shape (the runtime half is checked
 * against the compiled Compose baseline in `LoopOpsTest`), plus the boundary cases that must still bail.
 *
 * The op-stream vocabulary asserted here:
 *  - `[30, groupKey, bodyNestedConstIdx, itemSlot, indexSlot]`: pop the collection, run the body per element
 *    with the loop variables in local slots (`indexSlot = -1` ⇒ unbound), and, when the group is realized,
 *    one replace-group around the whole loop;
 *  - `[31, groupKey] … [32]`: pop the key object, open/close an object-keyed (movable) group.
 * Group keys are `"HotSwanLoop|<ordinal>".hashCode()` (`"HotSwanKeyed|<ordinal>"` for `key(…)`): distinct among
 * siblings, stable across edits that neither add nor remove a group above them.
 *
 * ## The loop group is conditional
 * `OpStreamProducer.realizeLoopGroups` mirrors Compose's coalescable-group rule: the group materialises if
 * and only if something that touches the slot table follows the loop inside the same group (measured over
 * eleven shapes in `ComposeSlotShapeOracleTest`). So most fixtures below, where the loop is the last thing in
 * its body, carry `OpStreamProducer.LOOP_GROUP_NONE` in the key operand, and only `ForEachOuterParamHost`
 * (a `Row(label)` follows) and `TwoLoopsHost`'s first loop (the second loop follows) carry a real key. The
 * ordinal is consumed either way, which is why `TwoLoopsHost`'s realized first loop is still ordinal 0 and its
 * unrealized second loop still consumed ordinal 1: a change in realization must never re-key a sibling.
 */
class OpStreamProducerLoopGoldenTest {

  private val OP_INVOKE_COMPOSABLE = 4
  private val OP_LOAD_CONST = 7
  private val OP_LOAD_PARAM = 8
  private val OP_INVOKE_COMPOSABLE_STACK = 9
  private val OP_INVOKE_GETTER = 11
  private val OP_STORE_LOCAL = 15
  private val OP_LOAD_LOCAL = 16
  private val OP_FOREACH = 30
  private val OP_INVOKE_REGISTERED = 13
  private val OP_IF_VALUE = 22
  private val OP_PUSH_NULL = 25
  private val OP_POP = 44
  private val OP_RETURN = 51
  private val IS_EMPTY_ID = "kotlin.text.isEmpty(kotlin.CharSequence)".hashCode()
  private val OP_REPEAT = 49
  private val OP_START_MOVABLE_GROUP = 31
  private val OP_END_MOVABLE_GROUP = 32

  /**
   * The producer's group-key formulas, re-derived here so a drift on either side fails this golden. Each
   * construct has its own prefix and its own conversion-wide ordinal space, so a loop key can never alias an
   * `if`-branch key (`"HotSwanIf|<n>|then"/"|else"`) emitted elsewhere in the same stream, and adding a
   * conditional cannot shift a loop's ordinal.
   */
  private fun groupKey(ordinal: Int): Int = "HotSwanLoop|$ordinal".hashCode()
  private fun keyedKey(ordinal: Int): Int = "HotSwanKeyed|$ordinal".hashCode()

  /** The `groupKey` of a loop whose group Compose does not materialise, read from the producer, not inlined. */
  private val NO_GROUP: Int = OpStreamProducer.LOOP_GROUP_NONE

  private val ROW_ID = "com.skydoves.compose.hotswan.reload.Row(kotlin.String)".hashCode()
  private val NUM_ROW_ID = "com.skydoves.compose.hotswan.reload.NumRow(kotlin.Int,kotlin.String)".hashCode()
  private val ITEM_TITLE_GETTER = "com.skydoves.compose.hotswan.reload.Item.title".hashCode()
  private val IDX_ROW_ID = "com.skydoves.compose.hotswan.reload.IdxRow(kotlin.Int)".hashCode()
  private val TICK_ID = "com.skydoves.compose.hotswan.reload.Tick()".hashCode()

  private val fixtures = mapOf(
    "Loops.kt" to """
      package com.skydoves.compose.hotswan.reload

      import androidx.compose.runtime.Composable
      import androidx.compose.runtime.key

      class Item(val id: String, val title: String)

      @Composable fun Row(text: String) { }
      @Composable fun NumRow(n: Int, text: String) { }

      // ── the shapes that must CONVERT ──────────────────────────────────────────────────────────────
      @Composable fun ForEachHost(items: List<String>) {
        items.forEach { Row(it) }
      }

      @Composable fun ForEachIndexedHost(items: List<String>) {
        items.forEachIndexed { i, s -> NumRow(i, s) }
      }

      // A getter hop on the loop variable — the dominant real shape (`items.forEach { Row(it.title) }`).
      @Composable fun ForEachGetterHost(items: List<Item>) {
        items.forEach { Row(it.title) }
      }

      // The loop body reads an ENCLOSING param as well as the loop variable (same-frame scoping).
      @Composable fun ForEachOuterParamHost(items: List<String>, label: String) {
        items.forEach { Row(it) }
        Row(label)
      }

      // The loop body reads an OUTER LOCAL bound before the loop — proves the SHARED slot counter (a fresh
      // per-scope counter would hand the loop variable slot 0 and clobber `first`).
      @Composable fun ForEachOuterLocalHost(items: List<Item>, first: Item) {
        val title = first.title
        items.forEach { Row(title) }
      }

      // key(item) { … } — the ONLY construct that asks for item identity.
      @Composable fun KeyedForEachHost(items: List<Item>) {
        items.forEach { key(it.id) { Row(it.title) } }
      }

      // Two sibling loops — their group keys must DIFFER (ordinals 0 and 1 at the same level).
      @Composable fun TwoLoopsHost(a: List<String>, b: List<String>) {
        a.forEach { Row(it) }
        b.forEach { Row(it) }
      }

      // A plain `for` over an Iterable rides op-30 exactly as `forEach` does.
      @Composable fun ForLoopHost(items: List<String>) {
        for (s in items) { Row(s) }
      }

      // ── the shapes that must still BAIL ───────────────────────────────────────────────────────────
      // A `for` over what op-30 cannot iterate (a String, an IntArray), or whose body leaves an iteration early.
      @Composable fun BailForOverString(text: String) { for (c in text) { Row(c.toString()) } }
      @Composable fun BailForOverIntArray(values: IntArray) { for (v in values) { Row(v.toString()) } }
      @Composable fun BailForContinue(items: List<String>) {
        for (s in items) { if (s.isEmpty()) continue; Row(s) }
      }
      @Composable fun ForExitHost(items: List<String>) {
        for (s in items) { if (s.isEmpty()) return; Row(s) }
      }
      // …and the same two, straight in the body, where no inner statement would refuse them first.
      @Composable fun BailForDirectReturn(items: List<String>) {
        for (s in items) { Row(s); return }
      }
      @Composable fun BailForDirectBreak(items: List<String>) {
        for (s in items) { Row(s); break }
      }

      // A CONDITIONAL early `return@forEach` is a per-iteration CONTINUE the linear op-stream cannot express.
      @Composable fun BailEarlyReturn(items: List<String>) {
        items.forEach { if (it.isEmpty()) return@forEach; Row(it) }
      }

      // …but a TRAILING `return@forEach` is the lambda's ordinary implicit tail (a no-op), so it CONVERTS —
      // pinned so the early-return guard can never be tightened into rejecting the common shape.
      @Composable fun TrailingReturnHost(items: List<String>) {
        items.forEach { Row(it); return@forEach }
      }

      // An unsupported body statement bails the whole enclosing body, as everywhere else.
      @Composable fun BailUnsupportedBody(items: List<String>, sink: Sink) {
        items.forEach { sink.text = it }
      }

      // A USER-DEFINED `forEach` extension must NOT be mistaken for the stdlib one. It carries the stdlib's
      // exact NAME and a one-lambda-param shape, and its receiver is deliberately NOT `Iterable` so overload
      // resolution can only pick THIS one — which means the PACKAGE half of `isCollectionsCall` is the only
      // thing rejecting it (the half that would otherwise have no coverage at all).
      class MyRows(val values: List<String>)
      inline fun MyRows.forEach(action: (String) -> Unit) { for (e in values) action(e) }
      @Composable fun BailForeignForEach(items: MyRows) {
        items.forEach { Row(it) }
      }

      // ── RECEIVER-TYPE gate: `kotlin.collections` declares forEach on receivers the RUNTIME cannot iterate
      //    (`is Iterable<*> / is Array<*>` matches neither), so converting them would install cleanly and
      //    render an EMPTY list — strictly worse than keeping the baseline. All must BAIL. ──
      @Composable fun BailIntArrayForEach(items: IntArray) {
        items.forEach { Row(it.toString()) }
      }
      @Composable fun BailMapForEach(items: Map<String, String>) {
        items.forEach { Row(it.key) }
      }
      @Composable fun BailIteratorForEach(items: Iterator<String>) {
        items.forEach { Row(it) }
      }

      // A NON-LOCAL `return` (legal because forEach is inline) aborts the ENCLOSING composable. Its value is
      // the same `Unit` object a lambda's implicit tail carries, so without a return-TARGET check it would be
      // silently dropped and the interpreter would render every remaining row AND everything after the loop.
      @Composable fun BailNonLocalReturn(items: List<String>) {
        items.forEach { Row(it); return }
        Row("after")
      }

      // Multi-key `key(a, b)` needs the compiler's joinKey — no op yet, documented gap.
      @Composable fun BailMultiKey(items: List<Item>) {
        items.forEach { key(it.id, it.title) { Row(it.title) } }
      }

      class Sink { var text: String = "" }

      // ── `repeat(n) { … }`, the COUNT loop (OP_REPEAT = 49) ─────────────────────────────────
      @Composable fun IdxRow(n: Int) { }
      @Composable fun Tick() { }

      @Composable fun RepeatHost() {
        repeat(3) { IdxRow(it) }
      }

      // The count is a PARAM, not a literal. This is the shape a "desugar to a constant list + OP_FOREACH"
      // encoding could never carry, and it is why op-49 takes its count off the stack.
      @Composable fun RepeatParamCountHost(n: Int) {
        repeat(n) { IdxRow(it) }
      }

      // The index is UNUSED — the dominant real shape (a row of dots, a skeleton placeholder). The slot is
      // still allocated and bound; nothing reads it.
      @Composable fun RepeatUnusedIndexHost() {
        repeat(4) { Tick() }
      }

      // A `repeat` and a `forEach` as SIBLINGS share ONE loop-ordinal space, so their group keys differ —
      // and the FIRST one's group is realized because a later sibling would be displaced by a length change.
      @Composable fun RepeatThenForEachHost(items: List<String>) {
        repeat(2) { Tick() }
        items.forEach { Row(it) }
      }

      // A repeat INSIDE a repeat — the inner loop's body converts in the outer body's scope, so its index
      // slot must not collide with the outer one.
      @Composable fun NestedRepeatHost() {
        repeat(2) { IdxRow(it) ; repeat(3) { IdxRow(it) } }
      }

      // ── the `repeat` shapes that must still BAIL ────────────────────────────────────────────────
      // A conditional early `return@repeat` is a per-iteration CONTINUE the linear op-stream cannot express.
      @Composable fun BailRepeatEarlyReturn() {
        repeat(3) { if (it == 0) return@repeat; Tick() }
      }

      // A NON-LOCAL `return` aborts the ENCLOSING composable, and its value is the same `Unit` the lambda's
      // implicit tail carries — silently dropped without the return-TARGET check.
      @Composable fun BailRepeatNonLocalReturn() {
        repeat(3) { Tick(); return }
        Tick()
      }

      // …but a TRAILING `return@repeat` is the ordinary implicit tail, so it CONVERTS.
      @Composable fun RepeatTrailingReturnHost() {
        repeat(2) { Tick(); return@repeat }
      }

      // An unsupported body statement bails the whole enclosing body, as everywhere else.
      @Composable fun BailRepeatUnsupportedBody(sink: Sink) {
        repeat(3) { sink.text = "x" }
      }
    """.trimIndent(),
    // A user-defined `repeat` with the stdlib's exact shape must not be mistaken for the intrinsic. It lives
    // in its own package so overload resolution can only pick this one, which means the package half of
    // `isKotlinRootCall` is the only thing rejecting it (the half that would otherwise have no coverage).
    "ForeignRepeat.kt" to """
      package com.skydoves.compose.hotswan.reload.foreign

      import androidx.compose.runtime.Composable

      @Composable fun ForeignTick() { }
      inline fun repeat(times: Int, action: (Int) -> Unit) { for (i in 0 until times) action(i) }

      @Composable fun BailForeignRepeat() {
        repeat(3) { ForeignTick() }
      }
    """.trimIndent(),
  )

  @Test
  fun producer_collectionLoops_matchGoldenOpStreams() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("loops"))
    assertTrue("compile failed: $messages", ok)

    // ── plain forEach: push the param, then `[30, key, nested, itemSlot=0, indexSlot=-1]`. The loop is the
    //    only statement, so nothing can be displaced by a length change and Compose emits no group: the
    //    key operand is the NO_GROUP sentinel (`ComposeSlotShapeOracleTest` measures `LoopForEach` at 0). ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("ForEachHost"),
    )

    // ── forEachIndexed: slots are allocated in the lambda's own param order (index, then item). ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 1, 0),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_LOCAL,
                0, // the index slot
                OP_LOAD_LOCAL,
                1, // the item slot
                OP_INVOKE_COMPOSABLE_STACK,
                NUM_ROW_ID,
                2,
              ),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("ForEachIndexedHost"),
    )

    // ── a getter hop off the loop variable: the loop var is an ordinary local to the rest of the producer. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_LOCAL,
                0,
                OP_INVOKE_GETTER,
                ITEM_TITLE_GETTER,
                OP_INVOKE_COMPOSABLE_STACK,
                ROW_ID,
                1,
              ),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("ForEachGetterHost"),
    )

    // ── the loop is one statement among others; an enclosing param still forwards after it. This is the one
    //    fixture here whose group is realized: `Row(label)` follows the loop in the same group, so a length
    //    change would displace it, which is the case Compose's coalescable group exists for. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 0, OP_FOREACH, groupKey(0), 0, 0, -1,
          OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1,
        ),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1),
              emptyList(),
              2,
            ),
          ),
        ),
        2,
      ),
      produced.getValue("ForEachOuterParamHost"),
    )

    // ── shared slot counter: `title` takes slot 0, so the loop variable must take slot 1. A per-scope
    //    counter would hand the loop variable slot 0 too and silently clobber `title` at render. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_PARAM, 1, OP_INVOKE_GETTER, ITEM_TITLE_GETTER, OP_STORE_LOCAL, 0,
          OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 1, -1,
        ),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1),
              emptyList(),
              2,
            ),
          ),
        ),
        2,
      ),
      produced.getValue("ForEachOuterLocalHost"),
    )

    // ── key(it.id) { Row(it.title) }: the movable group, inline in the loop body's stream. It draws from
    //    the `key(…)` ordinal space, which is separate from the loop's (and from the `if`-branch space), so
    //    the enclosing loop's ordinal 0 and this movable group's ordinal 0 are different keys entirely.
    //    The `key(…)` group is inside the loop body, so it cannot realize the loop's own group: what
    //    follows the loop in the enclosing group decides that, and here nothing does. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_LOCAL, 0,
                OP_INVOKE_GETTER, "com.skydoves.compose.hotswan.reload.Item.id".hashCode(),
                OP_START_MOVABLE_GROUP, keyedKey(0),
                OP_LOAD_LOCAL, 0,
                OP_INVOKE_GETTER, ITEM_TITLE_GETTER,
                OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1,
                OP_END_MOVABLE_GROUP,
              ),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("KeyedForEachHost"),
    )

    // ── two sibling loops. The first is followed by the second, so its group is realized; the second is the
    //    last slot-table-touching thing in the body, so Compose emits nothing for it (measured as
    //    `LoopThenLoop` = 1 group total in `ComposeSlotShapeOracleTest`). The second loop still consumed
    //    ordinal 1, which keeps the first loop's key at ordinal 0 no matter how realization moves, so a
    //    realized sibling can never be re-keyed by an unrelated edit. Distinct ordinals also keep two
    //    realized sibling loops from aliasing: same-key siblings would make Compose match the second loop's
    //    group against the first's on an insert/delete. ──
    val twoLoops = produced.getValue("TwoLoopsHost")!!
    assertEquals(
      listOf(
        OP_LOAD_PARAM, 0, OP_FOREACH, groupKey(0), 0, 0, -1,
        OP_LOAD_PARAM, 1, OP_FOREACH, NO_GROUP, 1, 1, -1,
      ),
      twoLoops.ops.toList(),
    )
  }

  @Test
  fun producer_unsupportedLoopShapes_bailToNull() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("loopbail"))
    assertTrue("compile failed: $messages", ok)
    for (fn in listOf(
      "BailForOverString", // a String is not Iterable: op-30 would iterate nothing
      "BailForOverIntArray", // an IntArray is not an object Array: same
      "BailForContinue", // a `continue` has no op
      "BailForDirectReturn", // the same, as the body's own statement: it must not read as a no-op tail
      "BailForDirectBreak", // a `break` as the body's own statement
      "BailEarlyReturn", // a conditional `return@forEach` is a per-iteration continue the stream can't express
      "BailUnsupportedBody", // an assignment inside the body bails the whole enclosing body
      "BailForeignForEach", // a user-defined forEach must not be mistaken for kotlin.collections.forEach
      "BailIntArrayForEach", // IntArray is not kotlin.Array: the runtime would iterate nothing
      "BailMapForEach", // Map is not Iterable: same silent-empty-render hazard
      "BailIteratorForEach", // Iterator is not Iterable: same
      "BailNonLocalReturn", // a non-local `return` aborts the enclosing composable; dropping it renders wrong
      "BailMultiKey", // key(a, b) needs joinKey: documented gap
    )) {
      assertTrue("$fn should have been seen by the producer", produced.containsKey(fn))
      assertNull("$fn is unsupported → must BAIL (null), saw ${produced[fn]}", produced[fn])
    }

    // A plain `for` over a List is the same loop as `forEach`: the collection pushed, the item in slot 0.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1), emptyList(), 1),
          ),
        ),
        1,
      ),
      produced.getValue("ForLoopHost"),
    )

    // A `return` inside the loop leaves the composable: op-51 in the exit-if's arm, and the runtime closes whatever the
    // loop opened on the way out (`EarlyReturnOpsTest`, against the compiled loop).
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_LOCAL, 0, OP_INVOKE_REGISTERED, IS_EMPTY_ID, 1, OP_IF_VALUE, 0, 1, OP_POP,
                OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1,
              ),
              listOf(
                Const.Nested(OpStreamModel(intArrayOf(OP_RETURN), emptyList(), 1)),
                Const.Nested(OpStreamModel(intArrayOf(OP_PUSH_NULL), emptyList(), 1)),
              ),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("ForExitHost"),
    )

    // The counterpart: a trailing return is the lambda's implicit tail and must not be rejected.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 0, 0, -1),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("TrailingReturnHost"),
    )
  }

  /**
   * The `key(…)` emission appends directly into the enclosing scope, so a bail partway through its block must
   * leave no residue; otherwise a half-open movable group would survive into a stream a later classifier
   * completed. `BailMultiKey`/`BailUnsupportedBody` above cover the bail; this pins that a body which bails
   * inside a key block does not corrupt a sibling conversion in the same compile (all fixtures share one
   * producer instance, and the group-key/slot counters are per-body).
   */
  @Test
  fun producer_loopGoldensAreStableAcrossRepeatedCompiles() {
    val first = compileAndProduce(freshWorkDir("loopstable1")).produced
    val second = compileAndProduce(freshWorkDir("loopstable2")).produced
    for (fn in listOf("ForEachHost", "KeyedForEachHost", "TwoLoopsHost", "ForEachOuterLocalHost")) {
      assertEquals("$fn must be byte-identical across compiles", first[fn], second[fn])
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // In-process K2 (FIR) JVM compiler, same shape as OpStreamProducerGoldenTest's.
  // ─────────────────────────────────────────────────────────────────────────────
  private data class Compiled(
    val success: Boolean,
    val messages: List<String>,
    val produced: Map<String, OpStreamModel?>,
  )

  /**
   * `repeat(n) { … }` → `[<count push>] [49, groupKey, bodyNestedConstIdx, indexSlot]`.
   *
   * `kotlin.repeat` is a plain `kotlin` function, so without op-49 it would fall through the `isComposable()`
   * exit gate and bail the whole body; it is a common `NON_COMPOSABLE_CALL` cause.
   *
   * op-49 is op-30 with the collection driver replaced by a count and the element slot removed, so these
   * goldens assert the same properties the `forEach` goldens above do (the coalescable group key, the consumed
   * ordinal, the shared slot space): the two are one shape with two drivers.
   */
  @Test
  fun producer_repeatLoops_matchGoldenOpStreams() {
    val (ok, messages, produced) = compileAndProduce(freshWorkDir("repeat"))
    assertTrue("compile failed: $messages", ok)

    // ── the canonical shape: push the literal count, then `[49, NO_GROUP, nested, indexSlot=0]`. The loop is
    //    the only statement, so nothing can be displaced by a count change and Compose emits no group. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_REPEAT, NO_GROUP, 1, 0),
        listOf(
          Const.I(3),
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, IDX_ROW_ID, 1),
              emptyList(),
              0,
            ),
          ),
        ),
        0,
      ),
      produced.getValue("RepeatHost"),
    )

    // ── the count is a live param. The one property that separates op-49 from desugaring a constant count
    //    into `[OP_BUILD_LIST] + OP_FOREACH`: the count is data on the stack, so any pushable Int rides it. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_PARAM, 0, OP_REPEAT, NO_GROUP, 0, 0),
        listOf(
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, IDX_ROW_ID, 1),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("RepeatParamCountHost"),
    )

    // ── the index is unused. The slot is still allocated and named in the operand: `repeat`'s action is
    //    always `(Int) -> Unit`, so unlike op-30's `indexSlot` there is no `-1` form to fall back to. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_REPEAT, NO_GROUP, 1, 0),
        listOf(
          Const.I(4),
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, TICK_ID, 0), emptyList(), 0),
          ),
        ),
        0,
      ),
      produced.getValue("RepeatUnusedIndexHost"),
    )

    // ── a repeat and a forEach as siblings: one ordinal space (0 then 1), and the repeat's group is realized
    //    because the forEach that follows it would be displaced by a count change. ──
    assertEquals(
      OpStreamModel(
        intArrayOf(
          OP_LOAD_CONST, 0, OP_REPEAT, groupKey(0), 1, 0,
          OP_LOAD_PARAM, 0, OP_FOREACH, NO_GROUP, 2, 1, -1,
        ),
        listOf(
          Const.I(2),
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, TICK_ID, 0), emptyList(), 1),
          ),
          Const.Nested(
            OpStreamModel(
              intArrayOf(OP_LOAD_LOCAL, 1, OP_INVOKE_COMPOSABLE_STACK, ROW_ID, 1),
              emptyList(),
              1,
            ),
          ),
        ),
        1,
      ),
      produced.getValue("RepeatThenForEachHost"),
    )

    // ── a repeat inside a repeat. Three properties at once, each mirroring op-30's:
    //    • the inner body converts in a child scope that shares the outer SlotSpace, so the inner index takes
    //      slot 1 and cannot clobber the outer one;
    //    • consts are per-scope: the inner count lands in the body stream's own const list, so the outer
    //      nested body is still const 1;
    //    • the inner loop's group is realized while the outer one's is not. `realizeLoopGroups` marks a loop
    //      body `siblingFollows = true` (the body repeats, so anything in it is followed by the next
    //      iteration), the one deliberate over-approximation, and op-49 inherits it by sharing the arm;
    //    • the inner loop takes ordinal 0 and the outer ordinal 1, because the ordinal is minted after the
    //      body converts: the rule that stops a bail inside a body from consuming one and re-keying siblings.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_REPEAT, NO_GROUP, 1, 0),
        listOf(
          Const.I(2),
          Const.Nested(
            OpStreamModel(
              intArrayOf(
                OP_LOAD_LOCAL, 0, OP_INVOKE_COMPOSABLE_STACK, IDX_ROW_ID, 1,
                OP_LOAD_CONST, 0, OP_REPEAT, groupKey(0), 1, 1,
              ),
              listOf(
                Const.I(3),
                Const.Nested(
                  OpStreamModel(
                    intArrayOf(OP_LOAD_LOCAL, 1, OP_INVOKE_COMPOSABLE_STACK, IDX_ROW_ID, 1),
                    emptyList(),
                    0,
                  ),
                ),
              ),
              0,
            ),
          ),
        ),
        0,
      ),
      produced.getValue("NestedRepeatHost"),
    )

    // A trailing `return@repeat` is the lambda's ordinary implicit tail, pinned so the early-return guard
    // can never be tightened into rejecting the common shape.
    assertEquals(
      OpStreamModel(
        intArrayOf(OP_LOAD_CONST, 0, OP_REPEAT, NO_GROUP, 1, 0),
        listOf(
          Const.I(2),
          Const.Nested(
            OpStreamModel(intArrayOf(OP_INVOKE_COMPOSABLE, TICK_ID, 0), emptyList(), 0),
          ),
        ),
        0,
      ),
      produced.getValue("RepeatTrailingReturnHost"),
    )

    // ── and the shapes that must still bail, each for a reason that is silently unfaithful if let through ──
    assertNull(produced.getValue("BailRepeatEarlyReturn"))
    assertNull(produced.getValue("BailRepeatNonLocalReturn"))
    assertNull(produced.getValue("BailRepeatUnsupportedBody"))
    assertNull(
      produced.getValue("BailForeignRepeat"),
    )
  }

  private fun compileAndProduce(workDir: File): Compiled {
    val srcDir = File(workDir, "src").apply { mkdirs() }
    val outDir = File(workDir, "classes").apply { mkdirs() }
    fixtures.forEach { (name, text) -> File(srcDir, name).writeText(text) }

    val messages = mutableListOf<String>()
    val collector = object : MessageCollector {
      override fun clear() {}
      override fun hasErrors(): Boolean = messages.any { it.startsWith("ERROR:") }
      override fun report(
        severity: CompilerMessageSeverity,
        message: String,
        location: CompilerMessageSourceLocation?,
      ) {
        messages += "${severity.name}: $message"
      }
    }

    val produced = LinkedHashMap<String, OpStreamModel?>()
    val disposable = Disposer.newDisposable("OpStreamProducerLoopGoldenTest")
    try {
      val configuration = CompilerConfiguration.create(messageCollector = collector).apply {
        put(CommonConfigurationKeys.MODULE_NAME, "op-stream-loop-test-module")
        put(JVMConfigurationKeys.OUTPUT_DIRECTORY, outDir)
        put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_17)
        put(
          CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
          LanguageVersionSettingsImpl(LanguageVersion.LATEST_STABLE, ApiVersion.LATEST_STABLE),
        )
        addJvmClasspathRoots(hostClasspath())
        addKotlinSourceRoot(srcDir.absolutePath)
        put(JVMConfigurationKeys.JDK_HOME, File(System.getProperty("java.home")))
        configureJdkClasspathRoots()
      }
      configuration.registerIrExtensionsForTest(LoopProducerCaptureExtension(produced))
      val ok = compileForTest(configuration, disposable)
      return Compiled(ok, messages.toList(), produced.toMap())
    } finally {
      Disposer.dispose(disposable)
    }
  }

  private fun hostClasspath(): List<File> =
    System.getProperty("java.class.path").orEmpty()
      .split(File.pathSeparator)
      .filter { it.isNotBlank() }
      .map { File(it) }
      .filter { it.exists() }

  private fun freshWorkDir(name: String): File =
    File("build/op-stream-producer-test/$name-${System.nanoTime()}").apply {
      deleteRecursively()
      mkdirs()
    }
}

/** Read-only extension: runs the producer over every top-level function and records name → model (or null). */
@OptIn(UnsafeDuringIrConstructionAPI::class)
private class LoopProducerCaptureExtension(
  private val sink: MutableMap<String, OpStreamModel?>,
) : IrGenerationExtension {
  override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
    for (file in moduleFragment.files) {
      for (decl in file.declarations) {
        if (decl is IrSimpleFunction) {
          sink[decl.name.asString()] = OpStreamProducer.bodyToOpStream(decl)
        }
      }
    }
  }
}
