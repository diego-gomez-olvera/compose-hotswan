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
import com.skydoves.compose.hotswan.interpreter.runtime.testutil.SyntheticBytecode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.MethodInsnNode

/** An ART receiver whose declared type is the supertype the callsite names. */
internal open class VdShape

/** …and the ART subclass that overrides the method. Its runtime class is what must win. */
internal class VdCircle : VdShape()

/**
 * INVOKEVIRTUAL on an ART receiver must dispatch on the receiver's runtime class, not on the
 * declaring owner named at the call site.
 *
 * Resolving only `classTable.findInterpretedClass(node.owner)` (the constant-pool declaring owner)
 * and walking up its `superName` chain never looks down toward the receiver's runtime class. With
 * the declared owner interp-resident, `s.area()` on a `VdCircle` typed as `VdShape` would then run
 * the superclass body against the subclass receiver, silently: interpreted GETFIELD/PUTFIELD route
 * through `artBridge`, so the wrong body executes without a throw and only the value is wrong. This
 * is reachable in ordinary apps: `ClassTable` is keyed by user internal names (the extractor renames
 * `Foo_INTERP` back to `Foo`), and `lazyBaselineProbe` makes almost any class interp-resident on
 * demand.
 *
 * `invokeWithReceiver` therefore resolves from the receiver's runtime class first for the
 * receiver-dispatched opcodes and falls back to the declared owner. The tests pin both halves: the
 * override wins, and every other route (inheritance, non-interp receivers, INVOKESPECIAL's
 * declared-owner contract) is unchanged.
 */
class VirtualDispatchOnArtReceiverTest {

  private val shapeName = VdShape::class.java.name.replace('.', '/')
  private val circleName = VdCircle::class.java.name.replace('.', '/')

  /** A class declaring `area()I` that returns [value]. [declaresArea] omits it entirely. */
  private fun classBytes(
    name: String,
    superName: String,
    value: Int,
    declaresArea: Boolean = true,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, superName, null)
    if (declaresArea) {
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "area", "()I", null, null)
      mv.visitCode()
      mv.visitLdcInsn(value)
      mv.visitInsn(Opcodes.IRETURN)
      mv.visitMaxs(0, 0)
      mv.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * Interpret `aload 0; INVOKE<opcode> <ownerAtCallsite>.area()I; ireturn` with [receiver] in
   * slot 0, exactly the shape kotlinc emits for `val s: VdShape = …; s.area()`.
   */
  private fun callArea(
    receiver: Any,
    ownerAtCallsite: String,
    opcode: Int = Opcodes.INVOKEVIRTUAL,
    register: ClassTable.() -> Unit,
  ): Any? {
    val table = ClassTable()
    table.register()
    val caller = SyntheticBytecode.method(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "I",
      paramDescs = listOf("Ljava/lang/Object;"),
      owner = "com/skydoves/compose/hotswan/interpreter/runtime/VdCaller",
    ) {
      aload(0)
      raw(MethodInsnNode(opcode, ownerAtCallsite, "area", "()I", false))
      ireturn()
    }
    table.installNew(caller.first)
    return StackInterpreter(table, StubArtBridge()).interpret(
      caller.first,
      caller.second,
      arrayOf<Any?>(receiver),
    )
  }

  // ── the defect ──────────────────────────────────────────────────────────────────────────────

  /**
   * The core case. Callsite owner is `VdShape` (both classes interp-resident, both declaring
   * `area()I`); the receiver is a `VdCircle`. Dispatching on the declared owner would return 10
   * (the superclass body) with no error anywhere.
   */
  @Test fun `an override on the ART receiver's runtime class wins over the declared owner`() {
    val result = callArea(VdCircle(), ownerAtCallsite = shapeName) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      installNewFromBytecode(classBytes(circleName, shapeName, 3))
    }
    assertEquals("INVOKEVIRTUAL dispatches on the RECEIVER's class, not the declared owner", 3, result)
  }

  @Test fun `INVOKEINTERFACE dispatches on the receiver too`() {
    val result = callArea(VdCircle(), ownerAtCallsite = shapeName, opcode = Opcodes.INVOKEINTERFACE) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      installNewFromBytecode(classBytes(circleName, shapeName, 3))
    }
    assertEquals(3, result)
  }

  // ── the routes that must not change ───────────────────────────────────

  /**
   * Inheritance (the receiver's class does not declare the method) is where the two semantics agree,
   * and it is what `InheritedInterpretedSuperAccessorDispatchTest` covers. Receiver-first resolution
   * must walk up to the same body, not fall out to ART.
   */
  @Test fun `an inherited method still resolves to the supertype body`() {
    val result = callArea(VdCircle(), ownerAtCallsite = shapeName) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      installNewFromBytecode(classBytes(circleName, shapeName, 0, declaresArea = false))
    }
    assertEquals(10, result)
  }

  /** The base receiver itself is unaffected: the receiver's class is the declared owner. */
  @Test fun `a base-class receiver still runs the base body`() {
    val result = callArea(VdShape(), ownerAtCallsite = shapeName) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      installNewFromBytecode(classBytes(circleName, shapeName, 3))
    }
    assertEquals(10, result)
  }

  /**
   * The receiver's class is not interp-resident (only the declared owner is). The receiver-rooted
   * lookup misses and the declared-owner walk must still run; dropping straight to the ART bridge
   * would be wrong, since ART holds the stale install-time body for a class the reload just
   * replaced.
   */
  @Test fun `a non-interp-resident receiver still falls back to the declared owner`() {
    val result = callArea(VdCircle(), ownerAtCallsite = shapeName) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      // VdCircle deliberately not registered.
    }
    assertEquals(10, result)
  }

  /**
   * INVOKESPECIAL's contract is declared-owner dispatch (`super.foo()` must run the super body even
   * though the receiver is the subclass). Resolution keys off the opcode precisely so this stays
   * put: a receiver-first rule applied here would break every `super` call in a reloaded class.
   */
  @Test fun `INVOKESPECIAL keeps declared-owner semantics`() {
    val result = callArea(VdCircle(), ownerAtCallsite = shapeName, opcode = Opcodes.INVOKESPECIAL) {
      installNewFromBytecode(classBytes(shapeName, "java/lang/Object", 10))
      installNewFromBytecode(classBytes(circleName, shapeName, 3))
    }
    assertEquals("super.area() must run VdShape's body, not the override", 10, result)
  }
}
