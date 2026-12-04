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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * Runtime contract for polymorphic use of a brand-new class (the `CHECKCAST` in `StackInterpreter`).
 *
 * Repro shape: a brand-new `class HotswanProbeModel : ProbeNamed` used polymorphically
 * (`val n: ProbeNamed = model` compiles to `CHECKCAST ProbeNamed`). `ClassSplitter.buildInterpShell` builds the
 * `_INTERP` sibling interface-less (`superTypes = [anyType]`), so a renamed baseline taken as-is would have an
 * empty `interfaces[]`, `interpreterInstanceMatches` would walk an empty set, and `CHECKCAST`/`as` would throw.
 *
 * `BytecodeExtractorTask` calls `ClassFileAsmUtils.restoreUserInterfaces` to carry the source-level interface list
 * back onto the renamed sibling. This test pins the runtime end of that contract: an [InterpretedClass] whose
 * `interfaces` contains the interface (the shipped shape) passes the interpreter's real `CHECKCAST` op; the
 * interface-less shape fails it. The byte-level `restoreUserInterfaces` correctness lives in
 * `:interpreter-compiler-gradle`'s `RestoreUserInterfacesTest`.
 */
class RestoredInterfaceInstanceMatchTest {

  private val ifaceName = "com/x/ProbeNamed"
  private val modelName = "com/x/HotswanProbeModel"

  /** Pure type-marker interface, no methods (interfaces carry no `<init>`/vtable). */
  private fun interfaceClass(): InterpretedClass = InterpretedClass(
    ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT
      name = ifaceName
      superName = "java/lang/Object"
    },
  )

  /**
   * The brand-new model class as the interpreter sees it after `restoreUserInterfaces` ran: `extends Object` (the
   * super-accessor hazard keeps super = Object), `implements ProbeNamed`. [withInterface]=false is the
   * interface-stripped `_INTERP` sibling shape.
   */
  private fun modelClass(withInterface: Boolean): InterpretedClass = InterpretedClass(
    ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = modelName
      superName = "java/lang/Object"
      if (withInterface) interfaces = mutableListOf(ifaceName)
    },
  )

  /**
   * Build + run `static Object test(Object o) { return (ProbeNamed) o; }`. The arg is an [InterpreterInstance] of
   * [model] (a true interpreter-resident instance, the NEW + INVOKESPECIAL `<init>` case). Returns the coerced ref,
   * or rethrows the `CHECKCAST` `ClassCastException`.
   */
  private fun runCheckcast(model: InterpretedClass, iface: InterpretedClass): Any? {
    val (owner, method) = SyntheticBytecode.method(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
    ) {
      // body appended manually below (no checkcast in the Bb DSL)
    }
    method.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    method.instructions.add(TypeInsnNode(Opcodes.CHECKCAST, ifaceName))
    method.instructions.add(InsnNode(Opcodes.ARETURN))

    val classTable = ClassTable()
    classTable.installNew(owner)
    classTable.installNew(iface)
    classTable.installNew(model)
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    val inst = InterpreterInstance(model)
    return interpreter.interpret(owner, method, arrayOf<Any?>(inst))
  }

  @Test fun `restored interface — CHECKCAST to the interface succeeds, no CCE`() {
    val iface = interfaceClass()
    val model = modelClass(withInterface = true)
    val inst = runCheckcast(model, iface)
    // The coerced ref is the same InterpreterInstance (CHECKCAST is identity on success).
    assertTrue("expected an InterpreterInstance back", inst is InterpreterInstance)
    assertSame(modelName, (inst as InterpreterInstance).ic.internalName)
  }

  @Test fun `control — the interface-less shape throws CCE`() {
    // Shows the test exercises the failure: without the restored interface the very same CHECKCAST throws.
    try {
      runCheckcast(modelClass(withInterface = false), interfaceClass())
      fail("expected ClassCastException for the interface-less sibling shape")
    } catch (e: ClassCastException) {
      assertTrue(
        "CCE should name the interface target",
        e.message?.contains(ifaceName) == true,
      )
    }
  }

  @Test fun `null is pass-through (CHECKCAST null is always legal)`() {
    val (owner, method) = SyntheticBytecode.method(
      maxStack = 1,
      maxLocals = 1,
      returnDesc = "Ljava/lang/Object;",
      paramDescs = listOf("Ljava/lang/Object;"),
    ) {}
    method.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    method.instructions.add(TypeInsnNode(Opcodes.CHECKCAST, ifaceName))
    method.instructions.add(InsnNode(Opcodes.ARETURN))
    val classTable = ClassTable()
    classTable.installNew(owner)
    classTable.installNew(interfaceClass())
    val interpreter = StackInterpreter(classTable, StubArtBridge())
    assertSame(null, interpreter.interpret(owner, method, arrayOf<Any?>(null)))
  }
}
