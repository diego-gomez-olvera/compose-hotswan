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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * # The loop-group realization pass's own operand-width table, checked against the oracle's mirror
 *
 * `OpStreamProducer.realizeLoopGroups` decides whether Compose would have materialised a loop's coalescable
 * group by walking the finished op-stream, which makes `OpStreamProducer.opWidth` a third copy of the
 * encoding's operand widths, after the runtime's `execOps` (the authority) and [ComposeSlotShapeOracle]'s
 * mirror of it.
 *
 * A third copy is a maintenance hazard, so it is designed to fail safe: an opcode the walker cannot size
 * aborts the pass and leaves every group realized. That is the right failure mode, but a silent one: a
 * drift would quietly stop fixing loops and nothing would go red. This test makes it loud: the two JVM-side
 * tables must agree opcode for opcode, and the oracle's own
 * `every produced op-stream decodes with the mirrored operand widths` test ties the oracle's table back to
 * the runtime's. A new opcode added to the encoding therefore lands here first.
 */
class OpStreamProducerLoopGroupRealizationTest {

  /**
   * Every opcode in the encoding, plus the two beyond it: the neighbours prove the tables agree on
   * rejection too, not just on the values they both happen to know.
   */
  // Every byte-sized opcode, not the ones known today: both tables answer null for an unknown one, and a hard-coded
  // bound would let a new opcode sit outside the comparison.
  private val opcodes: List<Int> = (0..255).toList()

  @Test fun `the realization walker's operand widths equal the oracle's mirror, opcode for opcode`() {
    val disagreeing = opcodes.mapNotNull { op ->
      // Both variable-width ops read their count from the stream; a plausible count (2) is planted so the
      // arithmetic branch is exercised rather than the truncation guard.
      val stream = intArrayOf(op, 0, 2, 0, 0, 0, 0, 0)
      val producer = OpStreamProducer.opWidth(stream, 0)
      val oracle = ComposeSlotShapeOracle.opWidth(stream, 0)
      if (producer == oracle) null else Triple(op, producer, oracle)
    }
    assertEquals(
      "the producer's operand-width table has drifted from the oracle's mirror of the runtime encoding. " +
        "A drift makes `realizeLoopGroups` abort and leave every loop group realized — SILENTLY, since a " +
        "spurious group is exactly the defect this guards against. (opcode, producer, oracle) = $disagreeing",
      emptyList<Triple<Int, Int?, Int?>>(),
      disagreeing,
    )
  }

  @Test fun `the two known variable-width ops size from their own count operand`() {
    // op-4 = `[4, id, argCount, …args]`; op-37 = `[37, id, n, …2n]`. Pinned explicitly because these are the
    // only two entries the table cannot state as a constant, so a copy-paste slip here would be invisible to
    // the opcode-for-opcode comparison above (which plants one count value).
    for (argCount in 0..4) {
      assertEquals(
        "OP_INVOKE_COMPOSABLE with $argCount args",
        3 + argCount,
        OpStreamProducer.opWidth(intArrayOf(4, 0, argCount) + IntArray(argCount), 0),
      )
      assertEquals(
        "OP_INVOKE_COMPOSABLE_MULTI_CONTENT with $argCount content slots",
        3 + 2 * argCount,
        OpStreamProducer.opWidth(intArrayOf(37, 0, argCount) + IntArray(2 * argCount), 0),
      )
    }
    // …and a truncated stream must return null (⇒ the pass aborts) rather than reading past the end.
    assertNull(OpStreamProducer.opWidth(intArrayOf(4, 0), 0))
    assertNull(OpStreamProducer.opWidth(intArrayOf(37, 0), 0))
  }

  /**
   * The sentinel must be a value the key formula cannot mint. `loopGroupKey` nudges a colliding hash off it,
   * so this checks the property that matters, over a range far wider than any real body's loop count.
   */
  @Test fun `no loop ordinal in a plausible range mints the no-group sentinel`() {
    val colliding = (0..100_000).filter { "HotSwanLoop|$it".hashCode() == OpStreamProducer.LOOP_GROUP_NONE }
    assertEquals(
      "a real loop key that equals LOOP_GROUP_NONE would make a REALIZED group read as an unrealized one at " +
        "the runtime; `loopGroupKey` nudges such a key off the sentinel, and these ordinals are where that " +
        "path is exercised: $colliding",
      emptyList<Int>(),
      colliding,
    )
  }
}
