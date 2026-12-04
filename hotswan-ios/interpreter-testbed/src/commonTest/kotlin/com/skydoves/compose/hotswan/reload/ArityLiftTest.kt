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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composer
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.internal.rememberComposableLambda
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The interpreter arity lift (3..18 value params). Explicit [interpretBlock3]..[interpretBlock18] blocks
 * match the native `ComposableLambda.invoke` overloads: single-`changed` `invoke(p1..pN, c, changed)`
 * for N ≤ 9 (Function3..Function11) and two-`changed` `invoke(p1..pN, c, changed, changed1)` for N in
 * 10..18 (Function13..Function21). An Array-holder unification is impossible at this seam because
 * `ComposableLambdaImpl.invoke` casts `_block` to the exact FunctionN type of its arity. Covers:
 *
 *  1. install routes every arity 3..18 (and still rejects > 18 and an out-of-arity [OP_LOAD_PARAM], so
 *     the `validateOpStream` param bound holds at the new arities);
 *  2. arity 9 (the single-`changed` ceiling) and arity 18 (the two-`changed` ceiling) run end to end
 *     through the real `rememberComposableLambda`/`invoke` machinery: the last live param is forwarded
 *     into the real compiled [Label] exit, live-param changes re-execute it, and its `remember` slot
 *     survives a reload;
 *  3. arity 10, the first two-`changed` overload (where `changed1` appears), drives [interpretBlock10]
 *     directly through `invoke(p1..p10, c, changed, changed1)`.
 */
class ArityLiftTest {

  private val key9 = hotswanFunKey("com.skydoves.compose.hotswan.reload.test.ArityNine")
  private val key18 = hotswanFunKey("com.skydoves.compose.hotswan.reload.test.ArityEighteen")

  /** What the hand-written high-arity baselines record (the pre-reload render proof). */
  private var baselineLast: String? = null

  /** Stable compiled-baseline stand-in for a 9-value-param composable (`invoke(p1..p9, c, changed)`). */
  private val baseline9: (Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Composer, Int) -> Any? =
    { _, _, _, _, _, _, _, _, p9, _, _ -> baselineLast = p9 as String? }

  /** Stable compiled-baseline stand-in for an 18-value-param composable (`invoke(p1..p18, c, changed, changed1)`). */
  private val baseline18: (
    Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?, Any?,
    Composer, Int, Int,
  ) -> Any? =
    { _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, p18, _, _, _ -> baselineLast = p18 as String? }

  /** The reload body for an N-arity block: forward the last live param (`params[N-1]`) into [Label]. */
  private fun forwardLastParamStream(arity: Int): OpStream =
    OpStream(intArrayOf(OP_LOAD_PARAM, arity - 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), emptyArray())

  @AfterTest
  fun tearDown() {
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    baselineLast = null
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun installRoutesEveryArity3Through18AndRejectsBeyondTheCeiling() {
    for (n in 3..18) {
      assertTrue(
        HotSwanBlocks.install(hotswanFunKey("test.Arity$n"), forwardLastParamStream(n), valueParamCount = n),
        "a well-formed stream must install at arity $n (interpretBlock$n routing)",
      )
    }
    // The validateOpStream param bound holds at the new arities: OP_LOAD_PARAM index == vpc is outside the
    // block's arity and is rejected (an out-of-arity live-param load would IndexOutOfBounds at render).
    assertFalse(
      HotSwanBlocks.install(hotswanFunKey("test.ArityOob"), forwardLastParamStream(6), valueParamCount = 5),
      "OP_LOAD_PARAM 5 must be rejected for a 5-param block (param bound holds at lifted arities)",
    )
    // 19 value params exceed the native ComposableLambda overload ceiling: rejected, baseline kept.
    assertFalse(
      HotSwanBlocks.install(hotswanFunKey("test.Arity19"), forwardLastParamStream(19), valueParamCount = 19),
      "arity 19 has no ComposableLambda.invoke overload — must reject (baseline kept, never crash)",
    )
  }

  @Test
  fun arity9SingleChangedCeilingForwardsLiveParamAndPreservesLabelSlot() = runComposition {
    val live9 = mutableStateOf("Live9-A")
    setContent {
      val block = HotSwanBlocks.blockFor(key9, baseline9)
      // The exact call the compiler emits for a 9-value-param reloadable: the last single-`changed` overload.
      rememberComposableLambda(key9, tracked = true, block = block)(
        "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", live9.value, currentComposer, 0,
      )
    }
    advance()
    assertEquals("Live9-A", baselineLast, "the 9-arity baseline rendered with the live 9th param")

    assertTrue(
      HotSwanBlocks.install(key9, forwardLastParamStream(9), valueParamCount = 9),
      "the 9-arity stream must install (interpretBlock9)",
    )
    advance()
    assertEquals("Live9-A", LabelRecorder.lastText, "params[8] (the LIVE 9th param) reached Label via OP_LOAD_PARAM")
    val token1 = LabelRecorder.rememberToken
    assertNotNull(token1, "Label did its OWN remember through the 9-arity block")

    // A live-param change re-executes the block; Label re-enters the same slot (state preserved).
    Snapshot.withMutableSnapshot { live9.value = "Live9-B" }
    advance()
    assertEquals("Live9-B", LabelRecorder.lastText, "the NEW live value flowed through the 9-arity block")
    assertSame(token1, LabelRecorder.rememberToken, "Label's remember slot persisted across the live-param change")
  }

  @Test
  fun arity18TwoChangedCeilingForwardsLiveParamAndPreservesSlotAcrossReload() = runComposition {
    val live18 = mutableStateOf("Live18-A")
    setContent {
      val block = HotSwanBlocks.blockFor(key18, baseline18)
      // The exact call the compiler emits for an 18-value-param reloadable: the two-`changed`
      // `invoke(p1..p18, c, changed, changed1)` overload (Function21, the native ceiling).
      rememberComposableLambda(key18, tracked = true, block = block)(
        "c1", "c2", "c3", "c4", "c5", "c6", "c7", "c8", "c9", "c10", "c11", "c12", "c13", "c14", "c15",
        "c16", "c17", live18.value, currentComposer, 0, 0,
      )
    }
    advance()
    assertEquals("Live18-A", baselineLast, "the 18-arity baseline rendered through the two-changed overload")

    assertTrue(
      HotSwanBlocks.install(key18, forwardLastParamStream(18), valueParamCount = 18),
      "the 18-arity stream must install (interpretBlock18)",
    )
    advance()
    assertEquals(
      "Live18-A",
      LabelRecorder.lastText,
      "params[17] (the LIVE 18th param) reached Label through the two-changed overload block",
    )
    val token1 = LabelRecorder.rememberToken
    assertNotNull(token1, "Label did its OWN remember through the 18-arity block")

    // A live-param change and a second install (a genuine reload): Label must re-enter the same slot.
    Snapshot.withMutableSnapshot { live18.value = "Live18-B" }
    assertTrue(HotSwanBlocks.install(key18, forwardLastParamStream(18), valueParamCount = 18))
    advance()
    assertEquals("Live18-B", LabelRecorder.lastText, "the NEW live value flowed through across the reload")
    assertSame(
      token1,
      LabelRecorder.rememberToken,
      "Label's remember slot persisted across the 18-arity reload (slot fidelity at the lifted ceiling)",
    )
  }

  @Test
  fun arity10FirstTwoChangedOverloadDrivesInterpretBlock10() = runComposition {
    // Arity 10 is the boundary where the ComposableLambda ABI switches to the two-`changed` overloads
    // (there is no Function12/single-changed 10-param invoke). Drive interpretBlock10 directly through
    // rememberComposableLambda + invoke(p1..p10, c, changed, changed1).
    val live10 = mutableStateOf("Live10-A")
    val block10 = interpretBlock10(forwardLastParamStream(10))
    setContent {
      rememberComposableLambda(0xA10, tracked = true, block = block10)(
        "b1", "b2", "b3", "b4", "b5", "b6", "b7", "b8", "b9", live10.value, currentComposer, 0, 0,
      )
    }
    advance()
    assertEquals("Live10-A", LabelRecorder.lastText, "params[9] reached Label through the first two-changed overload")
    val token1 = LabelRecorder.rememberToken
    assertNotNull(token1, "Label did its OWN remember through interpretBlock10")

    Snapshot.withMutableSnapshot { live10.value = "Live10-B" }
    advance()
    assertEquals("Live10-B", LabelRecorder.lastText, "the NEW live value flowed through interpretBlock10")
    assertSame(token1, LabelRecorder.rememberToken, "Label's slot persisted across the 10-arity re-execution")
  }
}
