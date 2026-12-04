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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Long arithmetic opcode contract tests.
 *
 * Covers LADD/LSUB/LMUL/LDIV/LREM/LNEG + LCMP. Same corner-case pattern as
 * [OpcodeArithIntTest] but with 64-bit value space (Long.MIN_VALUE overflow,
 * `Long.MIN_VALUE / -1`, etc.) plus LCMP's three-valued return (-1 / 0 / 1).
 *
 * A long lives in two consecutive slots on the operand stack (JVMS 2.6.2). The
 * Frame layout handles this via [com.skydoves.compose.hotswan.interpreter.runtime.Frame.pushLong]
 * / `popLong`. These tests indirectly verify that sp is bumped by 2 (not 1).
 */
class OpcodeArithLongTest {

  // ─── LADD ──────────────────────────────────────────────────────────────────

  @Test
  fun `LADD 2L + 3L = 5L`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(2L)
      lconst(3L)
      ladd()
      lreturn()
    }
    assertEquals(5L, result)
  }

  @Test
  fun `LADD Long_MAX_VALUE + 1 wraps to Long_MIN_VALUE`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(Long.MAX_VALUE)
      lconst(1L)
      ladd()
      lreturn()
    }
    assertEquals(Long.MIN_VALUE, result)
  }

  // ─── LSUB / LMUL / LNEG ────────────────────────────────────────────────────

  @Test
  fun `LSUB 10L - 3L = 7L`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(10L)
      lconst(3L)
      lsub()
      lreturn()
    }
    assertEquals(7L, result)
  }

  @Test
  fun `LMUL 1000000000L times 1000000000L overflows`() {
    // 1e9 * 1e9 = 1e18 which fits in Long (max ~9.2e18). No overflow expected.
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(1_000_000_000L)
      lconst(1_000_000_000L)
      lmul()
      lreturn()
    }
    assertEquals(1_000_000_000_000_000_000L, result)
  }

  @Test
  fun `LMUL overflow wraps`() {
    // 2^32 * 2^32 = 2^64 ≡ 0 (truncates to 64 bits).
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(1L shl 32)
      lconst(1L shl 32)
      lmul()
      lreturn()
    }
    assertEquals(0L, result)
  }

  @Test
  fun `LNEG Long_MIN_VALUE wraps to Long_MIN_VALUE`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "J") {
      lconst(Long.MIN_VALUE)
      lneg()
      lreturn()
    }
    assertEquals(Long.MIN_VALUE, result)
  }

  // ─── LDIV / LREM (incl. by-zero + Long_MIN/-1) ────────────────────────────

  @Test
  fun `LDIV 17L div 5L = 3L`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(17L)
      lconst(5L)
      ldiv()
      lreturn()
    }
    assertEquals(3L, result)
  }

  @Test
  fun `LDIV Long_MIN_VALUE div -1 wraps to Long_MIN_VALUE (no exception)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(Long.MIN_VALUE)
      lconst(-1L)
      ldiv()
      lreturn()
    }
    assertEquals(Long.MIN_VALUE, result)
  }

  @Test
  fun `LDIV by zero throws ArithmeticException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
        lconst(7L)
        lconst(0L)
        ldiv()
        lreturn()
      }
    }.exceptionOrNull()
    assertTrue("expected ArithmeticException, got $ex", ex is ArithmeticException)
  }

  @Test
  fun `LREM 17L rem 5L = 2L`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(17L)
      lconst(5L)
      lrem()
      lreturn()
    }
    assertEquals(2L, result)
  }

  @Test
  fun `LREM Long_MIN_VALUE rem -1 = 0 (no exception)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(Long.MIN_VALUE)
      lconst(-1L)
      lrem()
      lreturn()
    }
    assertEquals(0L, result)
  }

  @Test
  fun `LREM by zero throws ArithmeticException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
        lconst(7L)
        lconst(0L)
        lrem()
        lreturn()
      }
    }.exceptionOrNull()
    assertTrue("expected ArithmeticException, got $ex", ex is ArithmeticException)
  }

  // ─── LCMP: three-valued comparison (-1 / 0 / 1) ────────────────────────────

  @Test
  fun `LCMP a less-than b returns -1`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "I") {
      lconst(3L)
      lconst(5L)
      lcmp()
      ireturn()
    }
    assertEquals(-1, result)
  }

  @Test
  fun `LCMP a == b returns 0`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "I") {
      lconst(5L)
      lconst(5L)
      lcmp()
      ireturn()
    }
    assertEquals(0, result)
  }

  @Test
  fun `LCMP a greater-than b returns 1`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "I") {
      lconst(7L)
      lconst(2L)
      lcmp()
      ireturn()
    }
    assertEquals(1, result)
  }

  @Test
  fun `LCMP Long_MAX_VALUE vs Long_MIN_VALUE returns 1`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "I") {
      lconst(Long.MAX_VALUE)
      lconst(Long.MIN_VALUE)
      lcmp()
      ireturn()
    }
    assertEquals(1, result)
  }

  // ─── LLOAD / LSTORE (2-slot local storage) ─────────────────────────────────

  @Test
  fun `LLOAD reads a long arg from local`() {
    val result = SyntheticBytecode.runMethod(
      maxStack = 2,
      maxLocals = 2,
      returnDesc = "J",
      paramDescs = listOf("J"),
      args = arrayOf(42L),
    ) {
      lload(0)
      lreturn()
    }
    assertEquals(42L, result)
  }

  @Test
  fun `LSTORE writes then LLOAD reads back`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 2, returnDesc = "J") {
      lconst(0x123456789ABCDEFL)
      lstore(0)
      lload(0)
      lreturn()
    }
    assertEquals(0x123456789ABCDEFL, result)
  }
}
