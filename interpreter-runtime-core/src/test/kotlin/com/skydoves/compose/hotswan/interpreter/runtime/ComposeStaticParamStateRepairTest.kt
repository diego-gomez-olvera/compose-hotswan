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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A composable call that pushes a hardcoded `$changed` with `ParamState.Static` fields, such as
 * `LazyVerticalGrid(contentPadding = PaddingValues(26.dp))`, must still reload when the argument
 * changes, on the literal fast path and on a full reload.
 *
 * The facts the fixtures below encode, read with `javap`:
 *
 *  * an interpreted caller pushes a hardcoded `sipush 3120` as the `$changed` argument of
 *    `LazyGridDslKt.LazyVerticalGrid(GridCells, Modifier, LazyGridState, PaddingValues,
 *    Z, Arrangement$Vertical, Arrangement$Horizontal, FlingBehavior, Z, OverscrollEffect,
 *    Function1, Composer, I, I, I)`. `3120 = 0b110000110000`, so param1 (`modifier`) and param3
 *    (`contentPadding`) both carry `ParamState.Static` (`0b011`) and param0 (`columns`) carries
 *    `Uncertain` (`0b000`).
 *  * foundation 1.11.0 `LazyVerticalGrid`'s prologue only calls `Composer.changed(p)` when
 *    `$changed and (0b011 shl s) == 0`, and `rememberLazyGridMeasurePolicy`'s intrinsic remember
 *    only re-evaluates when `($changed and (0b011 shl s)) == (0b010 shl s)` (or its
 *    `changed()`-calling branch, taken only for `Uncertain`/`Unknown`). Static satisfies neither.
 *  * so the slot table holds no standalone `PaddingValues` slot at all (there is nothing to
 *    compare), while `columns` (Uncertain) does own a real `GridCells$Fixed` slot.
 *
 * The repair therefore turns Static into Different, never into `Uncertain`: Different re-evaluates
 * the remember while taking the same no-`Composer.changed()` branches, so it consumes no slot and
 * leaves the callee's slot layout bit-for-bit identical. `Uncertain` would allocate one extra slot
 * for one pass and desync every following slot in that group.
 */
class ComposeStaticParamStateRepairTest {

  private val composer = "Landroidx/compose/runtime/Composer;"

  /** The `LazyVerticalGrid` descriptor, in `Descriptors.parsed` form. */
  private fun lazyVerticalGridParams(): List<String> = listOf(
    "Landroidx/compose/foundation/lazy/grid/GridCells;",
    "Landroidx/compose/ui/Modifier;",
    "Landroidx/compose/foundation/lazy/grid/LazyGridState;",
    "Landroidx/compose/foundation/layout/PaddingValues;",
    "Z",
    "Landroidx/compose/foundation/layout/Arrangement\$Vertical;",
    "Landroidx/compose/foundation/layout/Arrangement\$Horizontal;",
    "Landroidx/compose/foundation/gestures/FlingBehavior;",
    "Z",
    "Landroidx/compose/foundation/OverscrollEffect;",
    "Lkotlin/jvm/functions/Function1;",
    composer,
    "I", "I", "I",
  )

  private fun stateOf(changed: Int, paramIndex: Int): Int = (changed ushr (1 + 3 * paramIndex)) and 0b111

  @Test
  fun `a changed mask of 3120 loses both Static fields and keeps everything else`() {
    val repaired = voidStaticParamStateFields(3120)
    assertEquals("param1 (modifier) Static -> Different", 0b010, stateOf(repaired, 1))
    assertEquals("param3 (contentPadding) Static -> Different", 0b010, stateOf(repaired, 3))
    assertEquals("param0 (columns) stays Uncertain", 0b000, stateOf(repaired, 0))
    assertEquals("param2 (state) stays Uncertain", 0b000, stateOf(repaired, 2))
    assertEquals("exactly two bits cleared", 3120 - 16 - 1024, repaired)
  }

  @Test
  fun `Same, Different, Uncertain and Unknown are runtime facts and must be preserved`() {
    // param0=Same, param1=Different, param2=Uncertain, param3=Unknown, param4=Static.
    val changed = (0b001 shl 1) or (0b010 shl 4) or (0b000 shl 7) or (0b100 shl 10) or (0b011 shl 13)
    val repaired = voidStaticParamStateFields(changed)
    assertEquals(0b001, stateOf(repaired, 0))
    assertEquals(0b010, stateOf(repaired, 1))
    assertEquals(0b000, stateOf(repaired, 2))
    assertEquals(0b100, stateOf(repaired, 3))
    assertEquals("only the Static field moves", 0b010, stateOf(repaired, 4))
  }

  @Test
  fun `bit 0 - the caller's force flag - is never touched`() {
    assertEquals(1, voidStaticParamStateFields(1) and 1)
    assertEquals(1, voidStaticParamStateFields((0b011 shl 1) or 1) and 1)
    assertEquals(0, voidStaticParamStateFields(0b011 shl 1) and 1)
  }

  @Test
  fun `LazyVerticalGrid - only the first two trailing ints are changed, the third is default`() {
    // 11 value params ⇒ changedParamCount = 2, defaultParamCount = 1 ⇒ trailing ints = 3.
    // 1012 is a real caller's `$default` (state/reverseLayout/arrangements/fling/
    // userScrollEnabled/overscroll defaulted). It must survive byte-identical: it decides which
    // parameters take their default value, so a single flipped bit changes the rendered call.
    val args = arrayOf<Any?>(
      null, null, null, null, false, null, null, null, false, null, null, null,
      3120, 0b011 shl 1, 1012,
    )
    voidStaticComposeParamStates(lazyVerticalGridParams(), args, thisParams = 0)
    assertEquals("\$changed repaired", 3120 - 16 - 1024, args[12])
    assertEquals("\$changed1 repaired", 0b010 shl 1, args[13])
    assertEquals("\$default untouched", 1012, args[14])
  }

  @Test
  fun `a member composable counts its dispatch receiver toward changedParamCount`() {
    // 10 descriptor params + `this` = 11 ⇒ 2 `$changed` ints, 1 `$default`.
    val params = (0 until 10).map { "Ljava/lang/Object;" } + listOf(composer, "I", "I", "I")
    val args = arrayOfNulls<Any?>(14)
    for (i in 0 until 10) args[i] = null
    args[11] = 0b011 shl 1
    args[12] = 0b011 shl 1
    args[13] = 0b011 shl 1 // the `$default`: must not be rewritten
    voidStaticComposeParamStates(params, args, thisParams = 1)
    assertEquals(0b010 shl 1, args[11])
    assertEquals(0b010 shl 1, args[12])
    assertEquals(0b011 shl 1, args[13])
  }

  @Test
  fun `a plain single-changed composable rewrites exactly one int`() {
    val params = listOf("Ljava/lang/String;", composer, "I")
    val args = arrayOf<Any?>("x", null, 0b011 shl 1)
    voidStaticComposeParamStates(params, args, thisParams = 0)
    assertEquals(0b010 shl 1, args[2])
  }

  @Test
  fun `non-composable and malformed shapes are left completely alone`() {
    // No Composer parameter at all.
    val plain = arrayOf<Any?>(3120)
    voidStaticComposeParamStates(listOf("I"), plain, thisParams = 0)
    assertArrayEquals(arrayOf<Any?>(3120), plain)

    // Composer is the last parameter: no `$changed` to speak of.
    val noChanged = arrayOf<Any?>(null)
    voidStaticComposeParamStates(listOf(composer), noChanged, thisParams = 0)
    assertArrayEquals(arrayOf<Any?>(null), noChanged)

    // A non-int trails the Composer ⇒ not the Compose convention ⇒ bail out.
    val notInts = arrayOf<Any?>(null, "nope")
    voidStaticComposeParamStates(listOf(composer, "Ljava/lang/String;"), notInts, thisParams = 0)
    assertArrayEquals(arrayOf<Any?>(null, "nope"), notInts)

    // 1 value param ⇒ 1 `$changed` + at most 1 `$default`; three trailing ints is a shape we do
    // not recognise, so nothing may be rewritten (a mis-split would corrupt `$default`).
    val tooMany = arrayOf<Any?>(null, null, 0b011 shl 1, 0b011 shl 1, 0b011 shl 1)
    voidStaticComposeParamStates(
      listOf("Ljava/lang/String;", composer, "I", "I", "I"),
      tooMany,
      thisParams = 0,
    )
    assertArrayEquals(arrayOf<Any?>(null, null, 0b011 shl 1, 0b011 shl 1, 0b011 shl 1), tooMany)
  }

  @Test
  fun `the repair is idempotent and a no-op once no Static field remains`() {
    val once = voidStaticParamStateFields(3120)
    assertEquals(once, voidStaticParamStateFields(once))
    assertEquals(0, voidStaticParamStateFields(0))
  }

  // ── the ComposableLambda boundary ──
  //
  // `javap` of an interpreted caller invoking a composable lambda with a literal argument:
  //
  //     214: invokestatic  java/lang/Integer.valueOf         // p1 = literalInt("…:7863", 26)
  //     218: bipush 6                                        // $changed, hardcoded: slot0 = Static
  //     220: bipush 112 / iload_3 / iconst_3 / ishl / iand    // slot1 = the lambda instance
  //     226: ior / 227: Integer.valueOf
  //     230: invokeinterface kotlin/jvm/functions/Function3.invoke:(LObject;LObject;LObject;)LObject;
  //
  // and the consumer lambda:
  //
  //     12: iload 9 / bipush 6 / iand / ifne 42     -> Composer.changed(hsPad) is never called
  //     139: iload 10 / bipush 14 / iand / iconst_4 / if_icmpne  -> invalid == ($dirty and 14 == 4)
  //
  // so `Different` is the one value that re-arms the intrinsic remember while still skipping the
  // `changed()` branch.

  private class FakeComposer

  private val objects = { n: Int -> (0 until n).map { OBJECT_PARAM_DESC } }
  private val isComposer: (Any?) -> Boolean = { it is FakeComposer }

  @Test
  fun `a Function3 content call site loses the argument's Static and keeps the lambda's`() {
    // `content(26)`: slot0 = the Static literal, slot1 = the lambda instance (Static too, forwarded
    // from the caller's own $dirty by `112 and (dirty shl 3)`).
    val changed = (0b011 shl 1) or (0b011 shl 4)
    val args = arrayOf<Any?>(96, FakeComposer(), changed)
    assertTrue(voidStaticComposeLambdaParamStates(objects(3), args, isComposer))
    assertEquals("slot0 (the argument) Static -> Different", 0b010, stateOf(args[2] as Int, 0))
    assertEquals("slot1 (the lambda instance) untouched", 0b011, stateOf(args[2] as Int, 1))
    assertEquals("and the invalidation test now passes", 4, (args[2] as Int) and 0b1110)
  }

  @Test
  fun `a zero-arg composable lambda is recognised and left byte-identical`() {
    // The usual natural Static: an `invoke(composer, 6)` site where slot0 is the lambda instance.
    // `ComposableLambdaImpl.invoke` calls `Composer.changed(this)` unconditionally there, so nothing
    // is withheld and nothing may move.
    val args = arrayOf<Any?>(FakeComposer(), 6)
    assertTrue(voidStaticComposeLambdaParamStates(objects(2), args, isComposer))
    assertEquals(6, args[1])
  }

  @Test
  fun `the nine-param overload is the last single-changed one and Function12 does not exist`() {
    // ComposableLambda implements Function2..Function11 (N <= 9) then Function13..Function22
    // (N >= 10). Function12 is absent from that interface list, so an arity-12 `invoke` can only be
    // some other Function12, never a composable lambda, so bail out.
    val nine = Array<Any?>(11) { null }
    nine[9] = FakeComposer()
    nine[10] = (0 until 9).fold(0) { acc, s -> acc or (0b011 shl (1 + 3 * s)) } or (0b011 shl 28)
    assertTrue(voidStaticComposeLambdaParamStates(objects(11), nine, isComposer))
    for (s in 0 until 9) assertEquals("slot $s repaired", 0b010, stateOf(nine[10] as Int, s))
    assertEquals("slot 9 = the lambda instance, untouched", 0b011, stateOf(nine[10] as Int, 9))

    val twelve = Array<Any?>(12) { null }
    twelve[10] = FakeComposer()
    twelve[11] = 0b011 shl 1
    assertFalse(voidStaticComposeLambdaParamStates(objects(12), twelve, isComposer))
    assertEquals(0b011 shl 1, twelve[11])
  }

  @Test
  fun `the two-changed overloads split at slot 10`() {
    // Function13 = 10 params + Composer + changed + changed1. `changed1`'s own field 0 is slot 10,
    // which for 10 real params is the lambda instance, so `changed1` must not move at all.
    val args = Array<Any?>(13) { null }
    args[10] = FakeComposer()
    args[11] = (0 until 10).fold(0) { acc, s -> acc or (0b011 shl (1 + 3 * s)) }
    args[12] = 0b011 shl 1
    assertTrue(voidStaticComposeLambdaParamStates(objects(13), args, isComposer))
    for (s in 0 until 10) assertEquals("slot $s repaired", 0b010, stateOf(args[11] as Int, s))
    assertEquals("changed1 (slot 10 = the lambda) untouched", 0b011 shl 1, args[12])

    // Function14 = 11 real params ⇒ slot 10 is a real parameter and slot 11 is the lambda.
    val eleven = Array<Any?>(14) { null }
    eleven[11] = FakeComposer()
    eleven[12] = 0b011 shl 1
    eleven[13] = (0b011 shl 1) or (0b011 shl 4)
    assertTrue(voidStaticComposeLambdaParamStates(objects(14), eleven, isComposer))
    assertEquals(0b010 shl 1, eleven[12])
    assertEquals("slot 10 repaired", 0b010, stateOf(eleven[13] as Int, 0))
    assertEquals("slot 11 = the lambda, untouched", 0b011, stateOf(eleven[13] as Int, 1))
  }

  @Test
  fun `every shape that is not provably a composable-lambda invoke bails out untouched`() {
    val static0 = 0b011 shl 1

    // A typed (non-bridge) descriptor: `voidStaticComposeParamStates` owns that one.
    val typed = arrayOf<Any?>(null, FakeComposer(), static0)
    assertFalse(voidStaticComposeLambdaParamStates(listOf(OBJECT_PARAM_DESC, composer, "I"), typed, isComposer))
    assertEquals(static0, typed[2])

    // No Composer anywhere in the trailing run: a plain `Function3.invoke(a, b, c)`.
    val plain = arrayOf<Any?>("a", "b", static0)
    assertFalse(voidStaticComposeLambdaParamStates(objects(3), plain, isComposer))
    assertEquals(static0, plain[2])

    // Composer present but the last argument is not an int.
    val notInt = arrayOf<Any?>(null, FakeComposer(), "nope")
    assertFalse(voidStaticComposeLambdaParamStates(objects(3), notInt, isComposer))
    assertEquals("nope", notInt[2])

    // Composer in the right place for the 2-int shape but only 9 real params ⇒ not an overload
    // that exists; the 1-int reading already rejected it because args[n-2] is an Int, not a Composer.
    val bogus = Array<Any?>(12) { null }
    bogus[9] = FakeComposer()
    bogus[10] = static0
    bogus[11] = static0
    assertFalse(voidStaticComposeLambdaParamStates(objects(12), bogus, isComposer))
    assertEquals(static0, bogus[10])
    assertEquals(static0, bogus[11])

    // Beyond Function22 (`FunctionN.invoke(Object[])`): not a shape ComposableLambda implements.
    val huge = Array<Any?>(23) { null }
    huge[21] = FakeComposer()
    huge[22] = static0
    assertFalse(voidStaticComposeLambdaParamStates(objects(23), huge, isComposer))
    assertEquals(static0, huge[22])

    // Arity 1 and 0: nothing to decode.
    val one = arrayOf<Any?>(static0)
    assertFalse(voidStaticComposeLambdaParamStates(objects(1), one, isComposer))
    assertFalse(voidStaticComposeLambdaParamStates(emptyList(), arrayOf(), isComposer))

    // params/args length disagreement (a caller bug) must never be papered over.
    val skewed = arrayOf<Any?>(null, FakeComposer(), static0)
    assertFalse(voidStaticComposeLambdaParamStates(objects(2), skewed, isComposer))
    assertEquals(static0, skewed[2])
  }

  @Test
  fun `the lambda repair preserves the force bit and every non-Static field, and is idempotent`() {
    val changed = 1 or (0b001 shl 1) or (0b100 shl 4) or (0b011 shl 7)
    val args = arrayOf<Any?>(null, null, null, FakeComposer(), changed)
    assertTrue(voidStaticComposeLambdaParamStates(objects(5), args, isComposer))
    val out = args[4] as Int
    assertEquals("force bit", 1, out and 1)
    assertEquals(0b001, stateOf(out, 0))
    assertEquals(0b100, stateOf(out, 1))
    assertEquals(0b010, stateOf(out, 2))
    val again = arrayOf<Any?>(null, null, null, FakeComposer(), out)
    assertTrue(voidStaticComposeLambdaParamStates(objects(5), again, isComposer))
    assertEquals(out, again[4])
  }

  @Test
  fun `voidStaticParamStateFieldsBelow is the bounded form of the whole-int rewrite`() {
    val all = (0 until COMPOSE_SLOTS_PER_INT).fold(0) { acc, s -> acc or (0b011 shl (1 + 3 * s)) }
    assertEquals(voidStaticParamStateFields(all), voidStaticParamStateFieldsBelow(all, COMPOSE_SLOTS_PER_INT))
    assertEquals("nothing below slot 0", all, voidStaticParamStateFieldsBelow(all, 0))
    val two = voidStaticParamStateFieldsBelow(all, 2)
    assertEquals(0b010, stateOf(two, 0))
    assertEquals(0b010, stateOf(two, 1))
    for (s in 2 until COMPOSE_SLOTS_PER_INT) assertEquals(0b011, stateOf(two, s))
  }
}
