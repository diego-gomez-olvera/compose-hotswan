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
 * End-to-end tests for OP_REMEMBER_KEYED_VALUE_SLOT (op 36), the runtime half of
 * `remember(k1..kn) { … }`. The keyless op 34 does not accept it: converting it through op 34 would
 * freeze state across key changes, which is silently wrong and worse than declining.
 *
 * The key is fed through a mutable [Box] placed in the const pool and read with the getter hop, so the
 * tests control it from outside the stream. What these pin:
 *
 *  1. a stable key across recompositions retains the product; the factory runs once (as with op 34);
 *  2. a key change re-runs the factory: key-driven re-initialization is the op's reason to exist, and
 *     the compiled `remember(key) { … }` behaves exactly so (`changed(key)` + `cache`);
 *  3. a reload with an unchanged key re-enters the same slot and the state survives (as on Android, and
 *     as op 34's reload test checks), while a key change across the reload re-initializes, which is also
 *     what compiled code does;
 *  4. validation: truncated operands, `n == 0` (the keyless form is op 34, one canonical encoding per
 *     shape), stack underflow (factory + n keys), and an out-of-cap slot all reject at install.
 */
class KeyedRememberInterpreterTest {

  private class Box(var value: Int)

  private val stateFactoryId = 0xD36
  private val labelExitId = 0xD37
  private val boxValueGetterId = 0xD38
  private val stateValueGetterId = "androidx.compose.runtime.State.value".hashCode()

  private var calculationRuns = 0
  private val createdStates = ArrayList<androidx.compose.runtime.MutableState<Int>>()
  private var renderedLabel: Any? = null
  private val keyBox = Box(1)

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    calculationRuns = 0
    createdStates.clear()
    renderedLabel = null
    keyBox.value = 1

    // The op-19 baseline factory for `{ mutableStateOf(100 + runs) }`: the seed varies per run so a
    // key-driven re-initialization is observable as a new rendered value, not a same-looking one.
    HotSwanLambdaRegistry.register(stateFactoryId) { _ ->
      {
        calculationRuns++
        mutableStateOf(100 + calculationRuns).also { createdStates.add(it) }
      }
    }
    HotSwanGetterRegistry.register(boxValueGetterId) { r -> (r as Box).value }
    HotSwanGetterRegistry.register(stateValueGetterId) { r -> (r as State<*>).value }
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
   * `val x by remember(box.value) { mutableStateOf(…) }; Label(x)` as the producer emits it: factory
   * first, then the key push (op 36's stack contract), inside a fresh keyed group (see the op-34 test's
   * note on baseline slot inheritance for why the group matters).
   */
  private fun keyedBodyStream() = OpStream(
    intArrayOf(
      OP_START_REPLACE_GROUP, 0x5EED1,
      OP_MAKE_LAMBDA, stateFactoryId, 0,
      OP_LOAD_CONST, 0,
      OP_INVOKE_GETTER, boxValueGetterId,
      OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0,
      OP_END_REPLACE_GROUP,
      OP_LOAD_LOCAL, 0,
      OP_INVOKE_GETTER, stateValueGetterId,
      OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
    ),
    arrayOf(keyBox),
  )

  @Test
  fun aStableKeyRetainsTheProductAcrossRecomposition() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()

    assertEquals(101, renderedLabel, "first composition renders the factory's product")
    assertEquals(1, calculationRuns)

    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()
    assertEquals(1, calculationRuns, "an UNCHANGED key must not re-run the factory — op-34 parity")
  }

  @Test
  fun aKeyChangeRerunsTheFactory() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()
    assertEquals(101, renderedLabel)

    // Mutate the live state first, so the re-initialization is distinguishable from retention.
    Snapshot.withMutableSnapshot { createdStates.single().value = 42 }
    advance()
    assertEquals(42, renderedLabel)

    keyBox.value = 2
    Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
    advance()

    assertEquals(2, calculationRuns, "a CHANGED key must re-run the factory — the op's whole point")
    assertEquals(
      102,
      renderedLabel,
      "the re-run's FRESH state renders (the 42 write belonged to the old key's product)",
    )
  }

  /** Reload with the same key re-enters the slot, so state survives (as on Android). */
  @Test
  fun stateSurvivesAReloadWhenTheKeyIsUnchanged() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()
    Snapshot.withMutableSnapshot { createdStates.single().value = 42 }
    advance()
    assertEquals(42, renderedLabel)

    // The reload: a second install, same funKey, same key value.
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()

    assertEquals(42, renderedLabel, "the reload re-entered the same composer slot — state SURVIVED")
    assertEquals(1, calculationRuns, "an unchanged key across a reload must not reset the state")
  }

  @Test
  fun aKeyChangeAcrossAReloadReinitializes() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()
    Snapshot.withMutableSnapshot { createdStates.single().value = 42 }
    advance()

    keyBox.value = 9
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, keyedBodyStream(), valueParamCount = 1))
    advance()

    assertEquals(2, calculationRuns, "a changed key across the reload re-initializes — compiled parity")
    assertEquals(102, renderedLabel)
  }

  // ── validation ───────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun validationRejectsTruncatedZeroKeyUnderflowAndSlotCap() {
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, OpStream(intArrayOf(OP_REMEMBER_KEYED_VALUE_SLOT, 1), arrayOf()), valueParamCount = 1),
      "a truncated op-36 (missing slot) must reject at install",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_MAKE_LAMBDA, stateFactoryId, 0, OP_REMEMBER_KEYED_VALUE_SLOT, 0, 0), arrayOf()),
        valueParamCount = 1,
      ),
      "n == 0 must reject — the keyless form is op-34, one canonical encoding per shape",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_MAKE_LAMBDA, stateFactoryId, 0, OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0), arrayOf()),
        valueParamCount = 1,
      ),
      "depth < n + 1 must reject — the factory AND every key must be on the stack",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(
            OP_MAKE_LAMBDA, stateFactoryId, 0,
            OP_LOAD_CONST, 0,
            OP_REMEMBER_KEYED_VALUE_SLOT, 1, 1_000_000,
          ),
          arrayOf(keyBox),
        ),
        valueParamCount = 1,
      ),
      "an out-of-cap slot must reject — the runtime auto-sizes locals from it",
    )
  }
}
