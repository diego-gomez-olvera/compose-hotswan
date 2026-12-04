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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * `ClassFileAsmUtils.restoreUserInterfaces` carries the user class's original
 * source-level interface list onto the renamed (`Foo_INTERP` → `Foo`) sibling,
 * whose `_INTERP` form was built interface-less by
 * `ClassSplitter.buildInterpShell` (`superTypes = [anyType]`).
 *
 * Without this, the shipped interpreter baseline for a brand-new class has an
 * empty `interfaces[]`, so at runtime `InterpretedClass.interfaces` is empty,
 * `interpreterInstanceMatches` walks an empty set, and `val n: Iface =
 * newClassInstance` / `CHECKCAST Iface` throws `ClassCastException`. These
 * tests pin the fix at the bytecode level; the runtime-side
 * `interpreterInstanceMatches` contract is covered by `:interpreter-runtime`'s
 * `RestoredInterfaceInstanceMatchTest`.
 */
class RestoreUserInterfacesTest {

  /** A minimal interface-less sibling (mirrors `buildInterpShell`'s output: super = Object). */
  private fun siblingBytes(name: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    // a no-arg ctor + a probe method body (so the class is non-trivial like a real sibling)
    val ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    ctor.visitCode()
    ctor.visitVarInsn(Opcodes.ALOAD, 0)
    ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
    ctor.visitInsn(Opcodes.RETURN)
    ctor.visitMaxs(1, 1)
    ctor.visitEnd()
    val m = cw.visitMethod(Opcodes.ACC_PUBLIC, "probeName", "()Ljava/lang/String;", null, null)
    m.visitCode()
    m.visitLdcInsn("hot")
    m.visitInsn(Opcodes.ARETURN)
    m.visitMaxs(1, 1)
    m.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `restores the source-level interface onto an interface-less sibling`() {
    val sibling = siblingBytes("com/x/HotswanProbeModel")
    assertEquals(emptyList<String>(), ClassFileAsmUtils.readInterfaces(sibling))

    val restored = ClassFileAsmUtils.restoreUserInterfaces(sibling, listOf("com/x/ProbeNamed"))

    assertEquals(listOf("com/x/ProbeNamed"), ClassFileAsmUtils.readInterfaces(restored))
    // Superclass is intentionally left as Object (super-accessor hazard unchanged).
    assertEquals("java/lang/Object", ClassFileAsmUtils.readSuperName(restored))
    // Method bodies survive the header round-trip (interpreter dispatches by name+desc).
    val cn = org.objectweb.asm.tree.ClassNode()
      .also { org.objectweb.asm.ClassReader(restored).accept(it, 0) }
    assertTrue(cn.methods.any { it.name == "probeName" && it.desc == "()Ljava/lang/String;" })
    assertTrue(cn.methods.any { it.name == "<init>" })
  }

  @Test fun `restores multiple interfaces preserving source order`() {
    val sibling = siblingBytes("com/x/Multi")
    val restored = ClassFileAsmUtils.restoreUserInterfaces(
      sibling,
      listOf("com/x/Alpha", "com/x/Beta", "com/x/Gamma"),
    )
    assertEquals(
      listOf("com/x/Alpha", "com/x/Beta", "com/x/Gamma"),
      ClassFileAsmUtils.readInterfaces(restored),
    )
  }

  @Test fun `empty interface list is a zero-cost identity (the common no-interface class)`() {
    val sibling = siblingBytes("com/x/Plain")
    val out = ClassFileAsmUtils.restoreUserInterfaces(sibling, emptyList())
    // Same reference: no round-trip, no surprise re-encoding for the 99% case.
    assertArrayEquals(sibling, out)
    assertTrue(sibling === out)
  }

  @Test fun `idempotent — already exactly present returns input unchanged`() {
    val sibling = siblingBytes("com/x/Already")
    val once = ClassFileAsmUtils.restoreUserInterfaces(sibling, listOf("com/x/Marker"))
    val twice = ClassFileAsmUtils.restoreUserInterfaces(once, listOf("com/x/Marker"))
    // Second application is a no-op (order-insensitive equality short-circuit).
    assertTrue(once === twice)
    assertEquals(listOf("com/x/Marker"), ClassFileAsmUtils.readInterfaces(twice))
  }

  @Test fun `unions rather than replaces if the sibling already carries an interface`() {
    // Build a sibling that (hypothetically) already declares one interface; the
    // source-level set adds another. Union keeps both (strictly safe vs. replace).
    val cw = ClassWriter(0)
    cw.visit(
      Opcodes.V17,
      Opcodes.ACC_PUBLIC,
      "com/x/Pre",
      null,
      "java/lang/Object",
      arrayOf("com/x/SiblingSide"),
    )
    cw.visitEnd()
    val restored = ClassFileAsmUtils.restoreUserInterfaces(
      cw.toByteArray(),
      listOf("com/x/SourceSide"),
    )
    assertEquals(
      setOf("com/x/SiblingSide", "com/x/SourceSide"),
      ClassFileAsmUtils.readInterfaces(restored).toSet(),
    )
  }
}
