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
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode

class SwitchBootstrapsTypeSwitchTest {

  private companion object {
    const val OWNER = "com/example/SwitchHost"
    const val SWITCH_DESC = "(Ljava/lang/Object;I)I"

    val TYPE_SWITCH_BSM = Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/runtime/SwitchBootstraps",
      "typeSwitch",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
        "[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
      false,
    )
  }

  private class HostArtBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      "java/lang/String" -> String::class.java
      "java/lang/Number" -> Number::class.java
      "java/lang/Integer" -> Int::class.javaObjectType
      "java/lang/CharSequence" -> CharSequence::class.java
      "[Ljava/lang/String;" -> Array<String>::class.java
      "[I" -> IntArray::class.java
      else -> super.loadArtClass(internalName)
    }
  }

  private fun switchClass(vararg bsmArgs: Any): Pair<InterpretedClass, MethodNode> {
    val method = MethodNode(
      Opcodes.ASM9,
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "dispatch",
      SWITCH_DESC,
      null,
      null,
    ).apply {
      instructions = InsnList().apply {
        add(VarInsnNode(Opcodes.ALOAD, 0))
        add(VarInsnNode(Opcodes.ILOAD, 1))
        add(InvokeDynamicInsnNode("typeSwitch", SWITCH_DESC, TYPE_SWITCH_BSM, *bsmArgs))
        add(InsnNode(Opcodes.IRETURN))
      }
      tryCatchBlocks = mutableListOf()
      maxStack = 2
      maxLocals = 2
    }
    val cn = ClassNode().apply {
      version = Opcodes.V21
      access = Opcodes.ACC_PUBLIC
      name = OWNER
      superName = "java/lang/Object"
      methods.add(method)
    }
    return InterpretedClass(cn) to method
  }

  private fun runSwitch(
    target: Any?,
    restartIndex: Int,
    labels: Array<Any>,
    extraClasses: List<InterpretedClass> = emptyList(),
  ): Int {
    val (ic, method) = switchClass(*labels)
    val classTable = ClassTable().apply {
      installNew(ic)
      extraClasses.forEach { installNew(it) }
    }
    val interpreter = StackInterpreter(classTable, HostArtBridge())
    return interpreter.interpret(ic, method, arrayOf(target, restartIndex)) as Int
  }

  private fun interpretedClass(
    name: String,
    superName: String = "java/lang/Object",
    interfaces: List<String> = emptyList(),
  ): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V21
      access = Opcodes.ACC_PUBLIC
      this.name = name
      this.superName = superName
      this.interfaces.addAll(interfaces)
    }
    return InterpretedClass(cn)
  }

  @Test
  fun `matches ART types and respects restartIndex`() {
    val labels: Array<Any> = arrayOf(
      Type.getObjectType("java/lang/String"),
      Type.getObjectType("java/lang/CharSequence"),
      Type.getObjectType("java/lang/Number"),
    )

    assertEquals(0, runSwitch("hello", 0, labels))
    assertEquals(1, runSwitch("hello", 1, labels))
    assertEquals(3, runSwitch("hello", 2, labels))
    assertEquals(3, runSwitch("hello", 3, labels))
    assertEquals(2, runSwitch(42, 0, labels))
    assertEquals(3, runSwitch(Any(), 0, labels))
  }

  @Test
  fun `returns minus one for null target`() {
    val labels: Array<Any> = arrayOf(
      Type.getObjectType("java/lang/String"),
      Type.getObjectType("java/lang/Number"),
    )

    assertEquals(-1, runSwitch(null, 0, labels))
    assertEquals(-1, runSwitch(null, 2, labels))
  }

  @Test
  fun `throws IndexOutOfBoundsException for out of bounds restartIndex`() {
    val labels: Array<Any> = arrayOf(Type.getObjectType("java/lang/String"))

    for ((target, idx) in listOf("a" to -1, "a" to 2, null to -1, null to 2)) {
      try {
        runSwitch(target, idx, labels)
        fail("expected IndexOutOfBoundsException for target=$target, restartIndex=$idx")
      } catch (_: IndexOutOfBoundsException) {
        // expected
      }
    }
  }

  @Test
  fun `matches interpreted sealed hierarchy carriers`() {
    val resultIface = interpretedClass("com/example/Result")
    val successClass = interpretedClass("com/example/Result\$Success", interfaces = listOf("com/example/Result"))
    val failureClass = interpretedClass("com/example/Result\$Failure", interfaces = listOf("com/example/Result"))
    val extras = listOf(resultIface, successClass, failureClass)

    val labels: Array<Any> = arrayOf(
      Type.getObjectType("com/example/Result\$Failure"),
      Type.getObjectType("com/example/Result\$Success"),
      Type.getObjectType("com/example/Result"),
    )

    val success = InterpreterInstance(successClass)
    val failure = InterpreterInstance(failureClass)

    assertEquals(0, runSwitch(failure, 0, labels, extras))
    assertEquals(1, runSwitch(success, 0, labels, extras))
    assertEquals(2, runSwitch(success, 2, labels, extras))
  }

  @Test
  fun `matches array type labels`() {
    val labels: Array<Any> = arrayOf(
      Type.getType("[Ljava/lang/String;"),
      Type.getType("[I"),
    )

    assertEquals(0, runSwitch(arrayOf("x"), 0, labels))
    assertEquals(1, runSwitch(intArrayOf(1, 2), 0, labels))
    assertEquals(2, runSwitch("not an array", 0, labels))
  }

  @Test
  fun `matches String and Integer constant labels`() {
    val labels: Array<Any> = arrayOf(
      "alpha",
      42,
      Type.getObjectType("java/lang/String"),
    )

    assertEquals(0, runSwitch("alpha", 0, labels))
    assertEquals(2, runSwitch("alpha", 1, labels))
    assertEquals(2, runSwitch("beta", 0, labels))
    assertEquals(1, runSwitch(42, 0, labels))
    assertEquals(1, runSwitch(42.toByte(), 0, labels))
    assertEquals(1, runSwitch(42.toShort(), 0, labels))
    assertEquals(1, runSwitch(42.toChar(), 0, labels))
    assertEquals(3, runSwitch(99, 0, labels))
    // JDK 21's `SwitchBootstraps.typeSwitch` returns 1 for both: an Integer label matches any
    // Number by intValue().
    assertEquals(1, runSwitch(42L, 0, labels))
    assertEquals(1, runSwitch(42.9, 0, labels))
  }
}
