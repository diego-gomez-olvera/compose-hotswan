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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * A kept `_INTERP`-nested class (one extending a library class, kept in the DEX by [HotswanClassTransformTask]) runs
 * its own bytecode when ART code calls it, and its calls into the sibling are renamed onto the user class:
 *
 * ```kotlin
 * class Loader {
 *   fun load(onResult: (String) -> Unit) {
 *     fun deliver(value: String) = onResult(value)
 *     Timer().schedule(object : TimerTask() { override fun run() = deliver("Hello") }, 0)
 *   }
 * }
 * ```
 *
 * `Loader$_INTERP$load$1.run` calls `Loader.access$load$deliver`, which only the sibling declares: the user class
 * holds the twin's `access$load_hotswanCompiled$deliver`. Without a stub on `Loader`, `run` threw
 * `NoSuchMethodError` the first time a `Timer` ran it.
 */
class KeptInterpClassOwnerStubTest {

  @get:Rule val tmp = TemporaryFolder()

  private companion object {
    const val PKG = "com/example"
    const val OWNER = "$PKG/Loader"
    const val SIBLING = "$PKG/Loader_INTERP"
    const val NESTED = "$PKG/Loader_INTERP\$load\$1"
    const val KEPT = "$PKG/Loader\$_INTERP\$load\$1"
    const val BASE = "java/util/TimerTask"
    const val DELIVER_DESC = "(Lkotlin/jvm/functions/Function1;Ljava/lang/String;)V"
    const val ACCESSOR = "access\$load\$deliver$DELIVER_DESC"
    const val TWIN_ACCESSOR = "access\$load_hotswanCompiled\$deliver$DELIVER_DESC"
    const val SYNTHETIC_STATIC = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL or Opcodes.ACC_SYNTHETIC
  }

  private fun classBytes(name: String, superName: String, vararg methods: MethodNode): ByteArray {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER
      this.name = name
      this.superName = superName
    }
    methods.forEach { cn.methods.add(it) }
    return ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray()
  }

  /** A static `(Function1, String)V` that returns at once. */
  private fun staticMethod(nameAndDesc: String, access: Int = SYNTHETIC_STATIC): MethodNode {
    val paren = nameAndDesc.indexOf('(')
    return MethodNode(access, nameAndDesc.substring(0, paren), nameAndDesc.substring(paren), null, null).apply {
      instructions.add(InsnNode(Opcodes.RETURN))
      maxLocals = 2
    }
  }

  /** `run()` calling `Loader_INTERP.<call>(null, "Hello")`, as kotlinc emits it into the sibling's nested class. */
  private fun runCalling(owner: String, call: String): MethodNode {
    val paren = call.indexOf('(')
    return MethodNode(Opcodes.ACC_PUBLIC, "run", "()V", null, null).apply {
      instructions.add(InsnNode(Opcodes.ACONST_NULL))
      instructions.add(LdcInsnNode("Hello"))
      instructions.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, call.substring(0, paren), call.substring(paren), false))
      instructions.add(InsnNode(Opcodes.RETURN))
      maxStack = 2
      maxLocals = 1
    }
  }

  private fun constructor(superName: String): MethodNode = MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
    instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false))
    instructions.add(InsnNode(Opcodes.RETURN))
    maxStack = 1
    maxLocals = 1
  }

  private fun transform(classes: Map<String, ByteArray>): Map<String, ClassNode> {
    val input = tmp.newFolder("classes")
    for ((name, bytes) in classes) input.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("project")).build()
    val out = File(tmp.root, "out.jar")
    val task = project.tasks.register("transformDebugHotswanClasses", HotswanClassTransformTask::class.java).get()
    task.inputJars.set(emptyList())
    task.inputDirs.add(project.layout.dir(project.provider { input }).get())
    task.dispatchRewriteEnabled.set(true)
    task.outputJar.set(out)
    task.transform()
    return JarFile(out).use { jar ->
      jar.entries().toList().filter { it.name.endsWith(".class") }.associate { e ->
        e.name.removeSuffix(".class") to ClassNode().also { ClassReader(jar.getInputStream(e).readBytes()).accept(it, 0) }
      }
    }
  }

  private fun ClassNode.method(nameAndDesc: String): MethodNode? = methods.firstOrNull { it.name + it.desc == nameAndDesc }

  private fun loaderShapes(siblingAccessorAccess: Int = SYNTHETIC_STATIC): Map<String, ByteArray> = mapOf(
    OWNER to classBytes(OWNER, "java/lang/Object", constructor("java/lang/Object"), staticMethod(TWIN_ACCESSOR)),
    SIBLING to classBytes(SIBLING, "java/lang/Object", staticMethod(ACCESSOR, siblingAccessorAccess)),
    NESTED to classBytes(NESTED, BASE, constructor(BASE), runCalling(SIBLING, ACCESSOR)),
  )

  @Test fun `a sibling-only static the kept class calls gets a dispatch stub on the user class`() {
    val out = transform(loaderShapes())

    val kept = out[KEPT]
    assertNotNull("the nested class extends a library class, so it is kept", kept)
    val call = kept!!.method("run()V")!!.instructions.filterIsInstance<MethodInsnNode>().single()
    assertEquals("the kept class calls the user class after the rename", OWNER, call.owner)

    val stub = out.getValue(OWNER).method(ACCESSOR)
    assertNotNull("Loader must declare the method the kept class calls", stub)
    assertEquals(SYNTHETIC_STATIC, stub!!.access)
    val insns = stub.instructions.toList()
    assertEquals(listOf(OWNER, ACCESSOR), insns.filterIsInstance<LdcInsnNode>().map { it.cst })
    val dispatch = insns.filterIsInstance<MethodInsnNode>().single()
    assertEquals(ClassFileAsmUtils.INTERPRETER_OWNER, dispatch.owner)
    assertEquals("dispatch", dispatch.name)

    assertNotNull("the twin's accessor stays", out.getValue(OWNER).method(TWIN_ACCESSOR))
    assertFalse("the sibling is still stripped", SIBLING in out)
  }

  @Test fun `a static the user class already declares is left alone`() {
    val classes = loaderShapes().toMutableMap()
    classes[OWNER] = classBytes(OWNER, "java/lang/Object", constructor("java/lang/Object"), staticMethod(ACCESSOR))
    val out = transform(classes)

    val declared = out.getValue(OWNER).methods.filter { it.name + it.desc == ACCESSOR }
    assertEquals(1, declared.size)
    assertTrue(
      "the user class's own body is kept",
      declared.single().instructions.toList().none { it is MethodInsnNode && it.name == "dispatch" },
    )
  }

  @Test fun `a call the sibling does not declare as static gets no stub`() {
    val out = transform(loaderShapes(siblingAccessorAccess = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL))
    assertEquals(null, out.getValue(OWNER).method(ACCESSOR))
  }

  /** The output jar's raw entry bytes for [classes] packed into one input jar in the map's iteration order. */
  private fun transformJar(classes: Map<String, ByteArray>): Map<String, ByteArray> {
    val dir = tmp.newFolder()
    val input = dir.resolve("in.jar")
    JarOutputStream(input.outputStream()).use { jos ->
      for ((name, bytes) in classes) {
        jos.putNextEntry(JarEntry("$name.class"))
        jos.write(bytes)
        jos.closeEntry()
      }
    }
    val project = ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
    val out = dir.resolve("out.jar")
    val task = project.tasks.register("transformDebugHotswanClasses", HotswanClassTransformTask::class.java).get()
    task.inputJars.add(project.layout.file(project.provider { input }))
    task.inputDirs.set(emptyList())
    task.dispatchRewriteEnabled.set(true)
    task.outputJar.set(out)
    task.transform()
    return JarFile(out).use { jar ->
      jar.entries().toList().associate { it.name.removeSuffix(".class") to jar.getInputStream(it).readBytes() }
    }
  }

  @Test fun `the stubs do not depend on the order the inputs list the kept classes in`() {
    val other = "access\$load\$other$DELIVER_DESC"
    val otherNested = "$PKG/Loader_INTERP\$load\$2"
    val classes = mapOf(
      OWNER to classBytes(OWNER, "java/lang/Object", constructor("java/lang/Object"), staticMethod(TWIN_ACCESSOR)),
      SIBLING to classBytes(SIBLING, "java/lang/Object", staticMethod(ACCESSOR), staticMethod(other)),
      NESTED to classBytes(NESTED, BASE, constructor(BASE), runCalling(SIBLING, ACCESSOR)),
      otherNested to classBytes(otherNested, BASE, constructor(BASE), runCalling(SIBLING, other)),
    )
    fun ownerBytes(order: List<String>) = transformJar(order.associateWith { classes.getValue(it) }).getValue(OWNER)

    val first = ownerBytes(listOf(OWNER, SIBLING, NESTED, otherNested))
    val owner = ClassNode().also { ClassReader(first).accept(it, 0) }
    assertNotNull("the stub for the first kept class's call", owner.method(ACCESSOR))
    assertNotNull("the stub for the second kept class's call", owner.method(other))
    assertArrayEquals(first, ownerBytes(listOf(OWNER, SIBLING, otherNested, NESTED)))
  }
}
