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
 * The side channel for the registered value-exit invoker, the `collectAsStateWithLifecycle()` stand-in.
 * The invoker performs a real composer `remember` (the low-level `rememberedValue` /
 * `updateRememberedValue` pair `remember {}` lowers to, the lowered form the compiler-generated invoker
 * carries, which source cannot write as a `@Composable` from the invoker's plain-lambda position), so
 * [rememberToken] identity across reloads shows its slot survived.
 */
private object ValueSourceRecorder {
  var invocations: Int = 0
  var lastChanged: Int? = null
  var rememberToken: Any? = null

  fun reset() {
    invocations = 0
    lastChanged = null
    rememberToken = null
  }
}

/**
 * End-to-end: an interpreted body binds a value-exit result and a registered-function result into locals
 * and feeds their composition into a real compiled `@Composable` exit:
 *
 * `OP_INVOKE_COMPOSABLE_VALUE(valueId, 0)` → `OP_STORE_LOCAL 0` →
 * `OP_LOAD_CONST/OP_LOAD_CONST` → `OP_INVOKE_REGISTERED(padId, 2)` → `OP_STORE_LOCAL 1` →
 * `OP_LOAD_LOCAL 0` → `OP_LOAD_LOCAL 1` → `OP_INVOKE_REGISTERED(joinId, 2)` →
 * `OP_INVOKE_COMPOSABLE_STACK(LABEL_ID, 1)`
 *
 * This is the chain a delegated-local body like
 * `val x by vm.state.collectAsStateWithLifecycle(); Label("$x|${"Modifier".padding(8)}")` lowers to. A fake
 * function pair and value invoker are registered in the test (the shapes the compiler registrar emits).
 * Covers:
 *
 *  (a) the value [Label] receives is the fn-applied composite of the value-exit result and the
 *      receiver-first registered-factory result; it appears in no const pool, so only genuine op-13/14
 *      dispatch and op-15/16 local plumbing can produce it;
 *  (b) the value-exit invoker is called with the live composer and `changed = 0`, and its own `remember`
 *      slot (the low-level lowered form) persists across recomposition and across a same-stream reload
 *      (the `collectAsStateWithLifecycle()` state-preservation property);
 *  (c) slot fidelity holds around these ops: the outer interpreter counter and [Label]'s own `remember`
 *      token survive the reload (ops 13/15/16 do not touch the composer; op 14 is a real composable call in
 *      a stable position);
 *  (d) a nested content sub-stream runs with its own fresh locals (the documented scoping): its own
 *      store → load works inside the callee's group.
 */
class RegisteredCallOpsInterpreterTest {

  private val padId = 0xFB1
  private val joinId = 0xFB2
  private val valueId = 0xFB3
  private val wrapId = 0xFB4

  /**
   * The reload body described above. Const pool: the OP_EMIT prefix and the fn inputs only ("Modifier", 8);
   * the composite Label text exists in no const, so a const-path bug could never fake the assertions.
   */
  private fun registeredCallChainStream(): OpStream =
    OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_INVOKE_COMPOSABLE_VALUE, valueId, 0,
        OP_STORE_LOCAL, 0,
        OP_LOAD_CONST, 1,
        OP_LOAD_CONST, 2,
        OP_INVOKE_REGISTERED, padId, 2,
        OP_STORE_LOCAL, 1,
        OP_LOAD_LOCAL, 0,
        OP_LOAD_LOCAL, 1,
        OP_INVOKE_REGISTERED, joinId, 2,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      arrayOf("World", "Modifier", 8),
    )

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    ContainerRecorder.reset()
    ValueSourceRecorder.reset()
    // Register the fakes: the registrations the compiler-generated per-module registrar emits.
    // The Modifier-factory-like fn: args are in push order, args[0] = the receiver (extension convention).
    HotSwanFunctionRegistry.register(padId) { args -> "${args[0]}.padding(${args[1]})" }
    HotSwanFunctionRegistry.register(joinId) { args -> "${args[0]}|${args[1]}" }
    HotSwanFunctionRegistry.register(wrapId) { args -> "<${args[0]}>" }
    // The value-exit invoker: a real remember-using value-returning composable in lowered form (see
    // [ValueSourceRecorder]); remembers a token in the block's group and returns the "collected" value.
    HotSwanValueExitRegistry.register(valueId) { args, c, changed ->
      ValueSourceRecorder.invocations++
      ValueSourceRecorder.lastChanged = changed
      check(args.isEmpty()) { "the zero-arg value-EXIT must receive no args, got ${args.size}" }
      val existing = c.rememberedValue()
      val token = if (existing === Composer.Empty) Any().also { c.updateRememberedValue(it) } else existing
      ValueSourceRecorder.rememberToken = token
      "collected"
    }
    HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
      HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanValueExitRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    ContainerRecorder.reset()
    ValueSourceRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun interpreterFeedsValueExitAndRegisteredFnThroughLocalsIntoRealComposablePreservingState() =
    runComposition {
      val sink = Sink()
      setContent { GreetingV3(sink) }
      advance()
      assertEquals("Hello 0", sink.text, "compiled baseline renders first")

      Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
      advance()
      assertEquals("Hello 5", sink.text, "state advances through the baseline")

      // Reload to the interpreted chain body.
      assertTrue(
        HotSwanBlocks.install(GREETINGV3_KEY, registeredCallChainStream(), valueParamCount = 1),
        "the registered value-EXIT + fn + locals chain must install",
      )
      advance()

      // (c) outer slot fidelity: the interpreter counter survived the reload.
      assertEquals("World 5", sink.text, "outer counter preserved through the registered-call body")
      // (a) Label received the fn-applied composite of the value-exit result and the receiver-first
      // factory result, routed through locals, and present in no const pool.
      assertEquals(
        "collected|Modifier.padding(8)",
        LabelRecorder.lastText,
        "op-14's result and op-13's receiver-first result flowed through op-15/16 locals into the EXIT",
      )
      // (b) the value exit ran with the live composer at changed = 0 and did a real remember.
      assertEquals(0, ValueSourceRecorder.lastChanged, "the value-EXIT invoker is called with changed = 0")
      val valueToken1 = ValueSourceRecorder.rememberToken
      assertNotNull(valueToken1, "the value-EXIT did its OWN remember (a live composer was threaded)")
      val labelToken1 = LabelRecorder.rememberToken
      assertNotNull(labelToken1, "Label did its OWN remember through the chain")

      // (b) an ordinary recompose (counter bump) re-runs the body: the value exit re-executes and re-enters
      // the same slot (its remember token is identity-stable).
      val invocationsBeforeBump = ValueSourceRecorder.invocations
      Snapshot.withMutableSnapshot { sink.counter!!.value = 6 }
      advance()
      assertEquals("World 6", sink.text, "the interpreted body re-ran on the counter bump")
      assertTrue(
        ValueSourceRecorder.invocations > invocationsBeforeBump,
        "the value-EXIT re-executed on recomposition",
      )
      assertSame(
        valueToken1,
        ValueSourceRecorder.rememberToken,
        "the value-EXIT's remember slot persisted across recomposition",
      )

      // (b)+(c) a same-stream reload (a genuine second install) preserves the value exit's slot and
      // Label's (the collectAsStateWithLifecycle state-preservation property).
      assertTrue(
        HotSwanBlocks.install(GREETINGV3_KEY, registeredCallChainStream(), valueParamCount = 1),
        "the same-stream reload must install",
      )
      advance()
      assertSame(
        valueToken1,
        ValueSourceRecorder.rememberToken,
        "the value-EXIT's remember slot survived a same-stream reload",
      )
      assertSame(labelToken1, LabelRecorder.rememberToken, "Label's slot survived the reload too")
      assertEquals(
        "collected|Modifier.padding(8)",
        LabelRecorder.lastText,
        "the composite value still flows after the reload",
      )
      assertEquals("World 6", sink.text, "outer counter still preserved after the reload")
    }

  @Test
  fun nestedContentSubStreamRunsWithItsOwnFreshLocals() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // (d) `Container { Label(<wrapped local>) }`: the nested stream binds its own local 0 (slot numbers
    // collide with nothing outer: the outer stream stores no locals, and validation would reject a nested
    // load of an outer slot anyway). Its own store → load must work inside the callee.
    val nested = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0,
        OP_INVOKE_REGISTERED, wrapId, 1,
        OP_STORE_LOCAL, 0,
        OP_LOAD_LOCAL, 0,
        OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1,
      ),
      arrayOf("Kid"),
    )
    val outer = OpStream(
      intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1),
      arrayOf("World", nested),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, outer, valueParamCount = 1),
      "the nested-locals content stream must validate + install",
    )
    advance()

    assertEquals("World 0", sink.text, "the outer interpreted body ran")
    assertNotNull(ContainerRecorder.rememberToken, "Container executed with its own remember")
    assertEquals(
      "<Kid>",
      LabelRecorder.lastText,
      "the nested sub-stream's OWN store→load fed the wrapped value to Label inside the callee's group",
    )
  }
}
