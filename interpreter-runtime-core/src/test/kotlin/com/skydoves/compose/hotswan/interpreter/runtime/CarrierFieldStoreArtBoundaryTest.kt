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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FieldNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.util.concurrent.Callable

/**
 * Issuetracker #49: interpreted code stores an anonymous object into a field of a class the app installed,
 * `callback = object : ComponentCallbacks { … }`. The object is a carrier (its class was stripped from the APK), and the
 * field is typed with the interface, so `Field.set` rejected the carrier itself. Through the real [ReflectionArtBridge]:
 * [PANEL] and [HOLDER] are defined by a loader standing in for the APK, and [CALLBACK] is not, as on a device.
 */
class CarrierFieldStoreArtBoundaryTest {

  private fun method(access: Int, name: String, desc: String, maxStack: Int, maxLocals: Int, body: InsnList.() -> Unit) =
    MethodNode(Opcodes.ASM9, access, name, desc, null, null).apply {
      instructions = InsnList().apply(body)
      tryCatchBlocks = mutableListOf()
      this.maxStack = maxStack
      this.maxLocals = maxLocals
    }

  private fun objectInit() = method(Opcodes.ACC_PUBLIC, "<init>", "()V", 1, 1) {
    add(VarInsnNode(Opcodes.ALOAD, 0))
    add(MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false))
    add(InsnNode(Opcodes.RETURN))
  }

  /** `static Object store(Panel panel)`: `panel.<field> = new Callback(); return panel.<field>`. */
  private fun store(name: String, field: String, desc: String) =
    method(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "(L$PANEL;)Ljava/lang/Object;", 3, 1) {
      add(VarInsnNode(Opcodes.ALOAD, 0))
      add(TypeInsnNode(Opcodes.NEW, CALLBACK))
      add(InsnNode(Opcodes.DUP))
      add(MethodInsnNode(Opcodes.INVOKESPECIAL, CALLBACK, "<init>", "()V", false))
      add(FieldInsnNode(Opcodes.PUTFIELD, PANEL, field, desc))
      add(VarInsnNode(Opcodes.ALOAD, 0))
      add(FieldInsnNode(Opcodes.GETFIELD, PANEL, field, desc))
      add(InsnNode(Opcodes.ARETURN))
    }

  private fun panel(withMethods: Boolean) = ClassNode().apply {
    version = Opcodes.V17
    access = Opcodes.ACC_PUBLIC
    name = PANEL
    superName = "java/lang/Object"
    fields.add(FieldNode(Opcodes.ACC_PRIVATE, TYPED, CALLABLE, null, null))
    fields.add(FieldNode(Opcodes.ACC_PRIVATE, ANY, OBJECT, null, null))
    methods.add(objectInit())
    if (withMethods) {
      methods.add(store("storeTyped", TYPED, CALLABLE))
      methods.add(store("storeAny", ANY, OBJECT))
      // `Holder.callback = new Callback()`, into a class the interpreter does not hold.
      methods.add(
        method(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "storeStatic", "()V", 2, 0) {
          add(TypeInsnNode(Opcodes.NEW, CALLBACK))
          add(InsnNode(Opcodes.DUP))
          add(MethodInsnNode(Opcodes.INVOKESPECIAL, CALLBACK, "<init>", "()V", false))
          add(FieldInsnNode(Opcodes.PUTSTATIC, HOLDER, TYPED, CALLABLE))
          add(InsnNode(Opcodes.RETURN))
        },
      )
    }
  }

  private fun holder() = ClassNode().apply {
    version = Opcodes.V17
    access = Opcodes.ACC_PUBLIC
    name = HOLDER
    superName = "java/lang/Object"
    fields.add(FieldNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, TYPED, CALLABLE, null, null))
  }

  /** The anonymous object: `Callable` whose `call()` answers [ANSWER]. */
  private fun callback() = ClassNode().apply {
    version = Opcodes.V17
    access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
    name = CALLBACK
    superName = "java/lang/Object"
    interfaces = mutableListOf("java/util/concurrent/Callable")
    methods.add(objectInit())
    methods.add(
      method(Opcodes.ACC_PUBLIC, "call", "()Ljava/lang/Object;", 1, 1) {
        add(LdcInsnNode(ANSWER))
        add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** The installed app: [PANEL] (fields and constructor only) and [HOLDER]. */
  private class AppLoader(panel: ByteArray, holder: ByteArray) : ClassLoader(AppLoader::class.java.classLoader) {
    val panel: Class<*> = defineClass(PANEL.replace('/', '.'), panel, 0, panel.size)
    val holder: Class<*> = defineClass(HOLDER.replace('/', '.'), holder, 0, holder.size)
  }

  private class Setup(val interpreter: StackInterpreter, val panelClass: InterpretedClass, val loader: AppLoader) {
    val panel: Any = loader.panel.getDeclaredConstructor().newInstance()

    fun run(name: String, desc: String, vararg args: Any?): Any? =
      interpreter.interpret(panelClass, panelClass.findDeclaredMethod(name + desc)!!, arrayOf(*args))

    fun fieldOf(target: Class<*>, receiver: Any?, name: String): Any? =
      target.getDeclaredField(name).apply { isAccessible = true }.get(receiver)
  }

  private fun setUp(): Setup {
    val bytes = { node: ClassNode -> ClassWriter(0).also { node.accept(it) }.toByteArray() }
    val loader = AppLoader(bytes(panel(withMethods = false)), bytes(holder()))
    val panelClass = InterpretedClass(panel(withMethods = true))
    val table = ClassTable().apply {
      installNew(panelClass)
      installNew(InterpretedClass(callback()))
    }
    return Setup(StackInterpreter(table, ReflectionArtBridge(loader)), panelClass, loader)
  }

  @Test fun `a carrier stored into an interface-typed field of an installed class crosses as its proxy`() {
    val s = setUp()
    val readBack = s.run("storeTyped", "(L$PANEL;)Ljava/lang/Object;", s.panel)
    val held = s.fieldOf(s.loader.panel, s.panel, TYPED)
    assertTrue("the field holds a real Callable: $held", held is Callable<*>)
    assertEquals("native code calling it reaches the interpreted body", ANSWER, (held as Callable<*>).call())
    assertSame("interpreted code reads back what the field holds", held, readBack)
    assertEquals(CALLBACK, InterpreterInstance.resolveInstance(held)!!.ic.internalName)
  }

  @Test fun `an Object field keeps the carrier itself, as before`() {
    val s = setUp()
    val readBack = s.run("storeAny", "(L$PANEL;)Ljava/lang/Object;", s.panel)
    val held = s.fieldOf(s.loader.panel, s.panel, ANY)
    assertTrue("unchanged: the carrier, not a proxy: $held", held is InterpreterInstance)
    assertSame(held, readBack)
  }

  @Test fun `a carrier stored into a static of a class the interpreter does not hold crosses as its proxy`() {
    val s = setUp()
    s.run("storeStatic", "()V")
    val held = s.fieldOf(s.loader.holder, null, TYPED)
    assertTrue("the static holds a real Callable: $held", held is Callable<*>)
    assertEquals(ANSWER, (held as Callable<*>).call())
  }

  private companion object {
    const val PANEL = "demo/Panel"
    const val HOLDER = "demo/Holder"
    const val CALLBACK = "demo/Panel\$register\$1"
    const val TYPED = "callback"
    const val ANY = "anything"
    const val CALLABLE = "Ljava/util/concurrent/Callable;"
    const val OBJECT = "Ljava/lang/Object;"
    const val ANSWER = "called"
  }
}
