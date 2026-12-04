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

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_PUSH_SUSPEND_LAMBDA (42) / OP_INVOKE_SETTER (43), the suspend-lambda shim for
 * arguments like `block: SuspendFunction1`. What these pin:
 *
 *  1. op 42 pushes a real `SuspendFunctionN` value the exit's erased cast accepts, and invoking it runs
 *     the nested plain stream with `params' = [lambda params] + caps`: the `LaunchedEffect(Unit) {
 *     focusRequester.requestFocus() }` shape (a registered plain call inside the body);
 *  2. op 43 writes through a captured live `MutableState` (`focusRequested = true` on an outer delegated
 *     local) via the self-primed universal `MutableState.value=` setter id, with no registrar having run
 *     ([HotSwanSetterRegistry] primes it);
 *  3. plain-mode validation: a composer-needing op ([OP_INVOKE_COMPOSABLE_STACK]) inside the nested
 *     stream rejects at install (never [execPlainOps]'s defense-in-depth throw at invoke);
 *  4. an unregistered setter id rejects at install; arity > 2 rejects; a nested param load past
 *     `arity + capCount` rejects;
 *  5. op 43 also works in the main composable grammar (statement-position delegate write).
 */
class SuspendLambdaInterpreterTest {

  private val suspendExitId = 0x42D1
  private val labelExitId = 0x42D2

  private val invoked = ArrayList<String>()

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanSetterRegistry.clear()
    invoked.clear()
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> invoked.add("label:${args[0]}") }
    // The suspend-taking exit stand-in (the LaunchedEffect shape): args[0] is a plain key, args[1] the
    // suspend lambda. The erased cast and synchronous startCoroutine mirror how the real callee consumes
    // it (the shim's bodies are suspension-free, so completion is inline).
    //
    // It launches unconditionally (it discards the composer and never consults args[0] as a key), so it
    // says nothing about `LaunchedEffect`'s keyed-`remember` contract. That contract, and the iOS-specific
    // limitation that follows from it (a key-unchanged reload re-materializes the block and Compose then
    // discards it, so a running effect never sees the edit, where Android's late-bound `invokeSuspend`
    // can), is pinned in [KeyedEffectReloadSemanticsTest]. Widening this stand-in would change what the
    // five tests below measure.
    HotSwanExitRegistry.register(suspendExitId) { args, _, _ ->
      @Suppress("UNCHECKED_CAST")
      val block = args[1] as suspend (Any?) -> Unit
      block.startCoroutine("SCOPE", Continuation(EmptyCoroutineContext) {})
      invoked.add("effect:${args[0]}")
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanSetterRegistry.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun suspendLambdaArgRunsItsPlainBodyWithScopeAndCapture() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val fnId = "test.requestFocus".hashCode()
    HotSwanFunctionRegistry.register(fnId) { args -> invoked.add("focus:${args[0]}:${args[1]}") }
    // Body: requestFocus(scope=param0, capture=param1); params' = [scope] + caps, arity 1, capCount 1.
    // Statement position: the op-13 result is discarded by op 44 (fire-and-forget).
    val nested = OpStream(
      intArrayOf(OP_LOAD_PARAM, 0, OP_LOAD_PARAM, 1, OP_INVOKE_REGISTERED, fnId, 2, OP_POP),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, // the plain arg (the effect key)
        OP_LOAD_CONST, 1, // the capture
        OP_PUSH_SUSPEND_LAMBDA, 2, 1, 1,
        OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 2,
      ),
      arrayOf("k1", "CAP", nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("focus:SCOPE:CAP", "effect:k1"),
      invoked,
      "the suspend lambda must run its nested plain body with params' = [scope] + caps, " +
        "and the EXIT must receive exactly the plain stack args",
    )
  }

  /** The universal setter id works with no registrar having run. */
  @Test
  fun capturedDelegateWriteGoesThroughTheSelfPrimedSetter() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val live = mutableStateOf(false)
    // Body: `focusRequested = true`: [LOAD_PARAM cap(1), LOAD_CONST true, SETTER MutableState.value=].
    val nested = OpStream(
      intArrayOf(
        OP_LOAD_PARAM, 1,
        OP_LOAD_CONST, 0,
        OP_INVOKE_SETTER, HotSwanSetterRegistry.MUTABLE_STATE_VALUE_SET,
      ),
      arrayOf(true),
    )
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0,
        OP_LOAD_CONST, 1, // capture: the live state
        OP_PUSH_SUSPEND_LAMBDA, 2, 1, 1,
        OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 2,
      ),
      arrayOf("k2", live, nested),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "the universal MutableState.value= id must validate with NO registrar priming — self-primed",
    )
    advance()
    assertTrue(live.value, "the captured live MutableState must have been WRITTEN by the lambda body")
  }

  @Test
  fun plainModeRejectsComposerOpsInsideTheSuspendBody() {
    val nested = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1),
      arrayOf("x"),
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_SUSPEND_LAMBDA, 0, 1, 0, OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 1),
          arrayOf(nested),
        ),
        valueParamCount = 1,
      ),
      "a composable EXIT inside a suspend body must reject at INSTALL — there is no composer to thread",
    )
  }

  @Test
  fun validationBoundsSetterIdArityAndNestedParamSpace() {
    // Unregistered setter id (in the main grammar): reject.
    val live = mutableStateOf(1)
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_INVOKE_SETTER, 12345),
          arrayOf(live, 7),
        ),
        valueParamCount = 1,
      ),
      "an unregistered setter id must reject at install",
    )
    // Arity 3: beyond the runtime's literal set.
    val empty = OpStream(intArrayOf(), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_SUSPEND_LAMBDA, 0, 3, 0, OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 1),
          arrayOf(empty),
        ),
        valueParamCount = 1,
      ),
      "arity 3 must reject — buildSuspendLambda has literal shapes for 0..2 only",
    )
    // Nested LOAD_PARAM past arity + capCount (= 1): out of the lambda's param space.
    val outOfBound = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_STORE_LOCAL, 0), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_PUSH_SUSPEND_LAMBDA, 0, 1, 0, OP_INVOKE_COMPOSABLE_STACK, suspendExitId, 1),
          arrayOf(outOfBound),
        ),
        valueParamCount = 1,
      ),
      "a nested param load past arity + capCount must reject at install",
    )
  }

  @Test
  fun setterWorksInTheMainComposableGrammarToo() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val live = mutableStateOf(0)
    val stream = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_INVOKE_SETTER, HotSwanSetterRegistry.MUTABLE_STATE_VALUE_SET),
      arrayOf(live, 5),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(5, live.value, "op-43 must apply the write in the main composable grammar as well")
  }
}
