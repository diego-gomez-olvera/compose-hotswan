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
import org.objectweb.asm.Opcodes

/**
 * Array opcode tests.
 *
 * Covers NEWARRAY (primitive arrays), IALOAD-family + IASTORE-family for each
 * primitive + reference, ARRAYLENGTH. Verifies JVMS exception semantics:
 *   - Negative size at NEWARRAY then NegativeArraySizeException
 *   - Null array at IALOAD or IASTORE or ARRAYLENGTH then NullPointerException
 *   - Out-of-range index then ArrayIndexOutOfBoundsException
 */
class OpcodeArrayTest {

  // ─── NEWARRAY + IASTORE / IALOAD + ARRAYLENGTH ────────────────────────────

  @Test fun `NEWARRAY int of size 3, store then load`() {
    val result = SyntheticBytecode.runMethod(4, 1, "I") {
      iconst(3)
      newarray(Opcodes.T_INT)
      astore(0)
      aload(0)
      iconst(0)
      iconst(10)
      iastore()
      aload(0)
      iconst(1)
      iconst(20)
      iastore()
      aload(0)
      iconst(2)
      iconst(30)
      iastore()
      aload(0)
      iconst(1)
      iaload()
      ireturn()
    }
    assertEquals(20, result)
  }

  @Test fun `ARRAYLENGTH returns size`() {
    val result = SyntheticBytecode.runMethod(2, 0, "I") {
      iconst(7)
      newarray(Opcodes.T_INT)
      arraylength()
      ireturn()
    }
    assertEquals(7, result)
  }

  @Test fun `NEWARRAY with negative size throws NegativeArraySizeException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(1, 0, "Ljava/lang/Object;") {
        iconst(-1)
        newarray(Opcodes.T_INT)
        areturn()
      }
    }.exceptionOrNull()
    assertTrue("expected NegativeArraySizeException, got $ex", ex is NegativeArraySizeException)
  }

  @Test fun `IALOAD null array throws NullPointerException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(2, 0, "I") {
        aconst_null()
        iconst(0)
        iaload()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue("expected NPE, got $ex", ex is NullPointerException)
  }

  @Test fun `IALOAD out-of-range index throws AIOOBE`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(2, 0, "I") {
        iconst(3)
        newarray(Opcodes.T_INT)
        iconst(10)
        iaload()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue("expected AIOOBE, got $ex", ex is ArrayIndexOutOfBoundsException)
  }

  @Test fun `IASTORE out-of-range index throws AIOOBE`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(3, 0, "Ljava/lang/Object;") {
        iconst(3)
        newarray(Opcodes.T_INT)
        iconst(10)
        iconst(99)
        iastore()
        areturn() // unreached
      }
    }.exceptionOrNull()
    assertTrue("expected AIOOBE, got $ex", ex is ArrayIndexOutOfBoundsException)
  }

  // ─── Long array (2-slot value handling) ────────────────────────────────────

  @Test fun `LASTORE then LALOAD round-trip preserves value`() {
    val result = SyntheticBytecode.runMethod(5, 1, "J") {
      iconst(2)
      newarray(Opcodes.T_LONG)
      astore(0)
      aload(0)
      iconst(0)
      lconst(1L)
      lastore()
      aload(0)
      iconst(1)
      ldc(0x123456789ABCL)
      lastore()
      aload(0)
      iconst(1)
      laload()
      lreturn()
    }
    assertEquals(0x123456789ABCL, result)
  }

  // ─── Float array ───────────────────────────────────────────────────────────

  @Test fun `FASTORE then FALOAD round-trip preserves value`() {
    val result = SyntheticBytecode.runMethod(4, 1, "F") {
      iconst(2)
      newarray(Opcodes.T_FLOAT)
      astore(0)
      aload(0)
      iconst(0)
      ldc(3.14f)
      fastore()
      aload(0)
      iconst(0)
      faload()
      freturn()
    }
    assertEquals(3.14f, result)
  }

  // ─── Double array (2-slot) ─────────────────────────────────────────────────

  @Test fun `DASTORE then DALOAD round-trip preserves value`() {
    val result = SyntheticBytecode.runMethod(5, 1, "D") {
      iconst(2)
      newarray(Opcodes.T_DOUBLE)
      astore(0)
      aload(0)
      iconst(0)
      ldc(Math.PI)
      dastore()
      aload(0)
      iconst(0)
      daload()
      dreturn()
    }
    assertEquals(Math.PI, result)
  }

  // ─── Byte / Char / Short arrays (narrow stores) ───────────────────────────

  @Test fun `BASTORE narrows int to byte`() {
    val result = SyntheticBytecode.runMethod(4, 1, "I") {
      iconst(4)
      newarray(Opcodes.T_BYTE)
      astore(0)
      aload(0)
      iconst(0)
      iconst(300)
      bastore() // 300 narrows to 44 (signed byte: 300 & 0xFF = 44)
      aload(0)
      iconst(0)
      baload()
      ireturn()
    }
    // byte: 300 & 0xFF = 44 (since byte is signed, this stays 44)
    assertEquals(44, result)
  }

  @Test fun `CASTORE then CALOAD`() {
    val result = SyntheticBytecode.runMethod(4, 1, "I") {
      iconst(2)
      newarray(Opcodes.T_CHAR)
      astore(0)
      aload(0)
      iconst(0)
      iconst('Z'.code)
      castore()
      aload(0)
      iconst(0)
      caload()
      ireturn()
    }
    assertEquals('Z'.code, result)
  }

  @Test fun `ARRAYLENGTH on null throws NullPointerException`() {
    val ex = runCatching {
      SyntheticBytecode.runMethod(1, 0, "I") {
        aconst_null()
        arraylength()
        ireturn()
      }
    }.exceptionOrNull()
    assertTrue("expected NPE, got $ex", ex is NullPointerException)
  }
}
