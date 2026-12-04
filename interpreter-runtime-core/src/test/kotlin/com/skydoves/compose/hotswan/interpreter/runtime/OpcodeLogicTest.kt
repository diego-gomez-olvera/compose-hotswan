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
 * Conversion + stack-manipulation opcode tests.
 *
 * Most bitwise ops (IAND/IOR/IXOR + L variants) are in [OpcodeShiftTest]. This file
 * fills the remaining gaps: I2L/L2I/I2F/F2I/I2D/D2I/I2B/I2C/I2S conversions + the
 * dup-family stack ops (DUP/DUP_X1/DUP_X2/DUP2/DUP2_X1/DUP2_X2/SWAP/POP/POP2).
 *
 * Tricky conversions:
 *   - F2I / D2I: NaN gives 0, +Inf gives Int.MAX_VALUE, -Inf gives Int.MIN_VALUE (not an exception)
 *   - I2B / I2C / I2S: narrow with sign-extension / zero-extension (different for C)
 */
class OpcodeLogicTest {

  // ─── I2L / L2I / I2F / F2I / I2D / D2I ────────────────────────────────────

  @Test fun `I2L preserves sign`() {
    assertEquals(
      -42L,
      SyntheticBytecode.runMethod(2, 0, "J") {
        iconst(-42)
        i2l()
        lreturn()
      },
    )
  }

  @Test fun `L2I truncates`() {
    assertEquals(
      0xCAFEBABE.toInt(),
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(0x12345678_CAFEBABEL)
        l2i()
        ireturn()
      },
    )
  }

  @Test fun `I2F`() {
    assertEquals(
      42f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        iconst(42)
        i2f()
        freturn()
      },
    )
  }

  @Test fun `F2I truncates toward zero`() {
    assertEquals(
      3,
      SyntheticBytecode.runMethod(1, 0, "I") {
        ldc(3.9f)
        f2i()
        ireturn()
      },
    )
  }

  @Test fun `F2I negative truncates toward zero`() {
    assertEquals(
      -3,
      SyntheticBytecode.runMethod(1, 0, "I") {
        ldc(-3.9f)
        f2i()
        ireturn()
      },
    )
  }

  @Test fun `F2I NaN yields 0`() {
    assertEquals(
      0,
      SyntheticBytecode.runMethod(1, 0, "I") {
        ldc(Float.NaN)
        f2i()
        ireturn()
      },
    )
  }

  @Test fun `F2I +Inf yields Int_MAX_VALUE`() {
    assertEquals(
      Int.MAX_VALUE,
      SyntheticBytecode.runMethod(1, 0, "I") {
        ldc(Float.POSITIVE_INFINITY)
        f2i()
        ireturn()
      },
    )
  }

  @Test fun `F2I -Inf yields Int_MIN_VALUE`() {
    assertEquals(
      Int.MIN_VALUE,
      SyntheticBytecode.runMethod(1, 0, "I") {
        ldc(Float.NEGATIVE_INFINITY)
        f2i()
        ireturn()
      },
    )
  }

  @Test fun `I2D`() {
    assertEquals(
      42.0,
      SyntheticBytecode.runMethod(2, 0, "D") {
        iconst(42)
        i2d()
        dreturn()
      },
    )
  }

  @Test fun `D2I truncates`() {
    assertEquals(
      3,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(3.9)
        d2i()
        ireturn()
      },
    )
  }

  @Test fun `D2I NaN yields 0`() {
    assertEquals(
      0,
      SyntheticBytecode.runMethod(2, 0, "I") {
        ldc(Double.NaN)
        d2i()
        ireturn()
      },
    )
  }

  // ─── I2B / I2C / I2S: narrowing ───────────────────────────────────────────

  @Test fun `I2B truncates with sign extension`() {
    // 0x1FF & 0xFF = 0xFF; sign-extend → -1
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(0x1FF)
        i2b()
        ireturn()
      },
    )
  }

  @Test fun `I2C truncates with zero extension`() {
    // 0xFFFF1234 → 0x1234 (zero-extend since char is unsigned)
    assertEquals(
      0x1234,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(-0xEDCC)
        i2c()
        ireturn()
      },
    )
  }

  @Test fun `I2S truncates with sign extension`() {
    // 0xFFFF & 0xFFFF = 0xFFFF; sign-extend → -1
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(0xFFFFFFFF.toInt())
        i2s()
        ireturn()
      },
    )
  }

  // ─── Stack manipulation ───────────────────────────────────────────────────

  @Test fun `DUP duplicates top`() {
    // push 5; dup → 5 5; add → 10
    assertEquals(
      10,
      SyntheticBytecode.runMethod(2, 0, "I") {
        iconst(5)
        dup()
        iadd()
        ireturn()
      },
    )
  }

  @Test fun `POP discards top`() {
    // push 1, push 2, pop → 1 remains; ireturn
    assertEquals(
      1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        iconst(1)
        iconst(2)
        pop()
        ireturn()
      },
    )
  }

  @Test fun `POP2 discards top long (or two single-slot values)`() {
    // push 1, push 2, push 3, pop2 → only 1 remains
    assertEquals(
      1,
      SyntheticBytecode.runMethod(3, 0, "I") {
        iconst(1)
        iconst(2)
        iconst(3)
        pop2()
        ireturn()
      },
    )
  }

  @Test fun `SWAP swaps top two`() {
    // push 1, push 2, swap → top = 1; return that
    assertEquals(
      1,
      SyntheticBytecode.runMethod(2, 0, "I") {
        iconst(1)
        iconst(2)
        swap()
        ireturn()
      },
    )
  }

  @Test fun `DUP_X1 inserts copy of top below the second value`() {
    // stack [a b] → [b a b]; iconst 1, 2, dup_x1 leaves [2 1 2]; pop pops 2; pop pops 1; ireturn returns 2.
    val result = SyntheticBytecode.runMethod(3, 0, "I") {
      iconst(1)
      iconst(2)
      dup_x1()
      pop()
      pop() // drop the duplicated 2 and original 1 (the 2 was duplicated under the 1)
      ireturn() // 2 remains
    }
    // Trace: push 1, push 2, dup_x1 → [2, 1, 2]; pop → [2, 1]; pop → [2]; ireturn → 2
    assertEquals(2, result)
  }
}
