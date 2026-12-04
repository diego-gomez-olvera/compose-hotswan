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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_PUSH_PLAIN_LAMBDA_N (47), an n-ary event lambda carried as data (runtime
 * half; producer half: `OpStreamProducerPlainLambdaNGoldenTest`). What these pin:
 *
 *  1. op 47 pushes a real erased `FunctionN` value the exit's typed cast accepts on Kotlin/Native
 *     (`args[i] as (String) -> Unit`, the compiled callee's own shape), and invoking it runs the
 *     nested plain stream with `params' = [invocation args] + caps`: invocation args leading, captures
 *     trailing, the op-42 order contract;
 *  2. an edited body re-encodes as fresh data, so a second install over an old generation applies,
 *     with [HotSwanLambdaRegistry] empty the whole time (op 19 would reject such an install);
 *  3. plain-mode validation: a composer-needing op inside the nested stream rejects at install; arity 3
 *     rejects; a nested param load past `arity + capCount` rejects; a capture-count underflow rejects;
 *  4. a real composition round trip: a Button-like fixture whose onClick data lambda writes a
 *     MutableState captured from the outer body through the self-primed universal setter; the state
 *     updates and the recompose renders the new value through the same remember slot.
 *
 * Containment (as in the opcode KDoc): the materialized lambda's invocation is not wrapped, so a throw
 * propagates exactly as the compiled lambda's would. Event dispatch runs outside composition, and a
 * compiled onClick throw kills a Kotlin/Native app too.
 */
class PlainLambdaNInterpreterTest {

  private val buttonExitId = 0x47B1
  private val labelExitId = 0x47B2

  private val invoked = ArrayList<String>()

  /** The last onClick-position lambda a button-like exit received (the "tap" handle). */
  private var capturedOnClick: Any? = null

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanSetterRegistry.clear()
    HotSwanLambdaRegistry.clear()
    invoked.clear()
    capturedOnClick = null
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> invoked.add("label:${args[0]}") }
    // The button-like exit stand-in: args[0] is the onClick lambda. It is captured (not invoked) so the
    // test can fire it later outside composition, where real event dispatch runs.
    HotSwanExitRegistry.register(buttonExitId) { args, _, _ ->
      capturedOnClick = args[0]
      invoked.add("button")
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanGetterRegistry.clear()
    HotSwanSetterRegistry.clear()
    HotSwanLambdaRegistry.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun arityOneLambdaRunsWithInvocationArgsLeadingAndCapturesTrailing() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val fnId = "test.record".hashCode()
    HotSwanFunctionRegistry.register(fnId) { args -> invoked.add("fn:${args[0]}:${args[1]}") }
    // Body: record(v = params[0], the invocation arg; tag = params[1], the capture). Statement
    // position: the op-13 result is discarded by op 44 (the fire-and-forget shape).
    val nested = OpStream(
      intArrayOf(OP_LOAD_PARAM, 0, OP_LOAD_PARAM, 1, OP_INVOKE_REGISTERED, fnId, 2, OP_POP),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, // the capture ("CAP")
        OP_PUSH_PLAIN_LAMBDA_N, 1, 1, 1, // [47, nestedIdx, arity 1, capCount 1]
        OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1,
      ),
      arrayOf("CAP", nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    // The typed cast a compiled callee performs; must succeed on Kotlin/Native via the erased Function1.
    @Suppress("UNCHECKED_CAST")
    val onChange = capturedOnClick as (String) -> Unit
    onChange("ARG") // event dispatch, outside composition
    assertEquals(
      listOf("button", "fn:ARG:CAP"),
      invoked,
      "the data lambda must run its nested plain body with params' = [invocation args] + caps " +
        "(ARG leading, CAP trailing)",
    )
  }

  @Test
  fun valueReturningTailSurfacesThroughTheMaterializedLambda() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // Body: `{ v -> v }`; the op-45 tail makes the invocation's return the popped top.
    val nested = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_RETURN_VALUE), arrayOf())
    val stream = OpStream(
      intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 1, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
      arrayOf(nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    @Suppress("UNCHECKED_CAST")
    val echo = capturedOnClick as (String) -> String
    assertEquals("echo", echo("echo"), "an op-45 tail must surface as the materialized lambda's return")
  }

  /** An edited body reinstalls as fresh data over an old generation. */
  @Test
  fun editedBodyReinstallsOverAnOldGeneration() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val fnId = "test.recordOne".hashCode()
    HotSwanFunctionRegistry.register(fnId) { args -> invoked.add("run:${args[0]}") }

    fun streamRecording(tag: String): OpStream {
      val nested = OpStream(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, fnId, 1, OP_POP),
        arrayOf(tag),
      )
      return OpStream(
        intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
        arrayOf(nested),
      )
    }

    // Generation 1: the "baseline reload".
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, streamRecording("v1"), valueParamCount = 1))
    advance()
    @Suppress("UNCHECKED_CAST")
    (capturedOnClick as () -> Unit).invoke()
    // Generation 2: the edited body, a different nested stream. Under op 19 this would be a moved
    // factory id and an install rejection. As data it must apply, with the lambda registry empty the
    // whole time.
    assertFalse(
      HotSwanLambdaRegistry.isRegistered(0),
      "control: no baseline lambda factory is registered anywhere in this test",
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, streamRecording("v2"), valueParamCount = 1),
      "an edited data-lambda body must REINSTALL over the old generation — no foreign id, no bail",
    )
    advance()
    @Suppress("UNCHECKED_CAST")
    (capturedOnClick as () -> Unit).invoke()
    assertEquals(
      listOf("button", "run:v1", "button", "run:v2"),
      invoked,
      "the second generation's EDITED body must run (the vocabulary-bound exemption proof)",
    )
  }

  @Test
  fun validatorRejectsMalformedNestedStreams() {
    val empty = OpStream(intArrayOf(), arrayOf())
    // A composer-needing op inside the nested stream: reject at install (the plain-mode gate), never
    // execPlainLoop's defense-in-depth throw at invoke.
    val composerNested = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1),
      arrayOf("x"),
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(composerNested),
        ),
        valueParamCount = 1,
      ),
      "a composable EXIT inside a data-lambda body must reject at install — no composer to thread",
    )
    // Arity 3: beyond buildPlainLambdaN's literal shapes (0..2).
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 3, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(empty),
        ),
        valueParamCount = 1,
      ),
      "arity 3 must reject — the runtime materializes 0..2 only",
    )
    // A nested param load past arity + capCount (= 1): out of the lambda's param space.
    val outOfBound = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 0), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 1, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(outOfBound),
        ),
        valueParamCount = 1,
      ),
      "a nested param load past arity + capCount must reject at install",
    )
    // Capture-count underflow: capCount 1 with nothing statically pushed.
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 1, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(empty),
        ),
        valueParamCount = 1,
      ),
      "a capture-count underflow must reject at install",
    )
    // Truncated operands (the op needs 3): reject, never read past the array at render.
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0), arrayOf(empty)),
        valueParamCount = 1,
      ),
      "truncated op-47 operands must reject at install",
    )
    // A mid-nested op 45: everything after it is unreachable, so reject.
    val midReturn = OpStream(
      intArrayOf(OP_PUSH_NULL, OP_RETURN_VALUE, OP_PUSH_NULL, OP_POP),
      arrayOf(),
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(midReturn),
        ),
        valueParamCount = 1,
      ),
      "a mid-stream op-45 inside the nested body must reject at install",
    )
  }

  /**
   * A real composition round trip with a Button fixture: the onClick data lambda writes a MutableState
   * the outer body remembered (an op-46 factory and an op-34 slot), through the self-primed universal
   * `MutableState.value=` setter; the write invalidates the block's scope and the recompose renders
   * the new value through the same remember slot.
   */
  @Test
  fun onClickDataLambdaMutatesACapturedStateAndTheRecomposeShowsIt() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val msId = "test.mutableStateOf".hashCode()
    HotSwanFunctionRegistry.register(msId) { args -> mutableStateOf(args[0]) }
    val stateValueId = "androidx.compose.runtime.State.value".hashCode()
    HotSwanGetterRegistry.register(stateValueId) { r ->
      @Suppress("UNCHECKED_CAST")
      (r as MutableState<Any?>).value
    }
    // remember { mutableStateOf("init") }: the op-46 ops-encoded factory feeding the op-34 slot.
    val factory = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, msId, 1, OP_RETURN_VALUE),
      arrayOf("init"),
    )
    // onClick = { state.value = "clicked" }; params[0] is the captured live state (arity 0).
    val onClickBody = OpStream(
      intArrayOf(
        OP_LOAD_PARAM, 0,
        OP_LOAD_CONST, 0,
        OP_INVOKE_SETTER, HotSwanSetterRegistry.MUTABLE_STATE_VALUE_SET,
      ),
      arrayOf("clicked"),
    )
    val stream = OpStream(
      intArrayOf(
        OP_PUSH_PLAIN_LAMBDA0, 0, 0, // the remember factory as data
        OP_REMEMBER_VALUE_SLOT, 0, // locals[0] = the live MutableState (same slot across recomposes)
        OP_LOAD_LOCAL, 0, // the capture push
        OP_PUSH_PLAIN_LAMBDA_N, 1, 0, 1, // onClick = data lambda, arity 0, 1 capture
        OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1, // Button(onClick)
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_GETTER, stateValueId, // state.value: a live snapshot read on this block's scope
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1, // Label(state.value)
      ),
      arrayOf(factory, onClickBody),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    // The reloaded body re-enters GreetingV3's group, so op 34's `rememberedValue()` finds the
    // baseline body's live remember slot (its `mutableStateOf(0)`) and the factory does not re-run.
    // The first render therefore shows the inherited live value `0`, not the new factory's "init".
    assertEquals(
      listOf("button", "label:0"),
      invoked,
      "first render must show the LIVE state inherited through the same remember slot (state preserved)",
    )
    // The "tap": event dispatch outside composition, through the compiled callee's typed cast.
    @Suppress("UNCHECKED_CAST")
    (capturedOnClick as () -> Unit).invoke()
    advance()
    assertEquals(
      listOf("button", "label:0", "button", "label:clicked"),
      invoked,
      "the write through the captured live state must invalidate and re-render with the NEW value — " +
        "same remember slot, state preserved",
    )
  }
}
