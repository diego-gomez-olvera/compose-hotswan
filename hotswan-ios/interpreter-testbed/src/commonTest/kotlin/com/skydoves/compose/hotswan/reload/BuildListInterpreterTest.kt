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

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_BUILD_LIST (op 35), the vararg/`listOf(a, b)` carrier, driven through a live
 * composition on the real Kotlin/Native runtime. The op's contract:
 *
 *  1. push order is element order (first pushed = element 0); a reversed pop would silently permute
 *     every list literal in every stream;
 *  2. the empty literal (`listOf()`) is `n = 0`: pops nothing, pushes an empty list;
 *  3. the produced value is an immutable `kotlin.collections.List`, exactly what the compiled `listOf`
 *     intrinsic yields, observed by a registered exit receiving it as an argument;
 *  4. validation: truncated op, negative count, and a count deeper than the stack all reject at install.
 */
class BuildListInterpreterTest {

  private val labelExitId = 0xB157
  private var receivedList: Any? = null

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    receivedList = null
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> receivedList = args[0] }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun pushOrderIsElementOrder() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // [LOAD_CONST "a"][LOAD_CONST "b"][LOAD_CONST "c"][BUILD_LIST 3][INVOKE_COMPOSABLE_STACK exit 1]
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_LOAD_CONST, 2,
        OP_BUILD_LIST, 3,
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf("a", "b", "c"),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()

    assertEquals(
      listOf("a", "b", "c"),
      receivedList,
      "first-pushed must be element 0 — a reversed pop permutes every list literal",
    )
    assertTrue(receivedList is List<*>, "the EXIT must receive a real kotlin List")
  }

  @Test
  fun theEmptyLiteralPopsNothing() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val stream = OpStream(
      intArrayOf(OP_BUILD_LIST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1),
      arrayOf(),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(emptyList<Any?>(), receivedList, "`listOf()` is n = 0: pop nothing, push empty")
  }

  /** Op 41, the setOf twin: push order = insertion order, and the product is a real Set. */
  @Test
  fun buildSetPushOrderIsInsertionOrder() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_LOAD_CONST, 0,
        OP_BUILD_SET, 3,
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf("a", "b"),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertTrue(receivedList is Set<*>, "the EXIT must receive a real kotlin Set")
    assertEquals(
      listOf("a", "b"),
      (receivedList as Set<*>).toList(),
      "insertion order (dup collapsed) must match push order — the compiled setOf shape",
    )
  }

  @Test
  fun validationRejectsTruncatedNegativeAndUnderflow() {
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, OpStream(intArrayOf(OP_BUILD_LIST), arrayOf()), valueParamCount = 1),
      "a truncated op-35 must reject at install",
    )
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, OpStream(intArrayOf(OP_BUILD_LIST, -1), arrayOf()), valueParamCount = 1),
      "a negative element count must reject",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_BUILD_LIST, 2), arrayOf("x")),
        valueParamCount = 1,
      ),
      "a count deeper than the stack must reject — popping past the bottom corrupts the frame",
    )
  }
}
