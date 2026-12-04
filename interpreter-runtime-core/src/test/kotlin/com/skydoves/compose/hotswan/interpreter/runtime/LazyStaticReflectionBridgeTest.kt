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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * [LazyStaticArtWriteThroughTest] through the real [ReflectionArtBridge]: the static lives in a class this JVM loaded, and
 * the write is a `Field.set`, with its type and access checks.
 */
class LazyStaticReflectionBridgeTest {

  private fun method(name: String, body: InsnList, maxStack: Int) =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
      instructions = body
      tryCatchBlocks = mutableListOf()
      this.maxStack = maxStack
      maxLocals = 0
    }

  /** `ComposableSingletons`-shaped: [LAZY] filled by its getter, [TYPED] an `Integer` that a reload writes a `String` to. */
  private fun ownerNode(): ClassNode {
    val done = LabelNode()
    val lazy = method(
      "getLazy",
      InsnList().apply {
        add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, LAZY, "Ljava/lang/Object;"))
        add(JumpInsnNode(Opcodes.IFNONNULL, done))
        add(InsnNode(Opcodes.ICONST_1))
        add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT))
        add(FieldInsnNode(Opcodes.PUTSTATIC, OWNER, LAZY, "Ljava/lang/Object;"))
        add(done)
        add(FrameNode(Opcodes.F_SAME, 0, null, 0, null))
        add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, LAZY, "Ljava/lang/Object;"))
        add(InsnNode(Opcodes.ARETURN))
      },
      maxStack = 1,
    )
    val retyped = method(
      "writeString",
      InsnList().apply {
        add(LdcInsnNode("not an Integer"))
        add(FieldInsnNode(Opcodes.PUTSTATIC, OWNER, TYPED, "Ljava/lang/Integer;"))
        add(FieldInsnNode(Opcodes.GETSTATIC, OWNER, TYPED, "Ljava/lang/Integer;"))
        add(InsnNode(Opcodes.ARETURN))
      },
      maxStack = 1,
    )
    return ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = OWNER
      superName = "java/lang/Object"
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, LAZY, "Ljava/lang/Object;", null, null))
      fields.add(FieldNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, TYPED, "Ljava/lang/Integer;", null, null))
      methods.add(lazy)
      methods.add(retyped)
    }
  }

  /** Defines [OWNER] in a fresh loader: the installed app's copy of the class. */
  private class AppLoader(bytes: ByteArray) : ClassLoader(AppLoader::class.java.classLoader) {
    val owner: Class<*> = defineClass(OWNER.replace('/', '.'), bytes, 0, bytes.size)
  }

  private fun setUp(): Triple<StackInterpreter, InterpretedClass, AppLoader> {
    val node = ownerNode()
    // The installed class carries the fields only: `writeString` stands for a reloaded body, which the JVM verifier would
    // reject in a class it loads (the String does not fit the Integer field).
    val installed = ownerNode().apply { methods.clear() }
    val bytes = ClassWriter(0).also { installed.accept(it) }.toByteArray()
    val loader = AppLoader(bytes)
    val ct = ClassTable()
    val ic = InterpretedClass(node)
    ct.installNew(ic)
    return Triple(StackInterpreter(ct, ReflectionArtBridge(loader)), ic, loader)
  }

  private fun staticOf(loader: AppLoader, name: String): Any? =
    loader.owner.getDeclaredField(name).apply { isAccessible = true }.get(null)

  @Test
  fun `the lazy getter's write is a Field set on the installed class`() {
    val (si, ic, loader) = setUp()
    val getter = ic.findDeclaredMethod("getLazy()Ljava/lang/Object;")!!
    val first = si.interpret(ic, getter, emptyArray())
    assertNotNull(first)
    assertSame("the installed class's own field holds it", first, staticOf(loader, LAZY))
    assertSame(first, si.interpret(ic, getter, emptyArray()))
  }

  @Test
  fun `a value the installed field cannot hold stays readable through the interpreter`() {
    val (si, ic, loader) = setUp()
    val writer = ic.findDeclaredMethod("writeString()Ljava/lang/Object;")!!
    assertEquals("no crash; the interpreter reads back what it wrote", "not an Integer", si.interpret(ic, writer, emptyArray()))
    assertNull("the installed field keeps its own value", staticOf(loader, TYPED))
    assertEquals("and keeps doing so", "not an Integer", si.interpret(ic, writer, emptyArray()))
  }

  private companion object {
    const val OWNER = "demo/RealSingletons"
    const val LAZY = "lambda\$1"
    const val TYPED = "count"
  }
}
