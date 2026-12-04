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
 * Shift opcode contract tests.
 *
 * The non-obvious part: JVMS 6.5 specifies that ISHL/ISHR/IUSHR mask the shift
 * amount with `0x1F` (low 5 bits → 0..31). LSHL/LSHR/LUSHR mask with `0x3F`
 * (low 6 bits → 0..63). So `1 ishr 33` is `1 ishr 1 = 0` (not 0 from out-of-range).
 *
 * The IUSHR / LUSHR are unsigned right shifts: they zero-fill the high bits
 * regardless of sign, unlike Kotlin's `shr` which is arithmetic (sign-preserving).
 * Kotlin's `ushr` does the unsigned variant, so we can use it as our oracle.
 */
class OpcodeShiftTest {

  // ─── ISHL (int shift left) ─────────────────────────────────────────────────

  @Test
  fun `ISHL 1 by 4 = 16`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(1)
      iconst(4)
      ishl()
      ireturn()
    }
    assertEquals(16, result)
  }

  @Test
  fun `ISHL masks shift amount to low 5 bits (shift by 33 is shift by 1)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(1)
      iconst(33)
      ishl()
      ireturn()
    }
    // 33 & 0x1F = 1, so 1 << 1 = 2
    assertEquals(2, result)
  }

  @Test
  fun `ISHL by 32 is shift by 0 (no-op)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(7)
      iconst(32)
      ishl()
      ireturn()
    }
    // 32 & 0x1F = 0, so 7 << 0 = 7 (not 7 << 32 = 0)
    assertEquals(7, result)
  }

  @Test
  fun `ISHL Int_MAX_VALUE by 1 overflows`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MAX_VALUE)
      iconst(1)
      ishl()
      ireturn()
    }
    // 0x7FFFFFFF << 1 = 0xFFFFFFFE = -2 (two's complement)
    assertEquals(-2, result)
  }

  // ─── ISHR (int shift right arithmetic, sign-preserving) ───────────────────

  @Test
  fun `ISHR positive value`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0xFF)
      iconst(1)
      ishr()
      ireturn()
    }
    assertEquals(0x7F, result)
  }

  @Test
  fun `ISHR negative value preserves sign`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-8)
      iconst(1)
      ishr()
      ireturn()
    }
    // -8 >> 1 = -4 (arithmetic shift fills with sign bit)
    assertEquals(-4, result)
  }

  @Test
  fun `ISHR masks shift amount`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-16)
      iconst(34)
      ishr()
      ireturn()
    }
    // 34 & 0x1F = 2; -16 >> 2 = -4
    assertEquals(-4, result)
  }

  // ─── IUSHR (int shift right unsigned, zero-fill regardless of sign) ───────

  @Test
  fun `IUSHR positive value`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0xFF)
      iconst(1)
      iushr()
      ireturn()
    }
    assertEquals(0x7F, result)
  }

  @Test
  fun `IUSHR negative value fills with zeros`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(-1)
      iconst(1)
      iushr()
      ireturn()
    }
    // -1 (0xFFFFFFFF) ushr 1 = 0x7FFFFFFF = Int.MAX_VALUE
    assertEquals(Int.MAX_VALUE, result)
  }

  @Test
  fun `IUSHR Int_MIN_VALUE by 1 returns 2^30`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(Int.MIN_VALUE)
      iconst(1)
      iushr()
      ireturn()
    }
    // 0x80000000 ushr 1 = 0x40000000 = 2^30
    assertEquals(1 shl 30, result)
  }

  // ─── LSHL / LSHR / LUSHR: mask is 0x3F instead of 0x1F ───────────────────

  @Test
  fun `LSHL 1 by 4 = 16`() {
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "J") {
      lconst(1L)
      iconst(4)
      lshl()
      lreturn()
    }
    assertEquals(16L, result)
  }

  @Test
  fun `LSHL masks shift amount to low 6 bits (shift by 65 is shift by 1)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "J") {
      lconst(1L)
      iconst(65)
      lshl()
      lreturn()
    }
    // 65 & 0x3F = 1, so 1L << 1 = 2L
    assertEquals(2L, result)
  }

  @Test
  fun `LSHL by 33 is real shift by 33 (not 1 — int's mask doesn't apply)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "J") {
      lconst(1L)
      iconst(33)
      lshl()
      lreturn()
    }
    // 33 & 0x3F = 33; 1L << 33 = 2^33
    assertEquals(1L shl 33, result)
  }

  @Test
  fun `LSHR negative value preserves sign`() {
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "J") {
      lconst(-8L)
      iconst(1)
      lshr()
      lreturn()
    }
    assertEquals(-4L, result)
  }

  @Test
  fun `LUSHR negative value fills with zeros`() {
    val result = SyntheticBytecode.runMethod(maxStack = 3, maxLocals = 0, returnDesc = "J") {
      lconst(-1L)
      iconst(1)
      lushr()
      lreturn()
    }
    // -1L ushr 1 = Long.MAX_VALUE
    assertEquals(Long.MAX_VALUE, result)
  }

  // ─── IAND / IOR / IXOR / IINV-via-XOR ─────────────────────────────────────

  @Test
  fun `IAND mask`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0xFF)
      iconst(0x0F)
      iand()
      ireturn()
    }
    assertEquals(0x0F, result)
  }

  @Test
  fun `IOR sets bits`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0xF0)
      iconst(0x0F)
      ior()
      ireturn()
    }
    assertEquals(0xFF, result)
  }

  @Test
  fun `IXOR flips bits`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0xAA)
      iconst(0xFF)
      ixor()
      ireturn()
    }
    assertEquals(0x55, result)
  }

  @Test
  fun `IXOR with -1 inverts (bitwise NOT via XOR)`() {
    val result = SyntheticBytecode.runMethod(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(0x12345678)
      iconst(-1)
      ixor()
      ireturn()
    }
    assertEquals(0x12345678.inv(), result)
  }

  // ─── LAND / LOR / LXOR ────────────────────────────────────────────────────

  @Test
  fun `LAND mask`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(0xFF_FF_FF_FFL)
      lconst(0x0F_0F_0F_0FL)
      land()
      lreturn()
    }
    assertEquals(0x0F_0F_0F_0FL, result)
  }

  @Test
  fun `LXOR with -1 inverts`() {
    val result = SyntheticBytecode.runMethod(maxStack = 4, maxLocals = 0, returnDesc = "J") {
      lconst(0x1234_5678_9ABC_DEF0L)
      lconst(-1L)
      lxor()
      lreturn()
    }
    assertEquals(0x1234_5678_9ABC_DEF0L.inv(), result)
  }
}
