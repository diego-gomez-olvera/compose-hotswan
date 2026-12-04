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
import org.junit.Assert.assertNull
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * `HotSwanV2Server.handleReload`'s per-class request-key validation reads each class's internal name with the cheap
 * `ClassReader(bytes).className` form (a single `this_class` constant-pool index read, no ClassNode, no method
 * bodies), the same form the host uses (`HotReloadTask`, `ClassFileAsmUtils.readInternalName`), instead of
 * building a throwaway header-only [ClassNode] while `ClassTable.swapAndCollectComposableKeyDelta` parses the same
 * bytes in full a few lines later.
 *
 * That is only safe if `ClassReader(bytes).className` is byte-for-byte name-equivalent to a SKIP_CODE-ClassNode
 * `.name` across every class shape the reload pipeline pushes, and degrades to the same `null`-on-malformed
 * behaviour (the "ASM parse failed" Failed reply). This test pins both. If an ASM bump or refactor ever diverges the
 * two, this fails loudly instead of silently breaking the request-key match (which would reject every reload with a
 * spurious "internalName mismatch").
 */
class PeekClassNameEquivalenceTest {

  /** The header-only ClassNode path: build a ClassNode with SKIP_CODE and read `.name`. */
  private fun oldPeek(bytes: ByteArray): String? = try {
    val node = ClassNode().also {
      ClassReader(bytes).accept(it, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }
    node.name
  } catch (_: Exception) {
    null
  }

  /** The path `handleReload` uses. */
  private fun newPeek(bytes: ByteArray): String? =
    runCatching { ClassReader(bytes).className }.getOrNull()

  /**
   * Emit a real `.class` for [internalName] with [superName], an `<init>`, a `<clinit>`, and a non-trivial method
   * body, so both paths are exercised against bytes that actually carry code + a constant pool (not just a stub).
   */
  private fun classBytes(
    internalName: String,
    superName: String = "java/lang/Object",
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, superName, null)

    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "COUNT", "I", null, null).visitEnd()

    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitInsn(Opcodes.ICONST_3)
      visitFieldInsn(Opcodes.PUTSTATIC, internalName, "COUNT", "I")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "answer", "(I)I", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ILOAD, 0)
      visitIntInsn(Opcodes.BIPUSH, 42)
      visitInsn(Opcodes.IADD)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test fun `className matches old SKIP_CODE peek for a top-level facade class`() {
    val name = "com/example/feature/HomeScreenKt"
    val bytes = classBytes(name)
    assertEquals(name, oldPeek(bytes))
    assertEquals("new path must equal the old SKIP_CODE-ClassNode name", oldPeek(bytes), newPeek(bytes))
  }

  @Test fun `className matches old peek for a nested inner class`() {
    // `$`-bearing inner-class names are the common reload payload shape (lambda$N$M,
    // ComposableSingletons$FooKt$lambda-1, HomeUiState$Idle, ...).
    val name = "com/example/HomeUiState\$Idle"
    val bytes = classBytes(name)
    assertEquals(name, oldPeek(bytes))
    assertEquals(oldPeek(bytes), newPeek(bytes))
  }

  @Test fun `className matches old peek for a non-Object superclass`() {
    val name = "com/example/MyService"
    val bytes = classBytes(name, superName = "android/app/Service")
    assertEquals(name, oldPeek(bytes))
    assertEquals(oldPeek(bytes), newPeek(bytes))
  }

  @Test fun `both paths degrade to null on malformed bytes`() {
    // The handler relies on a `null` here producing the "ASM parse failed" Failed reply. Truncated or non-classfile
    // bytes must not throw out of the loop.
    val garbage = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0x00, 0x01, 0x02)
    assertNull(oldPeek(garbage))
    assertNull(newPeek(garbage))
    assertNull(newPeek(ByteArray(0)))
  }
}
