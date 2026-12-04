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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodInsnNode

/**
 * [CompactIrDecoder] contract tests.
 *
 * The decoder is Kotlin-only (no native dependency), so these run on the host
 * JVM. They verify:
 *   1. Supported opcodes produce a well-formed (opcodes/operands/offsets) tuple
 *   2. BIPUSH/SIPUSH/ILOAD/ISTORE inline the immediate / var index
 *   3. IINC packs (var, delta) into a single int
 *   4. Branch targets are resolved to absolute PCs (no LabelNode references
 *      survive in the output)
 *   5. Unsupported opcodes return [CompactIrDecoder.Result.Unsupported]
 *   6. ASM pseudo-nodes (LabelNode etc.) keep their slot with opcode = -1
 */
class CompactIrDecoderTest {

  // ─── Simple arithmetic flow ───────────────────────────────────────────────

  @Test fun `encode simple iadd-ireturn produces 5-entry IR`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 2, maxLocals = 0, returnDesc = "I") {
      iconst(3)
      iconst(4)
      iadd()
      ireturn()
    }
    val r = CompactIrDecoder.encode(method)
    assertTrue("expected Ok, got $r", r is CompactIrDecoder.Result.Ok)
    val ok = r as CompactIrDecoder.Result.Ok
    // 4 real ops, no pseudo nodes.
    assertEquals(4, ok.opcodes.size)
    assertArrayEquals(intArrayOf(Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.IADD, Opcodes.IRETURN), ok.opcodes)
    assertEquals(2, ok.maxStack)
    assertEquals(0, ok.maxLocals)
  }

  @Test fun `encode BIPUSH operand is inlined`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      iconst(100) // emits BIPUSH 100 via SyntheticBytecode
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    assertEquals(Opcodes.BIPUSH, r.opcodes[0])
    assertEquals(100, r.operands[0])
  }

  @Test fun `encode SIPUSH operand is inlined`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      iconst(1000) // emits SIPUSH 1000
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    assertEquals(Opcodes.SIPUSH, r.opcodes[0])
    assertEquals(1000, r.operands[0])
  }

  // ─── Locals ───────────────────────────────────────────────────────────────

  @Test fun `encode ILOAD operand is the var index`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 3, returnDesc = "I") {
      iload(2)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    assertEquals(Opcodes.ILOAD, r.opcodes[0])
    assertEquals(2, r.operands[0])
  }

  @Test fun `encode IINC packs (var, delta) into a single int`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 1, returnDesc = "I") {
      iinc(0, -3)
      iload(0)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    assertEquals(Opcodes.IINC, r.opcodes[0])
    // low16 = var idx (0), high16 = delta (-3 as int16)
    val packed = r.operands[0]
    val varIdx = packed and 0xFFFF
    val delta = (packed shr 16).toShort().toInt() // sign-extend high16
    assertEquals(0, varIdx)
    assertEquals(-3, delta)
  }

  // ─── Branches: label resolution to absolute PC ────────────────────────────

  @Test fun `GOTO operand is the resolved target PC`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      val end = label()
      iconst(5)
      goto(end)
      iconst(99)
      mark(end)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    // Layout: [ICONST_5, GOTO, ICONST_99, LABEL(pseudo), IRETURN]
    assertEquals(Opcodes.ICONST_5, r.opcodes[0])
    assertEquals(Opcodes.GOTO, r.opcodes[1])
    // Target = the LABEL node at index 3 (not IRETURN at 4). Native skips the
    // pseudo-node opcode==-1 slot via continue.
    assertEquals(3, r.operands[1])
    assertEquals(-1, r.opcodes[3]) // LabelNode pseudo
    assertEquals(Opcodes.IRETURN, r.opcodes[4])
  }

  @Test fun `IFEQ operand is the resolved target PC`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      val taken = label()
      iconst(0)
      ifeq(taken)
      iconst(99)
      ireturn()
      mark(taken)
      iconst(7)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    // Layout: [ICONST_0, IFEQ, ICONST_BIPUSH(99 fits ICONST), IRETURN, LABEL, ICONST_5..., IRETURN]
    // IFEQ at index 1; target = the LABEL pseudo (index 4).
    assertEquals(Opcodes.IFEQ, r.opcodes[1])
    assertEquals(4, r.operands[1])
  }

  // ─── Unsupported opcodes ──────────────────────────────────────────────────

  @Test fun `INVOKE returns Unsupported with the opcode`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      iconst(0)
      raw(MethodInsnNode(Opcodes.INVOKESTATIC, "x/X", "f", "(I)I", false))
      ireturn()
    }
    val r = CompactIrDecoder.encode(method)
    assertTrue("expected Unsupported, got $r", r is CompactIrDecoder.Result.Unsupported)
    val u = r as CompactIrDecoder.Result.Unsupported
    assertEquals(Opcodes.INVOKESTATIC, u.opcode)
    assertEquals(1, u.insnIndex)
  }

  @Test fun `LDC is rejected as unsupported`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      ldc(100_000) // LDC int (> SIPUSH range)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method)
    assertTrue("expected Unsupported for LDC, got $r", r is CompactIrDecoder.Result.Unsupported)
  }

  // ─── Pseudo-nodes carry through ───────────────────────────────────────────

  @Test fun `label pseudo-node keeps a slot with opcode -1`() {
    val (_, method) = SyntheticBytecode.method(maxStack = 1, maxLocals = 0, returnDesc = "I") {
      val l = label()
      mark(l) // pseudo-node appears here
      iconst(1)
      ireturn()
    }
    val r = CompactIrDecoder.encode(method) as CompactIrDecoder.Result.Ok
    assertEquals(-1, r.opcodes[0])
    assertEquals(0, r.operands[0])
    assertEquals(Opcodes.ICONST_1, r.opcodes[1])
  }

  // ─── Full IF loop ─────────────────────────────────────────────────────────

  @Test fun `for-loop pattern encodes cleanly`() {
    // Mirror of OpcodeBranchTest's "for-loop sums 0..9 = 45" pattern.
    val (_, method) = SyntheticBytecode.method(2, 2, "I") {
      val loopHead = label()
      val loopExit = label()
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
    val r = CompactIrDecoder.encode(method)
    assertTrue("expected Ok, got $r", r is CompactIrDecoder.Result.Ok)
    val ok = r as CompactIrDecoder.Result.Ok
    // Just spot-check: every opcode is in the supported set or -1.
    for (op in ok.opcodes) {
      assertTrue("opcode $op should be supported or pseudo", op == -1 || CompactIrDecoder.SUPPORTED_OPCODES.toList().contains(op))
    }
  }
}
