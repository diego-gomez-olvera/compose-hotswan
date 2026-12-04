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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_RETURN_VALUE (45), the value-returning block ABI that non-Unit subjects and
 * non-Unit composables share. What these pin:
 *
 *  1. a value stream (`[…push…, 45]`) returns its popped top through `runOps` to the adapter shell's
 *     `interpret(...) as T` contract; a Unit stream still returns null;
 *  2. op 45 is top-level only: a nested content sub-stream ending in 45 rejects at install (its exec
 *     frame's return is discarded, so accepting it would silently drop the value at render);
 *  3. a mid-stream 45 rejects (unreachable ops after it would skew every static invariant);
 *  4. an empty-stack 45 rejects.
 */
class ValueReturnInterpreterTest {

  private val contentExitId = 0x45D3

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun aValueStreamReturnsItsTopThroughTheBlock() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val stream = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf("computed"))
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    var got: Any? = null
    setContent {
      val c = androidx.compose.runtime.currentComposer
      @Suppress("UNCHECKED_CAST")
      val block = HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline = Unit) as (Any?, Composer, Int) -> Any?
      got = block("arg", c, 0)
    }
    advance()
    assertEquals(
      "computed",
      got,
      "op-45 must surface the popped top as the BLOCK's return value - the `interpret(...) as T` ABI",
    )
  }

  @Test
  fun aUnitStreamStillReturnsNull() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    HotSwanExitRegistry.register(contentExitId) { _, _, _ -> }
    val stream = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, contentExitId, 1), arrayOf("x"))
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    var got: Any? = "sentinel"
    setContent {
      val c = androidx.compose.runtime.currentComposer
      @Suppress("UNCHECKED_CAST")
      val block = HotSwanBlocks.blockFor(GREETINGV3_KEY, baseline = Unit) as (Any?, Composer, Int) -> Any?
      got = block("arg", c, 0)
    }
    advance()
    assertEquals(null, got, "a Unit stream (no op-45) must keep returning null — legacy adapters discard it")
  }

  @Test
  fun consultValueRunsTheInstalledBlockAndWrapsTheResult() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // Install outside composition (the real transport does too): an in-composition install would
    // self-invalidate the very scope doing it (generation bump + generation read in one scope = recompose loop).
    val stream = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_RETURN_VALUE), arrayOf())
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    var absent: Any? = "sentinel"
    var present: Any? = null
    setContent {
      val c = androidx.compose.runtime.currentComposer
      absent = HotSwanBlocks.consultValue(0x0BAD1DEA, arrayOf("in"), c) // never-installed key
      present = HotSwanBlocks.consultValue(GREETINGV3_KEY, arrayOf("in"), c)
    }
    advance()
    assertEquals(null, absent, "no installed block must yield null — the prologue falls through to the baseline")
    assertEquals(
      "in",
      (present as? Array<*>)?.get(0),
      "consultValue must invoke the installed value block (param echo via op-45) and WRAP the result",
    )
  }

  @Test
  fun opsEncodedFactoryFeedsTheRememberSlot() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // `remember { <factory> }` with the factory as data: op 46 pushes a Function0 running the nested
    // plain value stream ([7 "made", 45]); op 34 pops it as the factory and binds the slot; the body
    // then returns the slot's value (op 45) so the whole loop is observable.
    val factory = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf("made"))
    val stream = OpStream(
      intArrayOf(
        OP_PUSH_PLAIN_LAMBDA0, 0, 0,
        OP_REMEMBER_VALUE_SLOT, 0,
        OP_LOAD_LOCAL, 0,
        OP_RETURN_VALUE,
      ),
      arrayOf(factory),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "an ops-encoded factory must validate — it keeps `remember { … }` within the existing opcodes",
    )
    var got: Any? = null
    setContent {
      val c = androidx.compose.runtime.currentComposer
      got = HotSwanBlocks.consultValue(GREETINGV3_KEY, arrayOf("arg"), c)
    }
    advance()
    assertEquals("made", (got as? Array<*>)?.get(0), "the factory's produced value must land in the slot and return")
  }

  @Test
  fun aValuelessFactoryNestedRejects() {
    // A nested stream that does not end in op 45 would return null and silently poison the remember slot.
    val bad = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_POP), arrayOf("x"))
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA0, 0, 0, OP_POP), arrayOf(bad)),
        valueParamCount = 1,
      ),
      "an op-46 nested must END in OP_RETURN_VALUE — a factory must produce",
    )
  }

  @Test
  fun nestedContentMayNotReturnAValue() {
    HotSwanExitRegistry.registerContent(contentExitId) { _, content, composer, _ -> content(composer, 0) }
    val nested = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf("v"))
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, contentExitId, 0), arrayOf(nested)),
        valueParamCount = 1,
      ),
      "op-45 inside a nested content sub-stream must reject — its exec frame's return is DISCARDED",
    )
  }

  @Test
  fun midStreamAndEmptyStackReturnReject() {
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE, OP_LOAD_CONST, 0), arrayOf("v")),
        valueParamCount = 1,
      ),
      "a MID-stream op-45 must reject — everything after it is unreachable at render",
    )
    assertFalse(
      HotSwanBlocks.install(GREETINGV3_KEY, OpStream(intArrayOf(OP_RETURN_VALUE), arrayOf()), valueParamCount = 1),
      "an empty-stack op-45 must reject",
    )
  }
}
