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

import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Encodes an ASM [MethodNode] into the compact IR the native dispatch loop (`libhotswan_interp.so`)
 * walks: parallel `int[]` arrays of opcodes, inline operands and operand-pool offsets. Branch
 * targets are resolved up front, so a taken branch is just `pc = operand`.
 *
 * Per instruction:
 *   opcodes[i]   JVMS opcode, or -1 for an ASM pseudo-node ([LabelNode], `FrameNode`,
 *                `LineNumberNode`). Pseudo-nodes keep their slot so indices match the ASM list.
 *   operands[i]  - BIPUSH / SIPUSH: the immediate
 *                - ILOAD / ISTORE / LLOAD / LSTORE: the local variable index
 *                - IINC: low 16 bits = variable index, high 16 bits = signed delta
 *                - GOTO / IF* / IF_ICMP*: the resolved target index
 *                - everything else: 0
 *   operandOffsets[i]  reserved; always 0.
 *
 * An opcode outside [SUPPORTED_OPCODES] makes [encode] return [Result.Unsupported] and the caller
 * falls back to the Kotlin [StackInterpreter]. A method is encoded entirely or not at all.
 */
internal object CompactIrDecoder {

  /** The opcodes the native dispatch loop supports. */
  internal val SUPPORTED_OPCODES: IntArray = intArrayOf(
    Opcodes.NOP,
    Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
    Opcodes.BIPUSH, Opcodes.SIPUSH,
    Opcodes.ILOAD, Opcodes.ISTORE,
    Opcodes.POP, Opcodes.DUP, Opcodes.SWAP,
    Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
    Opcodes.INEG, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR,
    Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR, Opcodes.IINC,
    Opcodes.GOTO,
    Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT,
    Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE,
    Opcodes.IRETURN, Opcodes.RETURN,
    // Long operations.
    Opcodes.LCONST_0, Opcodes.LCONST_1,
    Opcodes.LLOAD, Opcodes.LSTORE,
    Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
    Opcodes.LNEG,
    Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR,
    Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
    Opcodes.LCMP,
    Opcodes.I2L, Opcodes.L2I,
    Opcodes.LRETURN,
  )

  private val SUPPORTED_SET: Set<Int> = SUPPORTED_OPCODES.toHashSet()

  /** Result of an [encode] attempt. */
  sealed class Result {
    data class Ok(
      val opcodes: IntArray,
      val operands: IntArray,
      val operandOffsets: IntArray,
      val maxLocals: Int,
      val maxStack: Int,
    ) : Result()

    data class Unsupported(val opcode: Int, val insnIndex: Int) : Result()

    data class Malformed(val reason: String) : Result()
  }

  /**
   * Encodes [method] into compact IR in two linear passes: the first maps every [LabelNode] to its
   * index, the second emits opcodes and operands with branch targets resolved.
   */
  fun encode(method: MethodNode): Result {
    val insn = method.instructions ?: return Result.Malformed("null instruction list")

    // Pass 1: index every node so LabelNode references can be resolved in pass 2.
    val pcByLabel = HashMap<LabelNode, Int>()
    var size = 0
    var node: AbstractInsnNode? = insn.first
    while (node != null) {
      if (node is LabelNode) pcByLabel[node] = size
      size++
      node = node.next
    }

    val opcodes = IntArray(size)
    val operands = IntArray(size)
    val operandOffsets = IntArray(size) // reserved, left at 0

    node = insn.first
    var i = 0
    while (node != null) {
      val op = node.opcode
      if (op == -1) {
        // ASM pseudo-node: keep the slot and emit -1, which the native loop skips.
        opcodes[i] = -1
        operands[i] = 0
      } else {
        if (!SUPPORTED_SET.contains(op)) {
          return Result.Unsupported(op, i)
        }
        opcodes[i] = op
        operands[i] = computeOperand(node, op, pcByLabel)
          ?: return Result.Malformed("invalid operand at insn $i opcode $op")
      }
      i++
      node = node.next
    }

    return Result.Ok(
      opcodes = opcodes,
      operands = operands,
      operandOffsets = operandOffsets,
      maxLocals = method.maxLocals,
      maxStack = method.maxStack,
    )
  }

  /**
   * The inline operand for [node] with JVMS opcode [op]. Returns null only when the node's shape does
   * not match its opcode (malformed input).
   */
  private fun computeOperand(
    node: AbstractInsnNode,
    op: Int,
    pcByLabel: Map<LabelNode, Int>,
  ): Int? = when (op) {
    Opcodes.BIPUSH, Opcodes.SIPUSH -> (node as? IntInsnNode)?.operand
    Opcodes.ILOAD, Opcodes.ISTORE,
    Opcodes.LLOAD, Opcodes.LSTORE,
    -> (node as? VarInsnNode)?.`var`
    Opcodes.IINC -> {
      val iinc = node as? IincInsnNode ?: return null
      // Mask to 16 bits each; the native side reads both halves as int16_t.
      (iinc.`var` and 0xFFFF) or ((iinc.incr and 0xFFFF) shl 16)
    }
    Opcodes.GOTO,
    Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT,
    Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
    Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT,
    Opcodes.IF_ICMPGE, Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE,
    -> {
      val jmp = node as? JumpInsnNode ?: return null
      pcByLabel[jmp.label] ?: return null
    }
    else -> 0 // constants, arithmetic, returns: no operand
  }
}
