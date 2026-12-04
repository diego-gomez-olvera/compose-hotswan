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
 * Float arithmetic + FCMPL/FCMPG opcode tests.
 *
 * IEEE 754 corner cases: NaN, +Inf, -Inf, +0.0 vs -0.0, divide-by-zero (yields
 * Inf, not an exception). The tricky bit is FCMPL vs FCMPG: both compare two
 * floats and push int -1 / 0 / 1, but they differ only when at least one
 * operand is NaN:
 *   - FCMPL pushes -1 when NaN is involved (NaN comparisons read as "less than")
 *   - FCMPG pushes +1 when NaN is involved (NaN comparisons read as "greater than")
 * This lets the kotlinc-emitted IF-branch logic select the correct flavor for
 * `<` vs `>` style comparisons against NaN (consistency with `Float.compareTo`).
 */
class OpcodeArithFloatTest {

  @Test fun `FADD 1_5f + 2_5f = 4f`() {
    assertEquals(
      4f,
      SyntheticBytecode.runMethod(2, 0, "F") {
        fconst(1.5f)
        fconst(2.5f)
        fadd()
        freturn()
      },
    )
  }

  @Test fun `FADD NaN + anything = NaN`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      ldc(Float.NaN)
      fconst(1f)
      fadd()
      freturn()
    } as Float
    assertTrue("expected NaN, got $result", result.isNaN())
  }

  @Test fun `FADD +Inf + 1 = +Inf`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      ldc(Float.POSITIVE_INFINITY)
      fconst(1f)
      fadd()
      freturn()
    }
    assertEquals(Float.POSITIVE_INFINITY, result)
  }

  @Test fun `FADD +Inf + -Inf = NaN`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      ldc(Float.POSITIVE_INFINITY)
      ldc(Float.NEGATIVE_INFINITY)
      fadd()
      freturn()
    } as Float
    assertTrue(result.isNaN())
  }

  @Test fun `FSUB`() {
    assertEquals(
      2f,
      SyntheticBytecode.runMethod(2, 0, "F") {
        fconst(5f)
        fconst(3f)
        fsub()
        freturn()
      },
    )
  }

  @Test fun `FMUL`() {
    assertEquals(
      6f,
      SyntheticBytecode.runMethod(2, 0, "F") {
        fconst(2f)
        fconst(3f)
        fmul()
        freturn()
      },
    )
  }

  @Test fun `FDIV by 0 yields +Inf (NOT exception)`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      fconst(1f)
      fconst(0f)
      fdiv()
      freturn()
    }
    assertEquals(Float.POSITIVE_INFINITY, result)
  }

  @Test fun `FDIV negative by 0 yields -Inf`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      ldc(-1f)
      fconst(0f)
      fdiv()
      freturn()
    }
    assertEquals(Float.NEGATIVE_INFINITY, result)
  }

  @Test fun `FDIV 0 by 0 yields NaN`() {
    val result = SyntheticBytecode.runMethod(2, 0, "F") {
      fconst(0f)
      fconst(0f)
      fdiv()
      freturn()
    } as Float
    assertTrue(result.isNaN())
  }

  @Test fun `FREM 7_5 rem 2 = 1_5`() {
    assertEquals(
      1.5f,
      SyntheticBytecode.runMethod(2, 0, "F") {
        fconst(7.5f)
        fconst(2f)
        frem()
        freturn()
      },
    )
  }

  @Test fun `FNEG positive`() {
    assertEquals(
      -5f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        fconst(5f)
        fneg()
        freturn()
      },
    )
  }

  @Test fun `FNEG negative-zero round-trip`() {
    // -0.0f and 0.0f compare == but have different rawBits. FNEG of 0.0 should yield -0.0.
    // JUnit's `assertEquals(Float, Float)` is strict (`0f vs -0f` fails), so check rawBits.
    val result = SyntheticBytecode.runMethod(1, 0, "F") {
      fconst(0f)
      fneg()
      freturn()
    } as Float
    assertTrue("FNEG(0f) should preserve numeric zero, got $result", result == 0f)
    assertEquals(Int.MIN_VALUE, result.toRawBits()) // sign bit is set
  }

  // ─── FCMPL: NaN means "less than" ──────────────────────────────────────────

  @Test fun `FCMPL 3 vs 5 returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        fconst(3f)
        fconst(5f)
        fcmpl()
        ireturn()
      },
    )
  }

  @Test fun `FCMPL 5 vs 3 returns 1`() {
    assertEquals(
      1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        fconst(5f)
        fconst(3f)
        fcmpl()
        ireturn()
      },
    )
  }

  @Test fun `FCMPL equal returns 0`() {
    assertEquals(
      0,
      SyntheticBytecode.runMethod(2, 0, "I") {
        fconst(3f)
        fconst(3f)
        fcmpl()
        ireturn()
      },
    )
  }

  @Test fun `FCMPL NaN involved returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(Float.NaN)
        fconst(3f)
        fcmpl()
        ireturn()
      },
    )
  }

  @Test fun `FCMPL both NaN returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(Float.NaN)
        ldc(Float.NaN)
        fcmpl()
        ireturn()
      },
    )
  }

  // ─── FCMPG: NaN means "greater than" ───────────────────────────────────────

  @Test fun `FCMPG 3 vs 5 returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        fconst(3f)
        fconst(5f)
        fcmpg()
        ireturn()
      },
    )
  }

  @Test fun `FCMPG NaN involved returns 1`() {
    assertEquals(
      1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(Float.NaN)
        fconst(3f)
        fcmpg()
        ireturn()
      },
    )
  }

  @Test fun `FCMPG both NaN returns 1`() {
    assertEquals(
      1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(Float.NaN)
        ldc(Float.NaN)
        fcmpg()
        ireturn()
      },
    )
  }
}
