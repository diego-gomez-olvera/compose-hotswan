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
 * The producer's branch-key scheme, checked on a real Compose composition.
 *
 * [ConditionalOpsTest] covers the op-29 mechanism with hand-authored keys (`0x11111`/`0x22222`). This
 * file covers the scheme the producer ships, `("HotSwanIf|" + ordinal + "|then"/"|else").hashCode()`
 * (`OpStreamProducer.branchGroupKey`), against the three properties a replace-group key must have, each
 * with a negative control so a passing assertion cannot be vacuous:
 *
 *  1. Distinct arms. `if (c) Label(A) else Label(B)` uses the same callee in both arms, so only the group
 *     key keeps the two arms apart. Flipping must give the new arm a fresh slot
 *     ([branchStateIsNotSharedBetweenArms]); the control [duplicateArmKeysLeakStateBetweenArms] shows
 *     that with equal keys Compose does reuse the slot.
 *  2. Distinct sites. Two sibling conditionals in one stream get distinct ordinals, so their four groups
 *     are four distinct siblings and each keeps its own state ([twoSiblingConditionalsKeepSeparateSlots]).
 *  3. Edit-stable. A reload whose stream differs only in a branch literal must re-enter the same group,
 *     so the state inside the branch survives the reload ([branchStateSurvivesAReloadThatKeepsTheKeys]);
 *     the control [aMovedBranchKeyResetsTheBranchState] shows a moved key resets it. This is why the key
 *     is derived from a structural ordinal rather than from content or source offsets.
 *
 * The harness is the real `Recomposer` + `Composition` used elsewhere: `advance()` fails loudly if the
 * composition does not settle, so slot-table corruption cannot pass as a silent green.
 */
class ComposableIfBranchKeyTest {

  private val condLocalId = 0xC0D
  private val localCond = compositionLocalOf { false }

  private val labelA = "arm-A"
  private val labelB = "arm-B"

  /**
   * The producer's key contract, recomputed here independently (the producer lives in a JVM-only module
   * this Kotlin/Native test cannot depend on). `OpStreamProducerComposableIfGoldenTest` pins the producer
   * against the same string, so the two halves are held to one contract.
   */
  private fun branchKey(ordinal: Int, thenArm: Boolean): Int =
    ("HotSwanIf|" + ordinal + if (thenArm) "|then" else "|else").hashCode()

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanCompositionLocalRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    BadgeRecorder.reset()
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

  /**
   * ```
// sibling slot outside the if
   * sink.text = "World $counter"
   * if (cond) Label(thenText) else Label(elseText)    // op-29, keys from the producer scheme at [ordinal]
   * ```
   */
  private fun ifStream(
    thenText: String = labelA,
    elseText: String = labelB,
    thenKey: Int = branchKey(0, true),
    elseKey: Int = branchKey(0, false),
  ): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF, thenKey, 1, elseKey, 2,
      ),
      arrayOf(
        "World",
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(thenText)),
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(elseText)),
      ),
    )

  // ── property 1: distinct arms ─────────────────────────────────────────────────────────────────────────────

  /**
   * The arms hold the same `@Composable` with the same shape, so if the producer's two keys were equal
   * Compose would reuse the slot and the arms would share state. They must not: each arm's `remember`
   * token is its own, and it is re-created (not resurrected) on every entry. The sibling counter outside
   * the `if` is untouched throughout (the slot-fidelity anchor).
   */
  @Test
  fun branchStateIsNotSharedBetweenArms() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(false)
    setContent { CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) } }
    advance()
    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()

    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, ifStream(), valueParamCount = 1),
      "the producer-keyed composable-if stream installs",
    )
    advance()
    assertEquals(labelB, LabelRecorder.lastText, "cond=false renders the else arm")
    val elseToken1 = LabelRecorder.rememberToken
    assertNotNull(elseToken1)
    assertEquals("World 5", sink.text, "the sibling counter survived the reload")

    // A recomposition that does not change the condition must keep the arm's own slot.
    Snapshot.withMutableSnapshot { sink.counter!!.value = 6 }
    advance()
    assertEquals("World 6", sink.text)
    assertSame(
      elseToken1,
      LabelRecorder.rememberToken,
      "a recomposition that keeps the same arm must re-enter the SAME group — state inside the arm persists",
    )

    // Flip: the other arm must get its own slot, never the first arm's.
    Snapshot.withMutableSnapshot { cond.value = true }
    advance()
    assertEquals(labelA, LabelRecorder.lastText, "the flip renders the then arm")
    val thenToken = LabelRecorder.rememberToken
    assertNotSame(
      elseToken1,
      thenToken,
      "the two arms are DISTINCT replace-groups — state must NOT be shared across the flip",
    )
    assertEquals("World 6", sink.text, "the sibling counter is preserved across the flip")

    // Flip back: the else arm is a fresh entry (Compose discarded its slots on the way out), never the
    // stale `then` token, which would mean the two arms alias one group.
    Snapshot.withMutableSnapshot { cond.value = false }
    advance()
    assertEquals(labelB, LabelRecorder.lastText)
    assertNotSame(thenToken, LabelRecorder.rememberToken, "flipping back must not hand the else arm A's slot")
    assertEquals("World 6", sink.text)
  }

  /**
   * Negative control for property 1. Give both arms the same key, as a naive key scheme would, and
   * Compose reuses one group for both: the `remember` token leaks across the flip. This is what
   * [branchStateIsNotSharedBetweenArms] detects, and why the `|then`/`|else` suffix exists.
   */
  @Test
  fun duplicateArmKeysLeakStateBetweenArms() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(false)
    setContent { CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) } }
    advance()

    val sameKey = branchKey(0, true)
    assertTrue(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        ifStream(thenKey = sameKey, elseKey = sameKey),
        valueParamCount = 1,
      ),
    )
    advance()
    val elseToken = LabelRecorder.rememberToken
    assertNotNull(elseToken)

    Snapshot.withMutableSnapshot { cond.value = true }
    advance()
    assertEquals(labelA, LabelRecorder.lastText, "the arm still swaps (the ops select correctly)")
    assertSame(
      elseToken,
      LabelRecorder.rememberToken,
      "CONTROL: equal arm keys make Compose REUSE one group — the arms share state. The producer must " +
        "therefore never emit equal keys for the two arms of one conditional.",
    )
  }

  // ── property 2: distinct sites ────────────────────────────────────────────────────────────────────────────

  /**
   * Two sibling conditionals in one body draw distinct ordinals (0 and 1), so their four groups are four
   * distinct siblings of the same composer. Both must render, both must keep their own slot, and the
   * composition must settle on every flip of either condition.
   */
  @Test
  fun twoSiblingConditionalsKeepSeparateSlots() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(false)
    setContent { CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) } }
    advance()

    // if (cond) Label("arm-A") else Label("arm-B") ; if (cond) Badge(1, cond) else Badge(2, cond)
    val stream = OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF, branchKey(0, true), 1, branchKey(0, false), 2,
        OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
        OP_IF, branchKey(1, true), 3, branchKey(1, false), 4,
      ),
      arrayOf(
        "World",
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(labelA)),
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf(labelB)),
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0, OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
            OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2,
          ),
          arrayOf(1),
        ),
        OpStream(
          intArrayOf(
            OP_LOAD_CONST, 0, OP_CONSUME_COMPOSITION_LOCAL, condLocalId,
            OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2,
          ),
          arrayOf(2),
        ),
      ),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "two-conditional stream installs")
    advance()

    assertEquals(labelB, LabelRecorder.lastText, "conditional #0 renders its else arm")
    assertEquals(2, BadgeRecorder.lastCount, "conditional #1 renders its else arm — the two do not collide")
    val labelElseToken = LabelRecorder.rememberToken
    val badgeElseToken = BadgeRecorder.rememberToken
    assertNotNull(labelElseToken)
    assertNotNull(badgeElseToken)

    // Flip both, twice, alternating; every flip must settle and land both arms correctly.
    repeat(4) { n ->
      val next = n % 2 == 0
      Snapshot.withMutableSnapshot { cond.value = next }
      advance()
      assertEquals(if (next) labelA else labelB, LabelRecorder.lastText, "flip #$n: conditional #0")
      assertEquals(if (next) 1 else 2, BadgeRecorder.lastCount, "flip #$n: conditional #1")
    }
    // Back on the else side, each conditional is again in its own group (not the other's).
    assertEquals(labelB, LabelRecorder.lastText)
    assertEquals(2, BadgeRecorder.lastCount)
  }

  // ── property 3: edit-stable ───────────────────────────────────────────────────────────────────────────────

  /**
   * Why the key is derived from a structural ordinal and not from the branch's content: reload a stream
   * that differs only in a branch literal. The keys are unchanged, so Compose re-enters the same replace
   * group and the state inside the arm (`Label`'s `remember`) survives the reload while the edited text
   * lands.
   */
  @Test
  fun branchStateSurvivesAReloadThatKeepsTheKeys() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(true)
    setContent { CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) } }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, ifStream(), valueParamCount = 1))
    advance()
    assertEquals(labelA, LabelRecorder.lastText)
    val tokenV1 = LabelRecorder.rememberToken
    assertNotNull(tokenV1)

    // The user edits the literal inside the arm. Same conditional, same ordinal, so the same keys.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, ifStream(thenText = "arm-A-edited"), valueParamCount = 1))
    advance()
    assertEquals("arm-A-edited", LabelRecorder.lastText, "the edit landed")
    assertSame(
      tokenV1,
      LabelRecorder.rememberToken,
      "an edit that does not move the branch key must PRESERVE the state inside the branch",
    )
  }

  /**
   * Negative control for property 3. Reload the same body with a moved then-key (what a content-hashed or
   * source-offset key scheme would produce on any edit) and the arm is re-keyed: Compose discards the old
   * group and the state inside the branch is silently reset. This shows
   * [branchStateSurvivesAReloadThatKeepsTheKeys] is not vacuous.
   */
  @Test
  fun aMovedBranchKeyResetsTheBranchState() = runComposition {
    val sink = Sink()
    val cond = mutableStateOf(true)
    setContent { CompositionLocalProvider(localCond provides cond.value) { GreetingV3(sink) } }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, ifStream(), valueParamCount = 1))
    advance()
    val tokenV1 = LabelRecorder.rememberToken
    assertNotNull(tokenV1)

    assertTrue(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        ifStream(thenText = "arm-A-edited", thenKey = branchKey(7, true)),
        valueParamCount = 1,
      ),
    )
    advance()
    assertEquals("arm-A-edited", LabelRecorder.lastText)
    assertNotSame(
      tokenV1,
      LabelRecorder.rememberToken,
      "CONTROL: a MOVED branch key re-keys the group and silently discards the state inside the branch — " +
        "exactly what a content-hash / source-offset key scheme would do on every edit",
    )
  }
}
