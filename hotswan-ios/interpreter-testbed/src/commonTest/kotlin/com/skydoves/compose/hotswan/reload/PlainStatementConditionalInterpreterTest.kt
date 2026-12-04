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
import kotlin.test.assertTrue

/**
 * A statement `if` in a data lambda, as the producer encodes it with no opcode of its own: `[<condition>, OP_IF_VALUE,
 * then, else, OP_POP]`, each arm its statements and then `OP_PUSH_NULL`, the one value op-22's arms owe. The runtime
 * already ran value arms in the lambda's frame; this pins that an arm made of statements validates in plain mode and
 * that only the taken arm's effects happen.
 */
class PlainStatementConditionalInterpreterTest {

  private val buttonExitId = 0x5C01

  private val invoked = ArrayList<String>()

  /** The last onClick-position lambda the button-like EXIT received. */
  private var capturedOnClick: Any? = null

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
    invoked.clear()
    capturedOnClick = null
    HotSwanExitRegistry.register(buttonExitId) { args, _, _ -> capturedOnClick = args[0] }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    HotSwanFunctionRegistry.clear()
  }

  @Test
  fun onlyTheTakenArmRunsAndTheLambdaReturnsNothing() = runComposition {
    setContent { GreetingV3(Sink()) }
    advance()
    val onA: () -> Unit = { invoked.add("A") }
    val onB: () -> Unit = { invoked.add("B") }
    // `{ flag -> if (flag) onA() else onB() }`: params' = [flag, onA, onB].
    val thenArm = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP, OP_PUSH_NULL), arrayOf())
    val elseArm = OpStream(intArrayOf(OP_LOAD_PARAM, 2, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP, OP_PUSH_NULL), arrayOf())
    val body = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_POP), arrayOf(thenArm, elseArm))
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, OP_LOAD_CONST, 1,
        OP_PUSH_PLAIN_LAMBDA_N, 2, 1, 2,
        OP_INVOKE_COMPOSABLE_STACK, buttonExitId, 1,
      ),
      arrayOf(onA, onB, body),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "a statement conditional installs")
    advance()
    @Suppress("UNCHECKED_CAST")
    val onClick = capturedOnClick as (Boolean) -> Any?
    val results = listOf(onClick(true), onClick(false), onClick(true))
    assertEquals(listOf("A", "B", "A"), invoked, "each call runs exactly the arm its condition picks")
    assertEquals(listOf<Any?>(null, null, null), results, "the popped arm value never becomes the lambda's return")
  }

  @Test
  fun anIfWithNoElseRunsNothingWhenFalse() {
    // The else arm of an `if` with no else is the owed value alone.
    val thenArm = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP, OP_PUSH_NULL), arrayOf())
    val elseArm = OpStream(intArrayOf(OP_PUSH_NULL), arrayOf())
    val body = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_POP), arrayOf(thenArm, elseArm))
    assertTrue(
      validateOpStream(body, valueParamCount = 2, plainMode = true),
      "a statement arm that pops its call's result and pushes the owed value is a net-one plain branch",
    )
    val noOwedValue = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP), arrayOf())
    assertTrue(
      !validateOpStream(OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_IF_VALUE, 0, 1, OP_POP), arrayOf(noOwedValue, elseArm)),
        valueParamCount = 2, plainMode = true),
      "an arm without the owed value is refused, which is why every arm ends in op-25",
    )
  }
}
