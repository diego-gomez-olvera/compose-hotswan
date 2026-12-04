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
package com.skydoves.compose.hotswan.interpreter.runtime.testutil

import com.skydoves.compose.hotswan.interpreter.runtime.ArtBridge
import com.skydoves.compose.hotswan.interpreter.runtime.ClassTable
import com.skydoves.compose.hotswan.interpreter.runtime.InterpretedClass
import com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * DSL for building synthetic JVM bytecode and driving it through [StackInterpreter] in
 * interpreter contract tests. Replaces the "write a real Kotlin sample, compile it,
 * inspect the .class" loop with a one-line `method { iconst(5); iconst(3); iadd();
 * ireturn() }` that's debuggable in the same file as the assertion.
 *
 * Design notes
 * ─────────────
 *  - Always emits synthetic static methods on a synthetic class named
 *    `com/skydoves/compose/hotswan/interpreter/runtime/testutil/Synth`. Tests that need
 *    a different owner pass [owner] to [method].
 *  - `maxStack` / `maxLocals` are caller-specified. Tests for STACK_OVERFLOW etc. need
 *    to lie deliberately; the interpreter trusts these values per the same comment in
 *    `StackInterpreter.interpretInner`.
 *  - The synthetic [ClassNode] is wrapped in [InterpretedClass] and the test calls
 *    [runMethod] (which internally calls `StackInterpreter.interpret`). Tests that need
 *    [com.skydoves.compose.hotswan.interpreter.runtime.InterpreterDispatcher]
 *    (super-call lookups etc.) build their own dispatcher.
 *  - Each call to [method] produces an independent [InterpretedClass], so no state
 *    leaks across tests.
 */
internal object SyntheticBytecode {

  internal const val SYNTH_OWNER: String = "com/skydoves/compose/hotswan/interpreter/runtime/testutil/Synth"

  /**
   * Build a static method on a synthetic class. Returns the (class, method) pair;
   * the class survives across tests only if the caller keeps the reference.
   *
   * @param maxStack maximum operand-stack depth. Caller's responsibility (matches the
   *   real kotlinc-emitted `method.maxStack`).
   * @param maxLocals maximum local variable count (not counting receiver if [isStatic]
   *   = false; ASM convention matches JVMS).
   * @param returnDesc JVM return descriptor: `"V"`, `"I"`, `"J"`, `"F"`, `"D"`,
   *   `"Ljava/lang/String;"`, etc.
   * @param paramDescs JVM parameter descriptors in declaration order.
   * @param name method name. Default `"test"`, fine for most tests.
   * @param isStatic default `true`. Set `false` for instance methods (rare in tests).
   * @param owner JVM internal name of the owning class. Default [SYNTH_OWNER].
   * @param build the instruction-building lambda.
   */
  fun method(
    maxStack: Int,
    maxLocals: Int,
    returnDesc: String = "V",
    paramDescs: List<String> = emptyList(),
    name: String = "test",
    isStatic: Boolean = true,
    owner: String = SYNTH_OWNER,
    build: Bb.() -> Unit,
  ): Pair<InterpretedClass, MethodNode> {
    val desc = paramDescs.joinToString(separator = "", prefix = "(", postfix = ")") + returnDesc
    val access = Opcodes.ACC_PUBLIC or (if (isStatic) Opcodes.ACC_STATIC else 0)
    val method = MethodNode(Opcodes.ASM9, access, name, desc, null, null)
    method.instructions = InsnList()
    method.tryCatchBlocks = mutableListOf()
    method.maxStack = maxStack
    method.maxLocals = maxLocals
    Bb(method).apply(build)

    val classNode = ClassNode().apply {
      version = Opcodes.V17
      this.access = Opcodes.ACC_PUBLIC
      this.name = owner
      this.superName = "java/lang/Object"
      methods.add(method)
    }
    return InterpretedClass(classNode) to method
  }

  /**
   * Run a synthetic method through a fresh [StackInterpreter] backed by [bridge].
   * Returns the boxed return value (or `Unit` for void). [args] are positional
   * parameter slots; for instance methods, the caller must supply args[0] = `this`.
   *
   * Each call wires up a brand-new [ClassTable] and [StackInterpreter], so tests are
   * independent. Cheap (no I/O, no reflection on the hot path), so don't bother
   * sharing.
   */
  fun runMethod(
    classAndMethod: Pair<InterpretedClass, MethodNode>,
    args: Array<Any?> = emptyArray(),
    bridge: ArtBridge = StubArtBridge(),
  ): Any? {
    val (owner, method) = classAndMethod
    val classTable = ClassTable()
    classTable.installNew(owner)
    val interpreter = StackInterpreter(classTable, bridge)
    return interpreter.interpret(owner, method, args)
  }

  /**
   * Convenience: build + run in a single call. Use when the test doesn't care to
   * inspect the returned [MethodNode] / [InterpretedClass] for additional ops.
   */
  fun runMethod(
    maxStack: Int,
    maxLocals: Int,
    returnDesc: String = "V",
    paramDescs: List<String> = emptyList(),
    args: Array<Any?> = emptyArray(),
    bridge: ArtBridge = StubArtBridge(),
    build: Bb.() -> Unit,
  ): Any? = runMethod(
    method(maxStack, maxLocals, returnDesc, paramDescs, build = build),
    args = args,
    bridge = bridge,
  )

  /**
   * Bytecode-builder DSL. `Bb` keeps the name short so a test body reads like raw
   * mnemonics: `iconst(5); iconst(3); iadd(); ireturn()`. The builder simply
   * appends ASM tree nodes to [MethodNode.instructions]; ordering errors surface
   * during interpretation, not at build time (matches a real verifier-trusted JIT).
   *
   * Every named function corresponds 1:1 to a JVMS opcode (lowercase form). The
   * `iconst` / `lconst` / `fconst` / `dconst` / `aconst_null` family auto-selects the
   * narrowest encoding (`ICONST_0..5` / `BIPUSH` / `SIPUSH` / `LDC`).
   */
  internal class Bb(private val method: MethodNode) {
    private val insn: InsnList get() = method.instructions

    // ─── Labels & flow control ───────────────────────────────────────────────

    fun label(): LabelNode = LabelNode()
    fun mark(l: LabelNode) { insn.add(l) }
    fun goto(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.GOTO, l)) }
    fun ifeq(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFEQ, l)) }
    fun ifne(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFNE, l)) }
    fun iflt(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFLT, l)) }
    fun ifgt(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFGT, l)) }
    fun ifle(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFLE, l)) }
    fun ifge(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFGE, l)) }
    fun if_icmpeq(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPEQ, l)) }
    fun if_icmpne(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPNE, l)) }
    fun if_icmplt(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPLT, l)) }
    fun if_icmpgt(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPGT, l)) }
    fun if_icmple(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPLE, l)) }
    fun if_icmpge(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ICMPGE, l)) }
    fun if_acmpeq(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ACMPEQ, l)) }
    fun if_acmpne(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IF_ACMPNE, l)) }
    fun ifnull(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFNULL, l)) }
    fun ifnonnull(l: LabelNode) { insn.add(JumpInsnNode(Opcodes.IFNONNULL, l)) }
    fun tableswitch(min: Int, max: Int, default: LabelNode, vararg labels: LabelNode) {
      insn.add(TableSwitchInsnNode(min, max, default, *labels))
    }
    fun lookupswitch(default: LabelNode, keys: IntArray, labels: Array<LabelNode>) {
      insn.add(LookupSwitchInsnNode(default, keys, labels))
    }

    /** Add a try-catch block. `catchInternalName == null` => catch-all (finally). */
    fun tryCatch(start: LabelNode, end: LabelNode, handler: LabelNode, catchInternalName: String?) {
      method.tryCatchBlocks.add(TryCatchBlockNode(start, end, handler, catchInternalName))
    }

    // ─── Constant push ───────────────────────────────────────────────────────

    fun aconst_null() { insn.add(InsnNode(Opcodes.ACONST_NULL)) }

    fun iconst(value: Int) {
      when (value) {
        -1 -> insn.add(InsnNode(Opcodes.ICONST_M1))
        0 -> insn.add(InsnNode(Opcodes.ICONST_0))
        1 -> insn.add(InsnNode(Opcodes.ICONST_1))
        2 -> insn.add(InsnNode(Opcodes.ICONST_2))
        3 -> insn.add(InsnNode(Opcodes.ICONST_3))
        4 -> insn.add(InsnNode(Opcodes.ICONST_4))
        5 -> insn.add(InsnNode(Opcodes.ICONST_5))
        in Byte.MIN_VALUE..Byte.MAX_VALUE -> insn.add(IntInsnNode(Opcodes.BIPUSH, value))
        in Short.MIN_VALUE..Short.MAX_VALUE -> insn.add(IntInsnNode(Opcodes.SIPUSH, value))
        else -> insn.add(LdcInsnNode(value))
      }
    }

    fun lconst(value: Long) {
      when (value) {
        0L -> insn.add(InsnNode(Opcodes.LCONST_0))
        1L -> insn.add(InsnNode(Opcodes.LCONST_1))
        else -> insn.add(LdcInsnNode(value))
      }
    }

    fun fconst(value: Float) {
      when {
        value == 0f && value.toRawBits() == 0 -> insn.add(InsnNode(Opcodes.FCONST_0))
        value == 1f -> insn.add(InsnNode(Opcodes.FCONST_1))
        value == 2f -> insn.add(InsnNode(Opcodes.FCONST_2))
        else -> insn.add(LdcInsnNode(value))
      }
    }

    fun dconst(value: Double) {
      when {
        value == 0.0 && value.toRawBits() == 0L -> insn.add(InsnNode(Opcodes.DCONST_0))
        value == 1.0 -> insn.add(InsnNode(Opcodes.DCONST_1))
        else -> insn.add(LdcInsnNode(value))
      }
    }

    /** LDC of String, Class type descriptor (use [Type] in ASM), etc. */
    fun ldc(value: Any) { insn.add(LdcInsnNode(value)) }

    // ─── Local variable access ───────────────────────────────────────────────

    fun iload(idx: Int) { insn.add(VarInsnNode(Opcodes.ILOAD, idx)) }
    fun istore(idx: Int) { insn.add(VarInsnNode(Opcodes.ISTORE, idx)) }
    fun lload(idx: Int) { insn.add(VarInsnNode(Opcodes.LLOAD, idx)) }
    fun lstore(idx: Int) { insn.add(VarInsnNode(Opcodes.LSTORE, idx)) }
    fun fload(idx: Int) { insn.add(VarInsnNode(Opcodes.FLOAD, idx)) }
    fun fstore(idx: Int) { insn.add(VarInsnNode(Opcodes.FSTORE, idx)) }
    fun dload(idx: Int) { insn.add(VarInsnNode(Opcodes.DLOAD, idx)) }
    fun dstore(idx: Int) { insn.add(VarInsnNode(Opcodes.DSTORE, idx)) }
    fun aload(idx: Int) { insn.add(VarInsnNode(Opcodes.ALOAD, idx)) }
    fun astore(idx: Int) { insn.add(VarInsnNode(Opcodes.ASTORE, idx)) }

    fun iinc(idx: Int, delta: Int) { insn.add(IincInsnNode(idx, delta)) }

    // ─── Arithmetic (int) ────────────────────────────────────────────────────

    fun iadd() { insn.add(InsnNode(Opcodes.IADD)) }
    fun isub() { insn.add(InsnNode(Opcodes.ISUB)) }
    fun imul() { insn.add(InsnNode(Opcodes.IMUL)) }
    fun idiv() { insn.add(InsnNode(Opcodes.IDIV)) }
    fun irem() { insn.add(InsnNode(Opcodes.IREM)) }
    fun ineg() { insn.add(InsnNode(Opcodes.INEG)) }
    fun ishl() { insn.add(InsnNode(Opcodes.ISHL)) }
    fun ishr() { insn.add(InsnNode(Opcodes.ISHR)) }
    fun iushr() { insn.add(InsnNode(Opcodes.IUSHR)) }
    fun iand() { insn.add(InsnNode(Opcodes.IAND)) }
    fun ior() { insn.add(InsnNode(Opcodes.IOR)) }
    fun ixor() { insn.add(InsnNode(Opcodes.IXOR)) }

    // ─── Arithmetic (long) ───────────────────────────────────────────────────

    fun ladd() { insn.add(InsnNode(Opcodes.LADD)) }
    fun lsub() { insn.add(InsnNode(Opcodes.LSUB)) }
    fun lmul() { insn.add(InsnNode(Opcodes.LMUL)) }
    fun ldiv() { insn.add(InsnNode(Opcodes.LDIV)) }
    fun lrem() { insn.add(InsnNode(Opcodes.LREM)) }
    fun lneg() { insn.add(InsnNode(Opcodes.LNEG)) }
    fun lshl() { insn.add(InsnNode(Opcodes.LSHL)) }
    fun lshr() { insn.add(InsnNode(Opcodes.LSHR)) }
    fun lushr() { insn.add(InsnNode(Opcodes.LUSHR)) }
    fun land() { insn.add(InsnNode(Opcodes.LAND)) }
    fun lor() { insn.add(InsnNode(Opcodes.LOR)) }
    fun lxor() { insn.add(InsnNode(Opcodes.LXOR)) }
    fun lcmp() { insn.add(InsnNode(Opcodes.LCMP)) }

    // ─── Arithmetic (float / double) ─────────────────────────────────────────

    fun fadd() { insn.add(InsnNode(Opcodes.FADD)) }
    fun fsub() { insn.add(InsnNode(Opcodes.FSUB)) }
    fun fmul() { insn.add(InsnNode(Opcodes.FMUL)) }
    fun fdiv() { insn.add(InsnNode(Opcodes.FDIV)) }
    fun frem() { insn.add(InsnNode(Opcodes.FREM)) }
    fun fneg() { insn.add(InsnNode(Opcodes.FNEG)) }
    fun fcmpl() { insn.add(InsnNode(Opcodes.FCMPL)) }
    fun fcmpg() { insn.add(InsnNode(Opcodes.FCMPG)) }

    fun dadd() { insn.add(InsnNode(Opcodes.DADD)) }
    fun dsub() { insn.add(InsnNode(Opcodes.DSUB)) }
    fun dmul() { insn.add(InsnNode(Opcodes.DMUL)) }
    fun ddiv() { insn.add(InsnNode(Opcodes.DDIV)) }
    fun drem() { insn.add(InsnNode(Opcodes.DREM)) }
    fun dneg() { insn.add(InsnNode(Opcodes.DNEG)) }
    fun dcmpl() { insn.add(InsnNode(Opcodes.DCMPL)) }
    fun dcmpg() { insn.add(InsnNode(Opcodes.DCMPG)) }

    // ─── Conversions ─────────────────────────────────────────────────────────

    fun i2l() { insn.add(InsnNode(Opcodes.I2L)) }
    fun i2f() { insn.add(InsnNode(Opcodes.I2F)) }
    fun i2d() { insn.add(InsnNode(Opcodes.I2D)) }
    fun l2i() { insn.add(InsnNode(Opcodes.L2I)) }
    fun l2f() { insn.add(InsnNode(Opcodes.L2F)) }
    fun l2d() { insn.add(InsnNode(Opcodes.L2D)) }
    fun f2i() { insn.add(InsnNode(Opcodes.F2I)) }
    fun f2l() { insn.add(InsnNode(Opcodes.F2L)) }
    fun f2d() { insn.add(InsnNode(Opcodes.F2D)) }
    fun d2i() { insn.add(InsnNode(Opcodes.D2I)) }
    fun d2l() { insn.add(InsnNode(Opcodes.D2L)) }
    fun d2f() { insn.add(InsnNode(Opcodes.D2F)) }
    fun i2b() { insn.add(InsnNode(Opcodes.I2B)) }
    fun i2c() { insn.add(InsnNode(Opcodes.I2C)) }
    fun i2s() { insn.add(InsnNode(Opcodes.I2S)) }

    // ─── Stack manipulation ──────────────────────────────────────────────────

    fun pop() { insn.add(InsnNode(Opcodes.POP)) }
    fun pop2() { insn.add(InsnNode(Opcodes.POP2)) }
    fun dup() { insn.add(InsnNode(Opcodes.DUP)) }
    fun dup_x1() { insn.add(InsnNode(Opcodes.DUP_X1)) }
    fun dup_x2() { insn.add(InsnNode(Opcodes.DUP_X2)) }
    fun dup2() { insn.add(InsnNode(Opcodes.DUP2)) }
    fun dup2_x1() { insn.add(InsnNode(Opcodes.DUP2_X1)) }
    fun dup2_x2() { insn.add(InsnNode(Opcodes.DUP2_X2)) }
    fun swap() { insn.add(InsnNode(Opcodes.SWAP)) }

    // ─── Returns & throws ────────────────────────────────────────────────────

    fun ireturn() { insn.add(InsnNode(Opcodes.IRETURN)) }
    fun lreturn() { insn.add(InsnNode(Opcodes.LRETURN)) }
    fun freturn() { insn.add(InsnNode(Opcodes.FRETURN)) }
    fun dreturn() { insn.add(InsnNode(Opcodes.DRETURN)) }
    fun areturn() { insn.add(InsnNode(Opcodes.ARETURN)) }
    fun vreturn() { insn.add(InsnNode(Opcodes.RETURN)) } // void return; `return` is a keyword

    fun athrow() { insn.add(InsnNode(Opcodes.ATHROW)) }

    // ─── Array ops (kept simple: primitive and reference array ops only) ─────

    fun newarray(elementOpcode: Int) { insn.add(IntInsnNode(Opcodes.NEWARRAY, elementOpcode)) }
    fun anewarray(internalName: String) { insn.add(TypeInsnNode(Opcodes.ANEWARRAY, internalName)) }
    fun arraylength() { insn.add(InsnNode(Opcodes.ARRAYLENGTH)) }
    fun iaload() { insn.add(InsnNode(Opcodes.IALOAD)) }
    fun iastore() { insn.add(InsnNode(Opcodes.IASTORE)) }
    fun laload() { insn.add(InsnNode(Opcodes.LALOAD)) }
    fun lastore() { insn.add(InsnNode(Opcodes.LASTORE)) }
    fun faload() { insn.add(InsnNode(Opcodes.FALOAD)) }
    fun fastore() { insn.add(InsnNode(Opcodes.FASTORE)) }
    fun daload() { insn.add(InsnNode(Opcodes.DALOAD)) }
    fun dastore() { insn.add(InsnNode(Opcodes.DASTORE)) }
    fun aaload() { insn.add(InsnNode(Opcodes.AALOAD)) }
    fun aastore() { insn.add(InsnNode(Opcodes.AASTORE)) }
    fun baload() { insn.add(InsnNode(Opcodes.BALOAD)) }
    fun bastore() { insn.add(InsnNode(Opcodes.BASTORE)) }
    fun caload() { insn.add(InsnNode(Opcodes.CALOAD)) }
    fun castore() { insn.add(InsnNode(Opcodes.CASTORE)) }
    fun saload() { insn.add(InsnNode(Opcodes.SALOAD)) }
    fun sastore() { insn.add(InsnNode(Opcodes.SASTORE)) }

    // ─── Raw escape hatch ────────────────────────────────────────────────────

    /** Append a pre-built ASM node (for ops not directly modelled above). */
    fun raw(node: AbstractInsnNode) { insn.add(node) }
  }
}
