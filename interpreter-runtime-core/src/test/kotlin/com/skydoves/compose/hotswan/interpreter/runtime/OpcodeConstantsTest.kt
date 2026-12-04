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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Constant-push opcode tests.
 *
 * Covers ICONST_M1..5, BIPUSH, SIPUSH, LCONST_0/1, FCONST_0/1/2, DCONST_0/1,
 * LDC int/long/float/double/string, and ACONST_NULL. The [SyntheticBytecode.Bb.iconst]
 * builder auto-selects the narrowest encoding (ICONST_* < BIPUSH < SIPUSH < LDC), so
 * these tests indirectly cover every encoding path.
 */
class OpcodeConstantsTest {

  @Test fun `ICONST_M1`() {
    assertEquals(
      -1,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(-1)
        ireturn()
      },
    )
  }

  @Test fun `ICONST_0`() {
    assertEquals(
      0,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(0)
        ireturn()
      },
    )
  }

  @Test fun `ICONST_5`() {
    assertEquals(
      5,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(5)
        ireturn()
      },
    )
  }

  @Test fun `BIPUSH 100`() {
    assertEquals(
      100,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(100)
        ireturn()
      },
    )
  }

  @Test fun `BIPUSH -128 (min byte)`() {
    assertEquals(
      -128,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(-128)
        ireturn()
      },
    )
  }

  @Test fun `SIPUSH 1000`() {
    assertEquals(
      1000,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(1000)
        ireturn()
      },
    )
  }

  @Test fun `SIPUSH Short_MIN_VALUE`() {
    assertEquals(
      Short.MIN_VALUE.toInt(),
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(Short.MIN_VALUE.toInt())
        ireturn()
      },
    )
  }

  @Test fun `LDC int over SIPUSH range`() {
    assertEquals(
      100_000,
      SyntheticBytecode.runMethod(1, 0, "I") {
        iconst(100_000)
        ireturn()
      },
    )
  }

  @Test fun `LCONST_0`() {
    assertEquals(
      0L,
      SyntheticBytecode.runMethod(2, 0, "J") {
        lconst(0L)
        lreturn()
      },
    )
  }

  @Test fun `LCONST_1`() {
    assertEquals(
      1L,
      SyntheticBytecode.runMethod(2, 0, "J") {
        lconst(1L)
        lreturn()
      },
    )
  }

  @Test fun `LDC long`() {
    assertEquals(
      Long.MAX_VALUE,
      SyntheticBytecode.runMethod(2, 0, "J") {
        lconst(Long.MAX_VALUE)
        lreturn()
      },
    )
  }

  @Test fun `FCONST_0`() {
    assertEquals(
      0f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        fconst(0f)
        freturn()
      },
    )
  }

  @Test fun `FCONST_1`() {
    assertEquals(
      1f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        fconst(1f)
        freturn()
      },
    )
  }

  @Test fun `FCONST_2`() {
    assertEquals(
      2f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        fconst(2f)
        freturn()
      },
    )
  }

  @Test fun `LDC float`() {
    assertEquals(
      3.14f,
      SyntheticBytecode.runMethod(1, 0, "F") {
        fconst(3.14f)
        freturn()
      },
    )
  }

  @Test fun `DCONST_0`() {
    assertEquals(
      0.0,
      SyntheticBytecode.runMethod(2, 0, "D") {
        dconst(0.0)
        dreturn()
      },
    )
  }

  @Test fun `DCONST_1`() {
    assertEquals(
      1.0,
      SyntheticBytecode.runMethod(2, 0, "D") {
        dconst(1.0)
        dreturn()
      },
    )
  }

  @Test fun `LDC double`() {
    assertEquals(
      Math.PI,
      SyntheticBytecode.runMethod(2, 0, "D") {
        dconst(Math.PI)
        dreturn()
      },
    )
  }

  @Test fun `LDC string`() {
    assertEquals(
      "hello",
      SyntheticBytecode.runMethod(1, 0, "Ljava/lang/String;") {
        ldc("hello")
        areturn()
      },
    )
  }

  @Test fun `ACONST_NULL`() {
    assertNull(
      SyntheticBytecode.runMethod(1, 0, "Ljava/lang/Object;") {
        aconst_null()
        areturn()
      },
    )
  }
}
