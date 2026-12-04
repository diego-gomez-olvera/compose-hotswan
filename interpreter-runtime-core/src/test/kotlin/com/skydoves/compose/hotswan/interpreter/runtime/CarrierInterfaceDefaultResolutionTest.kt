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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.invoke.MethodHandles

/**
 * Which body a `super.foo()` on an [InterpreterInstance] carrier resolves to when the answer is an
 * ART `default` (JVMS 5.4.3.3 and 5.4.3.4).
 *
 * Sibling of `CarrierSuperCallDispatchTest`, which pins the dispatch decision (declared owner, not
 * receiver class). This file pins the resolution that follows it, because both ways of getting it
 * wrong produce a wrong value with no exception, which is worse than a crash since nothing surfaces
 * it.
 *
 *  1. The nearest declarer is not the winner; the most-derived one is. A naive walk up the
 *     interface graph follows `Class.getInterfaces()` source order, which is not a subtype order,
 *     so a diamond answers the superinterface's body.
 *  2. A concrete method on the declared owner's class chain outranks every interface default. It is also
 *     unrunnable on a carrier (no ART instance, no fields), so the only correct outcome is to
 *     degrade: running the interface's body instead would be a silently wrong value.
 *
 * It also covers a `super.foo()` whose declared owner is a class that inherits the body from an
 * interface it implements. That is ordinary for brand-new class hierarchies (a reload-added
 * `class C : B()` where `B : I` never overrode `I.foo`) and must not reach the loud
 * `not in interp methodTable` failure.
 */
class CarrierInterfaceDefaultResolutionTest {

  private companion object {
    const val PKG = "com/skydoves/compose/hotswan/interpreter/runtime/"
    const val A_INTERNAL = PKG + "GenDiamondA"
    const val B_INTERNAL = PKG + "GenDiamondB"
    const val X_INTERNAL = PKG + "GenDiamondX"
    const val HOST_INTERNAL = PKG + "GenInheritingHost"
    const val SHADOW_INTERNAL = PKG + "GenShadowingHost"
    const val CARRIER = "com/example/screen/ScreenKt\$Screen\$obj\$1"

    /** `interface GenDiamondA { fun rank() = 1 }` */
    val A: Class<*> by lazy { defineIface(A_INTERNAL, supers = emptyArray(), rank = 1) }

    /** `interface GenDiamondB : GenDiamondA { override fun rank() = 2 }` */
    val B: Class<*> by lazy { A.let { defineIface(B_INTERNAL, supers = arrayOf(A_INTERNAL), rank = 2) } }

    /**
     * `interface GenDiamondX : GenDiamondA, GenDiamondB`: declares nothing. The `A`-first
     * order is the whole point: a breadth-first walk reaches `A` and answers 1, while the JVM
     * resolves `B` because `B` is the maximally-specific declarer.
     */
    val X: Class<*> by lazy {
      // Force both supers into the loader first: `defineClass` does not resolve supertypes.
      A
      B
      defineIface(X_INTERNAL, supers = arrayOf(A_INTERNAL, B_INTERNAL), rank = null)
    }

    /** `open class GenInheritingHost : GenDiamondA`: inherits `rank()`, overrides nothing. */
    val HOST: Class<*> by lazy { A.let { defineClass(HOST_INTERNAL, A_INTERNAL, concreteRank = null) } }

    /** `open class GenShadowingHost : GenDiamondA { override fun rank() = 9 }`: concrete. */
    val SHADOW: Class<*> by lazy { A.let { defineClass(SHADOW_INTERNAL, A_INTERNAL, concreteRank = 9) } }

    /**
     * An interface named [internal] extending [supers]; when [rank] is non-null it declares
     * `default int rank() { return rank; }`.
     */
    private fun defineIface(internal: String, supers: Array<String>, rank: Int?): Class<*> {
      val cw = ClassWriter(0)
      cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE,
        internal,
        null,
        "java/lang/Object",
        if (supers.isEmpty()) null else supers,
      )
      if (rank != null) {
        cw.visitMethod(Opcodes.ACC_PUBLIC, "rank", "()I", null, null).apply {
          visitCode()
          visitIntInsn(Opcodes.BIPUSH, rank)
          visitInsn(Opcodes.IRETURN)
          visitMaxs(1, 1)
          visitEnd()
        }
      }
      cw.visitEnd()
      return MethodHandles.lookup().defineClass(cw.toByteArray())
    }

    /** A class named [internal] implementing [iface], optionally declaring a concrete `rank()`. */
    private fun defineClass(internal: String, iface: String, concreteRank: Int?): Class<*> {
      val cw = ClassWriter(0)
      cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", arrayOf(iface))
      cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        visitInsn(Opcodes.RETURN)
        visitMaxs(1, 1)
        visitEnd()
      }
      if (concreteRank != null) {
        cw.visitMethod(Opcodes.ACC_PUBLIC, "rank", "()I", null, null).apply {
          visitCode()
          visitIntInsn(Opcodes.BIPUSH, concreteRank)
          visitInsn(Opcodes.IRETURN)
          visitMaxs(1, 1)
          visitEnd()
        }
      }
      cw.visitEnd()
      return MethodHandles.lookup().defineClass(cw.toByteArray())
    }
  }

  /** Resolves the generated hierarchy; everything else still throws. */
  private class GenBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      A_INTERNAL -> A
      B_INTERNAL -> B
      X_INTERNAL -> X
      HOST_INTERNAL -> HOST
      SHADOW_INTERNAL -> SHADOW
      "java/lang/Object" -> Any::class.java
      else -> super.loadArtClass(internalName)
    }
  }

  /**
   * A carrier whose `rank()` override is `super.rank()`, spelled with [superOwner] as the
   * INVOKESPECIAL owner, exactly what kotlinc emits for the direct supertype.
   */
  private fun carrier(superOwner: String, superName: String, ifaces: List<String>): InterpretedClass {
    val rank = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "rank", "()I", null, null).apply {
      tryCatchBlocks = mutableListOf()
      maxStack = 1
      maxLocals = 1
      instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
      instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superOwner, "rank", "()I", superOwner != superName))
      instructions.add(InsnNode(Opcodes.IRETURN))
    }
    return InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC
        name = CARRIER
        this.superName = superName
        interfaces = ifaces.toMutableList()
        methods.add(rank)
      },
    )
  }

  private fun run(ic: InterpretedClass): Any? {
    val interpreter = StackInterpreter(ClassTable().apply { installNew(ic) }, GenBridge())
    return interpreter.dispatchOnInterpreterInstance(InterpreterInstance(ic), "rank()I", arrayOf<Any?>())
  }

  @Test
  fun `a diamond resolves the MAXIMALLY-SPECIFIC declarer, not the nearest`() {
    // `object : GenDiamondX { override fun rank() = super.rank() }`. `X` lists `A` before `B`,
    // so a breadth-first walk answers A's 1. The JVM resolves B's 2 because `B : A`.
    assertEquals(2, run(carrier(X_INTERNAL, "java/lang/Object", listOf(X_INTERNAL))))
  }

  @Test
  fun `a CLASS owner inheriting the default from an interface runs that default`() {
    // `class C : GenInheritingHost() { override fun rank() = super.rank() }`: the INVOKESPECIAL
    // owner is a class that never declared `rank`; the body lives on `GenDiamondA`.
    // `unreflectSpecial` binds against the declaring interface, and the carrier's proxy is an
    // instance of it, so this is runnable.
    assertEquals(1, run(carrier(HOST_INTERNAL, HOST_INTERNAL, emptyList())))
  }

  @Test
  fun `a CONCRETE method on the owner's class chain degrades - it must NOT run the interface body`() {
    // `GenShadowingHost` declares its own `rank() = 9`, which outranks `GenDiamondA.rank`. We
    // cannot run a class body on a carrier, so the only correct outcomes are "degrade" or
    // "fail"; answering the interface's 1 would be a silently wrong value.
    val ex = runCatching { run(carrier(SHADOW_INTERNAL, SHADOW_INTERNAL, emptyList())) }.exceptionOrNull()
    assertEquals(
      "expected the existing loud carrier-miss failure, got: " + (ex?.message ?: "no throw"),
      true,
      ex is InterpreterInternalError && ex.message?.contains("not in interp") == true,
    )
  }
}
