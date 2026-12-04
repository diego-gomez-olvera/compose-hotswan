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
 * Int arithmetic opcode contract tests.
 *
 * Covers IADD / ISUB / IMUL / IDIV / IREM / INEG with corner cases that the JVM spec
 * pins explicitly:
 *   - Two-complement wraparound on overflow (IADD/ISUB/IMUL)
 *   - `Int.MIN_VALUE / -1` overflow (must wrap to Int.MIN_VALUE, not throw)
 *   - `Int.MIN_VALUE % -1` (must yield 0, not throw)
 *   - Divide-by-zero (IDIV/IREM must throw `ArithmeticException("/ by zero")`)
 *   - `-Int.MIN_VALUE` (INEG must wrap to Int.MIN_VALUE)
 *
 * Each test is a tiny synthetic method: push operands → op → IRETURN, then
 * compare the boxed Int return against a Kotlin-computed expected. Kotlin's
 * `Int.plus`/`minus`/`times`/`div`/`rem`/`unaryMinus` already implement JVMS-
 * compliant int arithmetic, so the assertion side is its own oracle.
 */
class OpcodeArithIntTest {

  // ─── IADD ──────────────────────────────────────────────────────────────────

  @Test
  fun `IADD 2 + 3 = 5`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(2)
      iconst(3)
      iadd()
      ireturn()
    }
    assertEquals(5, result)
  }

  @Test
  fun `IADD Int_MAX_VALUE + 1 wraps to Int_MIN_VALUE`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MAX_VALUE)
      iconst(1)
      iadd()
      ireturn()
    }
    assertEquals(Int.MIN_VALUE, result)
  }

  @Test
  fun `IADD negative + positive = 0`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-5)
      iconst(5)
      iadd()
      ireturn()
    }
    assertEquals(0, result)
  }

  // ─── ISUB ──────────────────────────────────────────────────────────────────

  @Test
  fun `ISUB 5 - 3 = 2`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(5)
      iconst(3)
      isub()
      ireturn()
    }
    assertEquals(2, result)
  }

  @Test
  fun `ISUB Int_MIN_VALUE - 1 wraps to Int_MAX_VALUE`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      iconst(1)
      isub()
      ireturn()
    }
    assertEquals(Int.MAX_VALUE, result)
  }

  // ─── IMUL ──────────────────────────────────────────────────────────────────

  @Test
  fun `IMUL 7 times 6 = 42`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(7)
      iconst(6)
      imul()
      ireturn()
    }
    assertEquals(42, result)
  }

  @Test
  fun `IMUL overflow wraps (two-complement)`() {
    // 65536 * 65536 = 2^32 which truncates to 0 in 32-bit int.
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(65536)
      iconst(65536)
      imul()
      ireturn()
    }
    assertEquals(0, result)
  }

  @Test
  fun `IMUL Int_MIN_VALUE times -1 wraps to Int_MIN_VALUE`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      iconst(-1)
      imul()
      ireturn()
    }
    assertEquals(Int.MIN_VALUE, result)
  }

  // ─── IDIV ──────────────────────────────────────────────────────────────────

  @Test
  fun `IDIV 17 div 5 = 3 (truncate toward zero)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(17)
      iconst(5)
      idiv()
      ireturn()
    }
    assertEquals(3, result)
  }

  @Test
  fun `IDIV negative dividend truncates toward zero`() {
    // -17 / 5 = -3 (not -4: Java truncates toward zero, not floor).
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-17)
      iconst(5)
      idiv()
      ireturn()
    }
    assertEquals(-3, result)
  }

  @Test
  fun `IDIV Int_MIN_VALUE div -1 wraps to Int_MIN_VALUE (no exception)`() {
    // JVMS: this specific overflow case wraps; it does not throw ArithmeticException.
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      iconst(-1)
      idiv()
      ireturn()
    }
    assertEquals(Int.MIN_VALUE, result)
  }

  @Test
  fun `IDIV by zero throws ArithmeticException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
        iconst(7)
        iconst(0)
        idiv()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue(
      "expected ArithmeticException, got $ex",
      ex is ArithmeticException,
    )
  }

  // ─── IREM ──────────────────────────────────────────────────────────────────

  @Test
  fun `IREM 17 rem 5 = 2`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(17)
      iconst(5)
      irem()
      ireturn()
    }
    assertEquals(2, result)
  }

  @Test
  fun `IREM negative dividend keeps dividend's sign`() {
    // -17 % 5 = -2 (sign of dividend, per JVMS 6.5 irem)
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-17)
      iconst(5)
      irem()
      ireturn()
    }
    assertEquals(-2, result)
  }

  @Test
  fun `IREM Int_MIN_VALUE rem -1 = 0 (no exception)`() {
    // JVMS: this specific case yields 0; it does not throw.
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      iconst(-1)
      irem()
      ireturn()
    }
    assertEquals(0, result)
  }

  @Test
  fun `IREM by zero throws ArithmeticException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
        iconst(7)
        iconst(0)
        irem()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue(
      "expected ArithmeticException, got $ex",
      ex is ArithmeticException,
    )
  }

  // ─── INEG ──────────────────────────────────────────────────────────────────

  @Test
  fun `INEG 5 = -5`() {
    val result = SyntheticBytecode.runMethod(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      iconst(5)
      ineg()
      ireturn()
    }
    assertEquals(-5, result)
  }

  @Test
  fun `INEG Int_MIN_VALUE wraps to Int_MIN_VALUE`() {
    // -Int.MIN_VALUE overflows since +2^31 isn't representable. Wraps back.
    val result = SyntheticBytecode.runMethod(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      ineg()
      ireturn()
    }
    assertEquals(Int.MIN_VALUE, result)
  }

  // ─── IINC ──────────────────────────────────────────────────────────────────

  @Test
  fun `IINC increments local var by delta`() {
    // local 0 starts as the arg (10); IINC 0, 5 → local 0 = 15; ILOAD 0; IRETURN.
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("I"),
      args = arrayOf(10),
    ) {
      iinc(0, 5)
      iload(0)
      ireturn()
    }
    assertEquals(15, result)
  }

  @Test
  fun `IINC with negative delta decrements`() {
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("I"),
      args = arrayOf(10),
    ) {
      iinc(0, -3)
      iload(0)
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test
  fun `IINC wraps on overflow`() {
    val result = SyntheticBytecode.runMethod(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("I"),
      args = arrayOf(Int.MAX_VALUE),
    ) {
      iinc(0, 1)
      iload(0)
      ireturn()
    }
    assertEquals(Int.MIN_VALUE, result)
  }

  // ─── Composite: a + b * c (associativity sanity) ──────────────────────────

  @Test
  fun `composite 2 + 3 times 4 = 14 (multiply binds tighter via order)`() {
    // Bytecode pushes 2, then (3,4,IMUL → 12), then IADD → 14.
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "I") {
      iconst(2)
      iconst(3)
      iconst(4)
      imul()
      iadd()
      ireturn()
    }
    assertEquals(14, result)
  }
}
