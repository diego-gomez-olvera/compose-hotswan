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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Branch and switch opcode tests.
 *
 * Covers GOTO, IFEQ/.../IFGE, IF_ICMP*, IF_ACMP*, IFNULL/IFNONNULL, TABLESWITCH,
 * LOOKUPSWITCH. Each builds a tiny diamond that returns different ints from
 * each branch so the assertion pins which path executed.
 */
class OpcodeBranchTest {

  @Test fun `GOTO skips the next instruction`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val end = label()
      iconst(7)
      goto(end)
      iconst(99) // skipped
      mark(end)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFEQ taken when top is 0`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(0)
      ifeq(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFEQ not taken when top is non-zero`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(1)
      ifeq(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(99, result)
  }

  @Test fun `IFNE taken when top is non-zero`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(1)
      ifne(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFLT taken when negative`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(-5)
      iflt(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFLE taken when zero or negative`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(0)
      ifle(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFGE taken when zero or positive`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      iconst(0)
      ifge(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  // ─── IF_ICMP* ──────────────────────────────────────────────────────────────

  @Test fun `IF_ICMPEQ taken when equal`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      val taken = label()
      iconst(5)
      iconst(5)
      if_icmpeq(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IF_ICMPLT taken when a less-than b`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      val taken = label()
      iconst(3)
      iconst(5)
      if_icmplt(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IF_ICMPGT not taken when a less-than b`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      val taken = label()
      iconst(3)
      iconst(5)
      if_icmpgt(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(99, result)
  }

  @Test fun `IF_ICMPLT with negatives`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      val taken = label()
      iconst(-10)
      iconst(-5)
      if_icmplt(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  // ─── IFNULL / IFNONNULL ────────────────────────────────────────────────────

  @Test fun `IFNULL taken when null`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      aconst_null()
      ifnull(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `IFNULL not taken when non-null`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      ldc("not-null")
      ifnull(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(99, result)
  }

  @Test fun `IFNONNULL taken when non-null`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val taken = label()
      ldc("not-null")
      ifnonnull(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  // ─── IF_ACMP* ──────────────────────────────────────────────────────────────

  @Test fun `IF_ACMPEQ taken on same null reference`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      val taken = label()
      aconst_null()
      aconst_null()
      if_acmpeq(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    assertEquals(7, result)
  }

  // ─── TABLESWITCH ───────────────────────────────────────────────────────────

  @Test fun `TABLESWITCH key=1 takes label 1`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val l0 = label()
      val l1 = label()
      val l2 = label()
      val def = label()
      iconst(1)
      tableswitch(0, 2, def, l0, l1, l2)
      mark(l0)
      iconst(10)
      ireturn()
      mark(l1)
      iconst(11)
      ireturn()
      mark(l2)
      iconst(12)
      ireturn()
      mark(def)
      iconst(99)
      ireturn()
    }
    assertEquals(11, result)
  }

  @Test fun `TABLESWITCH out-of-range takes default`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val l0 = label()
      val l1 = label()
      val def = label()
      iconst(5)
      tableswitch(0, 1, def, l0, l1)
      mark(l0)
      iconst(10)
      ireturn()
      mark(l1)
      iconst(11)
      ireturn()
      mark(def)
      iconst(99)
      ireturn()
    }
    assertEquals(99, result)
  }

  // ─── LOOKUPSWITCH ──────────────────────────────────────────────────────────

  @Test fun `LOOKUPSWITCH finds matching key`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val l1 = label()
      val l2 = label()
      val def = label()
      iconst(100)
      lookupswitch(def, intArrayOf(10, 100), arrayOf(l1, l2))
      mark(l1)
      iconst(50)
      ireturn()
      mark(l2)
      iconst(51)
      ireturn()
      mark(def)
      iconst(99)
      ireturn()
    }
    assertEquals(51, result)
  }

  @Test fun `LOOKUPSWITCH unmatched key takes default`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      val l1 = label()
      val def = label()
      iconst(7)
      lookupswitch(def, intArrayOf(10, 100), arrayOf(l1, l1))
      mark(l1)
      iconst(50)
      ireturn()
      mark(def)
      iconst(99)
      ireturn()
    }
    assertEquals(99, result)
  }

  // ─── Loop: classic for-loop bytecode pattern ──────────────────────────────

  @Test fun `for-loop sums 0_through_9 = 45`() {
    val result = SyntheticBytecode.runMethod(2, 2, "I") {
      val loopHead = label()
      val loopExit = label()
      // local 0 = sum, local 1 = i
      iconst(0)
      istore(0)
      iconst(0)
      istore(1)
      mark(loopHead)
      iload(1)
      iconst(10)
      if_icmpge(loopExit)
      iload(0)
      iload(1)
      iadd()
      istore(0)
      iinc(1, 1)
      goto(loopHead)
      mark(loopExit)
      iload(0)
      ireturn()
    }
    assertEquals(45, result)
  }
}
