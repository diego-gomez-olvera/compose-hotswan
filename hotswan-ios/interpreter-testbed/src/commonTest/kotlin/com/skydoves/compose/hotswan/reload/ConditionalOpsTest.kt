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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Conditional execution (`if`) in the op-stream, driven through a real Compose composition.
 *
 * Value conditional: an interpreted `if (cond) A else B` (op 22, [OP_IF_VALUE]) whose branches are plain
 * values selects the right branch for both condition values and hands the selected value to a real
 * compiled `@Composable` exit ([Label]). It opens no composer group (nothing composable is conditionally
 * emitted), so it is slot-neutral. The condition is a live `CompositionLocal<Boolean>` (op 10), so
 * flipping the provider re-invalidates the interpreted body and the other branch's value flows through.
 *
 * Composable conditional: an interpreted `if (cond) A() else B()` (op 29, [OP_IF]) where the branches
 * conditionally emit `@Composable`s. Each branch runs between `startReplaceGroup(distinctKey)` and
 * `endReplaceGroup()`, which is what the Compose compiler lowers `if` to, so a condition flip removes the
 * old branch's slots and inserts the new branch's without corrupting the slot table. The test flips the
 * condition repeatedly in both directions and asserts:
 *  - the on-screen composable swaps A↔B correctly ([LabelRecorder.lastText]);
 *  - a sibling `remember` outside the branch (the interpreter counter, handed to [Sink.counter]) is
 *    preserved across every flip (the outer slot survives while the inner branch swaps);
 *  - the composition settles on every flip (the harness `advance()` fails loudly on slot-table corruption
 *    or an invalidation storm, so a corrupt reload cannot pass silently);
 *  - repeated flips in both directions survive (no accumulating slot drift).
 */
class ConditionalOpsTest {

  private val condLocalId = 0xC0D
  private val large40 = 40
  private val small36 = 36

  private val localCond = compositionLocalOf { false }

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    BadgeRecorder.reset()
    // The condition local and the Label/Badge exits: the shapes a real per-module registrar emits.
    HotSwanCompositionLocalRegistry.register(condLocalId, localCond)
    HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
      HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
    }
    HotSwanExitRegistry.register(BADGE_ID) { args, c, changed ->
      HotSwanComposableThunks.invokeComposable(BADGE_ID, args, c, changed)
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    BadgeRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  // ─── Value conditional (OP_IF_VALUE), no slot group ───────────────────────────────────────────────────────

  /**
   * `Badge(if (cond) 40 else 36, cond)`: the `val buttonSize = if (large) 40.dp else 36.dp` shape reduced to
   * the interpreter primitives. Consume the live Boolean, then op 22 selects the Int branch value; the
   * Boolean is consumed again for `Badge`'s second arg. Op 22 must select the right branch for both
   * condition values, and a provider flip re-runs the body with the other branch, all slot-neutral (Badge
   * re-enters the same remember slot across the flip, because a value-if opens no group).
   */
  private fun valueIfStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        // arg0 = if (cond) 40 else 36
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF_VALUE, 1, 2,
        // arg1 = cond (Badge's Boolean param), consumed again
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2,
      ),
      arrayOf(
        "World",
        OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(large40)),
        OpStream(intArrayOf(OP_LOAD_CONST, 0), arrayOf(small36)),
      ),
    )

  @Test
  fun valueIfSelectsTheRightBranchForBothConditionValuesAndIsSlotNeutral() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(false)
    setContent {
      CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) }
    }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline renders under the provider")

    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, valueIfStream(), valueParamCount = 1),
      "the value-if stream installs (op-22 branches are net-+1 value substreams)",
    )
    advance()

    // cond = false selects the else branch (36); Badge's Boolean arg = false.
    assertEquals(small36, BadgeRecorder.lastCount, "cond=false selects the ELSE branch value (36)")
    assertEquals(false, BadgeRecorder.lastLoud, "the Boolean flows through as Badge's 2nd arg")
    val token1 = BadgeRecorder.rememberToken
    assertNotNull(token1, "Badge did its own remember (a real composer threaded through the value-if)")
    assertEquals("World 0", sink.text, "the outer counter is intact")

    // Flip the provider: the interpreted body re-runs and op 22 selects the then branch (40).
    Snapshot.withMutableSnapshot { cond.value = true }
    advance()
    assertEquals(large40, BadgeRecorder.lastCount, "cond=true selects the THEN branch value (40)")
    assertEquals(true, BadgeRecorder.lastLoud, "the flipped Boolean flows through")
    // A value-if opens no group, so Badge re-entered the same slot across the flip (slot-neutral).
    assertSame(
      token1,
      BadgeRecorder.rememberToken,
      "a value-if is slot-neutral — Badge's remember slot persists across the condition flip",
    )

    // Flip back: the else branch again, still slot-stable.
    Snapshot.withMutableSnapshot { cond.value = false }
    advance()
    assertEquals(small36, BadgeRecorder.lastCount, "flipping back selects the ELSE branch (36)")
    assertSame(token1, BadgeRecorder.rememberToken, "Badge's slot still persists (value-if slot-neutral)")
  }

  // ─── Composable conditional (OP_IF): slot fidelity across branch flips ────────────────────────────────────

  private val labelAText = "branch-A"
  private val labelBText = "branch-B"
  private val thenGroupKey = 0x11111
  private val elseGroupKey = 0x22222

  /**
   * The composable-if stream:
   * ```
// sibling slot outside the if; must survive every flip
   * sink.text = "prefix $counter"
   * if (cond) Label("branch-A") else Label("branch-B")   // op-29, distinct replace-group key per branch
   * ```
   * Each branch nested op-stream: `[OP_LOAD_CONST 0, OP_INVOKE_COMPOSABLE_STACK LABEL_ID 1]`.
   */
  private fun composableIfStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF, thenGroupKey, 1, elseGroupKey, 2,
      ),
      arrayOf(
        "World",
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(labelAText)),
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(labelBText)),
      ),
    )

  @Test
  fun composableIfSwapsBranchesOnFlipWithNoSlotCorruptionAndPreservesSiblingState() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(false)
    setContent {
      CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) }
    }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline")

    // Bump the sibling counter on the baseline first, then reload; the counter's live value must survive
    // both the reload and every subsequent condition flip.
    Snapshot.withMutableSnapshot { sink.counter!!.value = 7 }
    advance()
    assertEquals("Hello 7", sink.text)

    // Install the composable-if body. It is structurally different from the `Hello N` baseline (like the
    // real-exit ComposableExitTest), so this drives the reload via install + recompose and does not invoke
    // the baseline-shape differ gate, which by design reverts any structural edit; the device reload path
    // likewise calls only install. Slot fidelity here means the sibling slot survives while the inner
    // branch swaps under distinct replace-group keys.
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, composableIfStream(), valueParamCount = 1),
      "the composable-if stream installs (op-29 branches are balanced statement substreams)",
    )
    advance()

    // cond=false → branch B is on screen; the sibling counter survived the reload.
    assertEquals(labelBText, LabelRecorder.lastText, "cond=false emits branch B")
    assertEquals("World 7", sink.text, "the sibling counter (outside the if) survived the reload")
    val bToken1 = LabelRecorder.rememberToken
    assertNotNull(bToken1, "branch B's Label did its own remember (a real composer + replace-group)")

    // Flip to branch A. The distinct replace-group key removes B's slots and inserts A's without corruption.
    Snapshot.withMutableSnapshot { cond.value = true }
    advance()
    assertEquals(labelAText, LabelRecorder.lastText, "flipping to cond=true swaps to branch A")
    assertEquals("World 7", sink.text, "the sibling counter is PRESERVED across the branch swap")
    val aToken1 = LabelRecorder.rememberToken
    assertNotSame(
      bToken1,
      aToken1,
      "branch A is a DIFFERENT replace-group than B — its Label gets a fresh slot (correct Compose semantics)",
    )

    // Flip back to branch B. Correct swap, counter still preserved.
    Snapshot.withMutableSnapshot { cond.value = false }
    advance()
    assertEquals(labelBText, LabelRecorder.lastText, "flipping back swaps to branch B")
    assertEquals("World 7", sink.text, "sibling counter still preserved after the second flip")

    // Bump the counter between flips; it must track live through further swaps (the outer slot is stable).
    Snapshot.withMutableSnapshot { sink.counter!!.value = 9 }
    advance()
    assertEquals("World 9", sink.text, "the outer counter is a live, stable slot across flips")

    // 6 more flips, alternating: every one must settle (advance() throws on slot corruption) and land the
    // correct branch, with the sibling counter intact throughout.
    repeat(6) { n ->
      val next = n % 2 == 0 // true, false, true, …
      Snapshot.withMutableSnapshot { cond.value = next }
      advance()
      assertEquals(
        if (next) labelAText else labelBText,
        LabelRecorder.lastText,
        "flip #$n lands the correct branch",
      )
      assertEquals("World 9", sink.text, "the sibling counter survives flip #$n")
    }
  }

  /**
   * A one-armed `if (cond) A()` (no `else`): the empty-else branch is still a keyed replace group
   * (matching the compiler's empty-else group), so flipping the condition off removes branch A's Label
   * cleanly and flipping it back re-inserts it, with the sibling counter preserved throughout.
   */
  private fun oneArmedIfStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF, thenGroupKey, 1, elseGroupKey, 2,
      ),
      arrayOf(
        "World",
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(labelAText)),
        OpStream(intArrayOf(), emptyArray()), // empty else: no exit, still its own keyed group
      ),
    )

  @Test
  fun oneArmedIfInsertsAndRemovesBranchCleanlyPreservingSiblingState() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(true)
    setContent {
      CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) }
    }
    advance()

    Snapshot.withMutableSnapshot { sink.counter!!.value = 3 }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, oneArmedIfStream(), valueParamCount = 1))
    advance()

    // cond=true → branch A shown; sibling counter intact.
    assertEquals(labelAText, LabelRecorder.lastText, "cond=true emits branch A")
    assertEquals("World 3", sink.text, "sibling counter survived the reload")

    // Flip off: the empty else branch (A removed). The counter still renders; the composition settled.
    LabelRecorder.reset()
    Snapshot.withMutableSnapshot { cond.value = false }
    advance()
    assertEquals(null, LabelRecorder.lastText, "cond=false runs the empty else — branch A is removed cleanly")
    assertEquals("World 3", sink.text, "sibling counter preserved when the branch is removed")

    // Flip back on: branch A re-inserted cleanly.
    Snapshot.withMutableSnapshot { cond.value = true }
    advance()
    assertEquals(labelAText, LabelRecorder.lastText, "branch A re-inserts when the condition flips back on")
    assertEquals("World 3", sink.text, "sibling counter still preserved after re-insertion")
  }
}
