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
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A `State<Any?>`-shaped holder: the value an `animate*AsState(target)` invoker returns. Its `.value` is
 * read back by the registered `State.value` getter hop (op 11), exactly as the compiled `by` delegate does.
 */
private class FakeAnimState(val value: Any?)

/**
 * Side channel for the registered arg-carrying value-exit invoker (the `animateColorAsState(target)`
 * stand-in). The invoker performs a real composer `remember` (the low-level `rememberedValue` /
 * `updateRememberedValue` pair the compiler-generated invoker carries), so [rememberToken] identity
 * across reloads shows its slot survived, and it captures the supplied target `args[0]` (which a
 * receiver-only op 14 could not forward).
 */
private object AnimSourceRecorder {
  var invocations: Int = 0
  var lastChanged: Int? = null
  var lastArgCount: Int? = null
  var lastTarget: Any? = null
  var rememberToken: Any? = null

  fun reset() {
    invocations = 0
    lastChanged = null
    lastArgCount = null
    lastTarget = null
    rememberToken = null
  }
}

/**
 * End-to-end: an interpreted body forwards a supplied target into an arg-carrying value exit
 * (`animate*AsState(target)`), stores the returned `State`, hops `State.value`, and feeds it into a real
 * compiled `@Composable` exit. This is the chain `val c by animateColorAsState(if (sel) A else B); Label(c)`
 * lowers to (the value-if collapsed here to a bare const target; the value-if-to-arg chain is pinned in
 * the producer golden):
 *
 * `OP_LOAD_CONST target` → `OP_INVOKE_COMPOSABLE_VALUE(animId, 1)` → `OP_STORE_LOCAL 0` →
 * `OP_LOAD_LOCAL 0` → `OP_INVOKE_GETTER(stateValueId)` → `OP_INVOKE_COMPOSABLE_STACK(LABEL_ID, 1)`
 *
 * Covers:
 *  (a) op 14 pops `argCount=1` and forwards the supplied target as `args[0]`, so the invoker's returned
 *      `State.value` (the target) reaches [Label];
 *  (b) the invoker runs with the live composer at `changed = 0` and does a real remember whose slot
 *      persists across recomposition and a same-stream reload;
 *  (c) a live-edited target reload (a second install carrying a different const target) takes effect
 *      ([Label] shows the new target) while the outer counter and the animate/Label slots survive.
 */
class AnimateAsStateOpsInterpreterTest {

  // The op-14 id for the color family: the registrar/producer contract `"<pkg>.<name>(<targetFq>)"`.
  private val animId = "androidx.compose.animation.animateColorAsState(androidx.compose.ui.graphics.Color)".hashCode()
  private val stateValueId = "androidx.compose.runtime.State.value".hashCode()

  /** The reload body for a given target const: the animate*AsState(target).value → Label chain above. */
  private fun animateChainStream(target: String): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_LOAD_CONST, 1,
        OP_INVOKE_COMPOSABLE_VALUE, animId, 1,
        OP_STORE_LOCAL, 0,
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_GETTER, stateValueId,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      arrayOf("World", target),
    )

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    AnimSourceRecorder.reset()
    // The arg-carrying value-exit invoker: a real remember-using value-returning composable in lowered
    // form that forwards the supplied target (args[0]) into the returned State, the shape the compiler
    // registrar emits for `animate*AsState` (fill args[0] into the target param, mask the trailing
    // defaulted ones, return State<T>). The remember token shows its slot survives reloads.
    HotSwanValueExitRegistry.register(animId) { args, c, changed ->
      AnimSourceRecorder.invocations++
      AnimSourceRecorder.lastChanged = changed
      AnimSourceRecorder.lastArgCount = args.size
      AnimSourceRecorder.lastTarget = args.getOrNull(0)
      check(args.size == 1) { "the arg-carrying animate value-EXIT must receive exactly the target, got ${args.size}" }
      val existing = c.rememberedValue()
      val token = if (existing === Composer.Empty) Any().also { c.updateRememberedValue(it) } else existing
      AnimSourceRecorder.rememberToken = token
      // Return a State whose .value is the supplied target (a real animate*AsState settles to the target).
      FakeAnimState(args[0])
    }
    // The `State.value` getter hop, exactly what the compiler registers for the `by` delegate read.
    HotSwanGetterRegistry.register(stateValueId) { r -> (r as FakeAnimState).value }
    HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
      HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    AnimSourceRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun interpreterForwardsSuppliedTargetThroughArgCarryingValueExitIntoRealComposable() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline renders first")

    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text, "state advances through the baseline")

    // Reload to the interpreted animate*AsState(target).value → Label chain.
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, animateChainStream("RED"), valueParamCount = 1),
      "the arg-carrying value-EXIT + State.value getter + EXIT chain must install",
    )
    advance()

    // (c) outer slot fidelity: the interpreter counter survived the reload.
    assertEquals("World 5", sink.text, "outer counter preserved through the animate body")
    // (a) op 14 forwarded the supplied target as args[0]; the invoker returned a State whose .value (the
    // target) flowed through the getter into Label. The target is only in the const pool as a raw value,
    // so op 14 is what carried it.
    assertEquals(1, AnimSourceRecorder.lastArgCount, "the arg-carrying value-EXIT received exactly one arg (the target)")
    assertEquals("RED", AnimSourceRecorder.lastTarget, "op-14 forwarded the SUPPLIED target as args[0]")
    assertEquals("RED", LabelRecorder.lastText, "the animate State.value (the target) reached the real EXIT")
    // (b) the invoker ran with the live composer at changed = 0 and did a real remember.
    assertEquals(0, AnimSourceRecorder.lastChanged, "the value-EXIT invoker is called with changed = 0")
    val animToken1 = AnimSourceRecorder.rememberToken
    assertNotNull(animToken1, "the animate value-EXIT did its OWN remember (a live composer was threaded)")
    val labelToken1 = LabelRecorder.rememberToken
    assertNotNull(labelToken1, "Label did its OWN remember through the chain")

    // (b) an ordinary recompose (counter bump) re-runs the body: the value exit re-enters the same slot.
    val invocationsBeforeBump = AnimSourceRecorder.invocations
    Snapshot.withMutableSnapshot { sink.counter!!.value = 6 }
    advance()
    assertEquals("World 6", sink.text, "the interpreted body re-ran on the counter bump")
    assertTrue(AnimSourceRecorder.invocations > invocationsBeforeBump, "the value-EXIT re-executed on recomposition")
    assertSame(animToken1, AnimSourceRecorder.rememberToken, "the value-EXIT's remember slot persisted across recomposition")
    assertEquals("RED", LabelRecorder.lastText, "the same target still flows on recomposition")

    // (c) A live-edited target reload: a second install carrying a different const target ("BLUE").
    // The new target takes effect (Label shows it) while the animate, Label and counter slots are
    // preserved (a same-shape reload re-enters the groups).
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, animateChainStream("BLUE"), valueParamCount = 1),
      "the live-edited-target reload must install",
    )
    advance()
    assertEquals("BLUE", AnimSourceRecorder.lastTarget, "the reloaded stream forwarded the NEW target as args[0]")
    assertEquals("BLUE", LabelRecorder.lastText, "the live-edited target took effect through the EXIT")
    assertSame(animToken1, AnimSourceRecorder.rememberToken, "the value-EXIT's remember slot survived the target-edit reload")
    assertSame(labelToken1, LabelRecorder.rememberToken, "Label's slot survived the reload too")
    assertEquals("World 6", sink.text, "outer counter still preserved after the target-edit reload")
  }
}
