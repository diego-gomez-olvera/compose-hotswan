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

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_REMEMBER_VALUE_SLOT (op 34), the runtime half of
 * `va[lr] x by remember { … }`, Compose's most common local-state idiom.
 *
 * The op composes three mechanisms: op 19 reconstructs the calculation lambda as real compiled code
 * (so `mutableStateOf`'s snapshot semantics are native), op 34 performs the low-level remember and
 * binds the product to a local slot, and the `State.value` getter hop reads it. What these tests pin:
 *
 *  1. the factory runs once; `rememberedValue()` returns the live object on every later pass;
 *  2. the remembered `MutableState` is live: an external snapshot write drives recomposition and the
 *     interpreted body re-renders the new value (not a copy baked at first composition);
 *  3. a reload (installing a second stream over the same funKey) re-enters the same composer slot, so
 *     the remembered state survives the reload, matching the Android leg's slot re-entry.
 *
 * Validation tests mirror `OP_STORE_LOCAL`'s contract (operand present, slot bounded, depth ≥ 1); the
 * factory's type is guaranteed by the producer and not checked at runtime (as for op 33).
 */
class RememberValueSlotInterpreterTest {

  private val stateFactoryId = 0xD34
  private val labelExitId = 0xD35
  private val stateValueGetterId = "androidx.compose.runtime.State.value".hashCode()

  /** How many times the registered calculation factory's product ran (the remember-once observable). */
  private var calculationRuns = 0

  /** Every state the calculation created, so tests can write to it externally (the "event lambda"). */
  private val createdStates = ArrayList<androidx.compose.runtime.MutableState<Int>>()

  /** What the label exit last rendered. */
  private var renderedLabel: Any? = null

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    calculationRuns = 0
    createdStates.clear()
    renderedLabel = null

    // The op-19 baseline factory for `{ mutableStateOf(7) }`: returns the calculation lambda; invoking
    // that product is what op 34 does on first composition only.
    HotSwanLambdaRegistry.register(stateFactoryId) { _ ->
      {
        calculationRuns++
        mutableStateOf(7).also { createdStates.add(it) }
      }
    }
    // The `State.value` read hop, registered exactly as the compiler-generated registrar's
    // `stateValueGetterEntries()` registers it in a real app.
    HotSwanGetterRegistry.register(stateValueGetterId) { r -> (r as State<*>).value }
    // A `Label(text)` exit stand-in recording what the interpreted body rendered.
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> renderedLabel = args[0] }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  /**
   * `var x by remember { mutableStateOf(7) }; Label(x)` as the producer emits it, with the remember
   * wrapped in a replace group under a fresh key.
   *
   * Without the group, the interpreted remember re-enters the slot `GreetingV3`'s compiled baseline
   * holds at the same composer position (`remember { mutableStateOf(0) }`) and inherits its live state,
   * which is Compose's own reload semantics and what the reload-survival test depends on. The group
   * lets the tests also observe the first-composition path (the factory runs).
   */
  private fun rememberBodyStream() = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0x5EED0,
      OP_MAKE_LAMBDA, stateFactoryId, 0,
      OP_REMEMBER_VALUE_SLOT, 0,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_GETTER, stateValueGetterId,
      OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
    ),
    arrayOf(),
  )

  @Test
  fun theCalculationRunsOnceAndTheValueRenders() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rememberBodyStream(), valueParamCount = 1))
    advance()

    assertEquals(7, renderedLabel, "the remembered initial value must flow through the State.value hop")
    assertEquals(1, calculationRuns, "the calculation runs exactly once on first composition")

    // A recomposition pass must not re-run the calculation; rememberedValue() returns the live object.
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(1, calculationRuns, "recomposition re-enters the slot; the factory must not run again")
  }

  @Test
  fun theRememberedStateIsLiveAndDrivesRecomposition() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rememberBodyStream(), valueParamCount = 1))
    advance()
    assertEquals(7, renderedLabel)

    // The "event lambda" path: an external snapshot write to the same MutableState the body remembered.
    // In a real app this is the op-19 capturing lambda's compiled `setValue`; here the test holds the
    // reference the factory recorded. If op 34 had stored a copy, this write would render nothing.
    Snapshot.withMutableSnapshot { createdStates.single().value = 42 }
    advance()

    assertEquals(42, renderedLabel, "the remembered MutableState is LIVE — a write drives recomposition")
    assertEquals(1, calculationRuns, "the write must not re-run the calculation")
  }

  /** State survives a reload because the slot re-enters, as on Android. */
  @Test
  fun theRememberedStateSurvivesAReload() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rememberBodyStream(), valueParamCount = 1))
    advance()
    Snapshot.withMutableSnapshot { createdStates.single().value = 42 }
    advance()
    assertEquals(42, renderedLabel)

    // The reload: a second install over the same funKey (the edited body), re-entering the same slot.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, rememberBodyStream(), valueParamCount = 1))
    advance()

    assertEquals(42, renderedLabel, "the reload re-entered the same composer slot — state SURVIVED")
    assertEquals(1, calculationRuns, "the reload must not re-run the calculation — that would reset state")
  }

  // ── validation ───────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun validationMirrorsStoreLocalContract() {
    // Truncated: the slot operand is missing.
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_MAKE_LAMBDA, stateFactoryId, 0, OP_REMEMBER_VALUE_SLOT), arrayOf()),
        valueParamCount = 1,
      ),
      "a truncated op-34 must reject at install",
    )
    // Empty stack: nothing to pop as the factory.
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_REMEMBER_VALUE_SLOT, 0), arrayOf()),
        valueParamCount = 1,
      ),
      "op-34 with depth 0 must reject — there is no factory on the stack",
    )
    // Out-of-bounds slot.
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_MAKE_LAMBDA, stateFactoryId, 0, OP_REMEMBER_VALUE_SLOT, 1_000_000), // far past MAX_LOCAL_SLOTS (private)
          arrayOf(),
        ),
        valueParamCount = 1,
      ),
      "an out-of-cap slot must reject — the runtime auto-sizes locals from it",
    )
  }
}
