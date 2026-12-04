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
 * Return-family opcode tests.
 *
 * Covers RETURN / IRETURN / LRETURN / FRETURN / DRETURN / ARETURN. Specifically
 * verifies the boolean/byte/short/char to int coercion at IRETURN: the JVM
 * always returns Int at the bytecode level, but the interpreter looks up the
 * method's declared return descriptor to coerce back to Boolean/Byte/Short/Char
 * (`coerceReturnToDescriptor` in StackInterpreter).
 *
 * Without that coercion the dispatch facade's `as Boolean` cast in caller IR-emitted
 * stubs would throw `ClassCastException` on every Int-returning composable-internals method.
 */
class OpcodeReturnTest {

  @Test fun `void RETURN yields kotlin Unit`() {
    val result = SyntheticBytecode.runMethod(0, 0, "V") { vreturn() }
    assertEquals(Unit, result)
  }

  @Test fun `IRETURN with Z (Boolean) descriptor coerces to Boolean false`() {
    val result = SyntheticBytecode.runMethod(1, 0, "Z") {
      iconst(0)
      ireturn()
    }
    assertEquals(false, result)
  }

  @Test fun `IRETURN with Z descriptor coerces non-zero to Boolean true`() {
    val result = SyntheticBytecode.runMethod(1, 0, "Z") {
      iconst(1)
      ireturn()
    }
    assertEquals(true, result)
  }

  @Test fun `IRETURN with Z descriptor coerces any non-zero to true`() {
    // JVMS: boolean true is any non-zero int when stored as int on the stack.
    val result = SyntheticBytecode.runMethod(1, 0, "Z") {
      iconst(42)
      ireturn()
    }
    assertEquals(true, result)
  }

  @Test fun `IRETURN with B (byte) descriptor coerces`() {
    val result = SyntheticBytecode.runMethod(1, 0, "B") {
      iconst(127)
      ireturn()
    }
    assertEquals(127.toByte(), result)
  }

  @Test fun `IRETURN with S (short) descriptor coerces`() {
    val result = SyntheticBytecode.runMethod(1, 0, "S") {
      iconst(1000)
      ireturn()
    }
    assertEquals(1000.toShort(), result)
  }

  @Test fun `IRETURN with C (char) descriptor coerces`() {
    val result = SyntheticBytecode.runMethod(1, 0, "C") {
      iconst('A'.code)
      ireturn()
    }
    assertEquals('A', result)
  }

  @Test fun `IRETURN with I descriptor stays Int`() {
    val result = SyntheticBytecode.runMethod(1, 0, "I") {
      iconst(42)
      ireturn()
    }
    assertEquals(42, result)
  }

  @Test fun `LRETURN`() {
    val result = SyntheticBytecode.runMethod(2, 0, "J") {
      lconst(42L)
      lreturn()
    }
    assertEquals(42L, result)
  }

  @Test fun `FRETURN`() {
    val result = SyntheticBytecode.runMethod(1, 0, "F") {
      fconst(1.5f)
      freturn()
    }
    assertEquals(1.5f, result)
  }

  @Test fun `DRETURN`() {
    val result = SyntheticBytecode.runMethod(2, 0, "D") {
      dconst(2.5)
      dreturn()
    }
    assertEquals(2.5, result)
  }

  @Test fun `ARETURN with null`() {
    val result = SyntheticBytecode.runMethod(1, 0, "Ljava/lang/Object;") {
      aconst_null()
      areturn()
    }
    assertNull(result)
  }

  @Test fun `ARETURN with string`() {
    val result = SyntheticBytecode.runMethod(1, 0, "Ljava/lang/String;") {
      ldc("xyz")
      areturn()
    }
    assertEquals("xyz", result)
  }
}
