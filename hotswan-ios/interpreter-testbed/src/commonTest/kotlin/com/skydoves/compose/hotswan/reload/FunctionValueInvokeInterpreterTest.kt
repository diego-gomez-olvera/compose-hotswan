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

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [OP_INVOKE_FUNCTION_VALUE] (op 50): a stream invokes a plain function value it loaded, by arity.
 *
 *  1. inside a data lambda (op-47), a captured callback is called with the lambda's own argument, the
 *     `onSelect = { item -> onSelectRoute(item) }` shape, and its result is discarded by op-44;
 *  2. every arity the runtime calls (0..3) passes its args in push order and returns the callee's value;
 *  3. in a composable body, a value position (`Text(format(x))`) feeds the invoked value to an exit;
 *  4. the validator admits the function under up to three args and rejects an arity past the band, a negative one, a
 *     truncated operand, and a stack that does not hold the function under its args.
 */
class FunctionValueInvokeInterpreterTest {

  private val buttonExitId = 0x50B1
  private val labelExitId = 0x50B2

  private val invoked = ArrayList<String>()

  /** The last onClick-position lambda the button-like exit received. */
  private var capturedOnClick: Any? = null

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    HotSwanLambdaRegistry.clear()
    invoked.clear()
    capturedOnClick = null
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> invoked.add("label:${args[0]}") }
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
    HotSwanLambdaRegistry.clear()
  }

  @Test
  fun aDataLambdaCallsItsCapturedCallbackWithItsOwnArgument() = runComposition {
    setContent { GreetingV3(Sink()) }
    advance()
    val onSelectRoute: (String) -> Unit = { invoked.add("route:$it") }
    // `onSelect = { item -> onSelectRoute(item) }`: params' = [item, onSelectRoute (the capture)].
    val nested = OpStream(
      intArrayOf(OP_LOAD_PARAM, 1, OP_LOAD_PARAM, 0, OP_INVOKE_FUNCTION_VALUE, 1, OP_POP),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0,
        OP_PUSH_PLAIN_LAMBDA_N, 1, 1, 1,
        OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1,
      ),
      arrayOf(onSelectRoute, nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    @Suppress("UNCHECKED_CAST")
    (capturedOnClick as (String) -> Unit).invoke("speakers")
    assertEquals(listOf("button", "route:speakers"), invoked, "the captured callback runs with the lambda's argument")
  }

  @Test
  fun everyArityPassesItsArgsInPushOrderAndReturnsTheValue() = runComposition {
    setContent { GreetingV3(Sink()) }
    advance()
    val f0: () -> String = { "zero" }
    val f1: (String) -> String = { a -> "one($a)" }
    val f2: (String, String) -> String = { a, b -> "two($a,$b)" }
    val f3: (String, String, String) -> String = { a, b, c -> "three($a,$b,$c)" }
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, OP_INVOKE_FUNCTION_VALUE, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_CONST, 1, OP_LOAD_CONST, 4, OP_INVOKE_FUNCTION_VALUE, 1, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_CONST, 2, OP_LOAD_CONST, 4, OP_LOAD_CONST, 5, OP_INVOKE_FUNCTION_VALUE, 2,
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_CONST, 3, OP_LOAD_CONST, 4, OP_LOAD_CONST, 5, OP_LOAD_CONST, 6, OP_INVOKE_FUNCTION_VALUE, 3,
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf(f0, f1, f2, f3, "a", "b", "c"),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("label:zero", "label:one(a)", "label:two(a,b)", "label:three(a,b,c)"),
      invoked,
      "each arity is called with its args in push order, and its value reaches the EXIT",
    )
  }

  @Test
  fun aValueReturningDataLambdaReturnsWhatTheCallbackReturns() = runComposition {
    setContent { GreetingV3(Sink()) }
    advance()
    val label: (String) -> String = { "<$it>" }
    // `{ s -> label(s) }` as a value-returning lambda: the op-45 tail returns the invoked value.
    val nested = OpStream(
      intArrayOf(OP_LOAD_PARAM, 1, OP_LOAD_PARAM, 0, OP_INVOKE_FUNCTION_VALUE, 1, OP_RETURN_VALUE),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_PLAIN_LAMBDA_N, 1, 1, 1, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
      arrayOf(label, nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    @Suppress("UNCHECKED_CAST")
    assertEquals("<x>", (capturedOnClick as (String) -> String).invoke("x"))
  }

  /**
   * Straight at the validator, each stream otherwise valid, so the only thing that can refuse it is op 50's own
   * rule (going through `install` with an exit after the call would let that exit's underflow refuse every case
   * whether or not the rule existed).
   */
  @Test
  fun theValidatorAdmitsExactlyWhatTheRuntimeCanCall() {
    val f1: (String) -> String = { it }
    fun valid(vararg ops: Int) = validateOpStream(OpStream(ops, arrayOf(f1, "a")), valueParamCount = 1)
    assertTrue(valid(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_INVOKE_FUNCTION_VALUE, 1, OP_POP), "the function under its argument")
    assertFalse(
      valid(OP_LOAD_CONST, 1, OP_INVOKE_FUNCTION_VALUE, 1),
      "a lone argument is not also the function: the runtime's pop would underflow",
    )
    assertTrue(
      valid(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_LOAD_CONST, 1, OP_LOAD_CONST, 1, OP_INVOKE_FUNCTION_VALUE, 3, OP_POP),
      "three arguments, the widest call",
    )
    assertFalse(
      valid(
        OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_LOAD_CONST, 1, OP_LOAD_CONST, 1, OP_LOAD_CONST, 1,
        OP_INVOKE_FUNCTION_VALUE, 4, OP_POP,
      ),
      "four arguments on a deep enough stack are still past the arity the runtime calls",
    )
    assertFalse(valid(OP_LOAD_CONST, 0, OP_INVOKE_FUNCTION_VALUE, -1, OP_POP), "a negative arity")
    assertFalse(valid(OP_LOAD_CONST, 0, OP_INVOKE_FUNCTION_VALUE), "a missing operand is refused, never read past the array")
  }

  @Test
  fun aDataLambdaBodyMayInvokeAFunctionValue() {
    // The plain allowlist: a nested data-lambda body holding op-50 installs; without it the body would reject as a
    // composer-needing op.
    val nested = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP), arrayOf())
    val f0: () -> Unit = {}
    assertTrue(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_PLAIN_LAMBDA_N, 1, 0, 1, OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1),
          arrayOf(f0, nested),
        ),
        valueParamCount = 1,
      ),
      "op-50 inside a data-lambda body is in the plain allowlist",
    )
  }
}
