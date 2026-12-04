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
 * Double arithmetic + DCMPL/DCMPG opcode tests.
 *
 * Same IEEE 754 corner cases as [OpcodeArithFloatTest] but in the 64-bit value
 * space + 2-slot operand stack handling (DADD pops 4 slots, pushes 2).
 */
class OpcodeArithDoubleTest {

  @Test fun `DADD 1_5 + 2_5 = 4`() {
    assertEquals(
      4.0,
      SyntheticBytecode.runMethod(4, 0, "D") {
        dconst(1.5)
        dconst(2.5)
        dadd()
        dreturn()
      },
    )
  }

  @Test fun `DADD NaN`() {
    val result = SyntheticBytecode.runMethod(4, 0, "D") {
      ldc(Double.NaN)
      dconst(1.0)
      dadd()
      dreturn()
    } as Double
    assertTrue(result.isNaN())
  }

  @Test fun `DADD +Inf - Inf = NaN`() {
    val result = SyntheticBytecode.runMethod(4, 0, "D") {
      ldc(Double.POSITIVE_INFINITY)
      ldc(Double.NEGATIVE_INFINITY)
      dadd()
      dreturn()
    } as Double
    assertTrue(result.isNaN())
  }

  @Test fun `DSUB`() {
    assertEquals(
      2.0,
      SyntheticBytecode.runMethod(4, 0, "D") {
        dconst(5.0)
        dconst(3.0)
        dsub()
        dreturn()
      },
    )
  }

  @Test fun `DMUL`() {
    assertEquals(
      6.0,
      SyntheticBytecode.runMethod(4, 0, "D") {
        dconst(2.0)
        dconst(3.0)
        dmul()
        dreturn()
      },
    )
  }

  @Test fun `DDIV by 0 yields +Inf`() {
    val result = SyntheticBytecode.runMethod(4, 0, "D") {
      dconst(1.0)
      dconst(0.0)
      ddiv()
      dreturn()
    }
    assertEquals(Double.POSITIVE_INFINITY, result)
  }

  @Test fun `DDIV 0 by 0 = NaN`() {
    val result = SyntheticBytecode.runMethod(4, 0, "D") {
      dconst(0.0)
      dconst(0.0)
      ddiv()
      dreturn()
    } as Double
    assertTrue(result.isNaN())
  }

  @Test fun `DREM 7_5 rem 2 = 1_5`() {
    assertEquals(
      1.5,
      SyntheticBytecode.runMethod(4, 0, "D") {
        ldc(7.5)
        ldc(2.0)
        drem()
        dreturn()
      },
    )
  }

  @Test fun `DNEG`() {
    assertEquals(
      -Math.PI,
      SyntheticBytecode.runMethod(2, 0, "D") {
        ldc(Math.PI)
        dneg()
        dreturn()
      },
    )
  }

  // ─── DCMPL: NaN means "less than" ──────────────────────────────────────────

  @Test fun `DCMPL less-than returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(4, 0, "I") {
        dconst(1.0)
        dconst(2.0)
        dcmpl()
        ireturn()
      },
    )
  }

  @Test fun `DCMPL equal returns 0`() {
    assertEquals(
      0,
      SyntheticBytecode.runMethod(4, 0, "I") {
        ldc(3.14)
        ldc(3.14)
        dcmpl()
        ireturn()
      },
    )
  }

  @Test fun `DCMPL NaN returns -1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(4, 0, "I") {
        ldc(Double.NaN)
        dconst(1.0)
        dcmpl()
        ireturn()
      },
    )
  }

  // ─── DCMPG: NaN means "greater than" ───────────────────────────────────────

  @Test fun `DCMPG returns 1 for greater-than`() {
    assertEquals(
      1,
      SyntheticBytecode.runMethod(4, 0, "I") {
        dconst(2.0)
        dconst(1.0)
        dcmpg()
        ireturn()
      },
    )
  }

  @Test fun `DCMPG NaN returns 1`() {
    assertEquals(
      1,
      SyntheticBytecode.runMethod(4, 0, "I") {
        ldc(Double.NaN)
        dconst(1.0)
        dcmpg()
        ireturn()
      },
    )
  }

  @Test fun `DLOAD reads a double arg from local`() {
    val result = SyntheticBytecode.runMethod(
      maxStack = 2,
      maxLocals = 2,
      returnDesc = "D",
      paramDescs = listOf("D"),
      args = arrayOf(Math.PI),
    ) {
      dload(0)
      dreturn()
    }
    assertEquals(Math.PI, result)
  }
}
