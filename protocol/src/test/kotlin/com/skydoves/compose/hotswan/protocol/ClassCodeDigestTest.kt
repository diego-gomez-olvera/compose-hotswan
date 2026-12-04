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
package com.skydoves.compose.hotswan.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes

/**
 * [ClassCodeDigest] must not see where a class's lines sit and must see everything else: a digest that also missed a
 * code change would let the runtime keep running an installed class the user had edited.
 */
class ClassCodeDigestTest {

  /** One build of a class; the defaults are the installed one. */
  private data class Build(
    val line: Int = 10,
    val sourceFile: String = "App.kt",
    val smap: String? = null,
    val localName: String = "flag",
    val frame: Boolean = true,
    val parameterName: String? = null,
    val smapAnnotation: String? = null,
    val coroutineLine: Int? = null,
    val constant: String = "v1",
    val jump: Int = Opcodes.IFEQ,
    val extraField: Boolean = false,
    val finalClass: Boolean = true,
    val tag: String? = null,
  )

  private fun Build.bytes(): ByteArray {
    val cw = ClassWriter(0)
    val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER or (if (finalClass) Opcodes.ACC_FINAL else 0)
    cw.visit(Opcodes.V11, access, "org/app/Tab", null, "java/lang/Object", null)
    cw.visitSource(sourceFile, smap)
    smapAnnotation?.let { text ->
      cw.visitAnnotation("Lkotlin/jvm/internal/SourceDebugExtension;", false).apply {
        visitArray("value").apply {
          visit(null, text)
          visitEnd()
        }
        visitEnd()
      }
    }
    coroutineLine?.let { l ->
      cw.visitAnnotation("Lkotlin/coroutines/jvm/internal/DebugMetadata;", true).apply {
        visit("f", sourceFile)
        visit("l", intArrayOf(l))
        visitEnd()
      }
    }
    tag?.let { value ->
      cw.visitAnnotation("Lorg/app/Tag;", true).apply {
        visit("value", value)
        visitEnd()
      }
    }
    if (extraField) cw.visitField(Opcodes.ACC_PRIVATE, "added", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "label", "(Z)Ljava/lang/String;", null, null).apply {
      parameterName?.let { visitParameter(it, 0) }
      visitCode()
      val start = Label()
      val other = Label()
      val end = Label()
      visitLabel(start)
      visitLineNumber(line, start)
      visitVarInsn(Opcodes.ILOAD, 0)
      visitJumpInsn(jump, other)
      visitLdcInsn(constant)
      visitInsn(Opcodes.ARETURN)
      visitLabel(other)
      visitLineNumber(line + 1, other)
      if (frame) visitFrame(Opcodes.F_SAME, 0, null, 0, null)
      visitLdcInsn("other")
      visitInsn(Opcodes.ARETURN)
      visitLabel(end)
      visitLocalVariable(localName, "Z", null, start, end, 0)
      visitMaxs(1, 1)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun digest(build: Build): String = requireNotNull(ClassCodeDigest.of(build.bytes())) { "unreadable: $build" }

  private val installed = Build()

  @Test fun `debug information alone does not move the digest`() {
    val sameCode = mapOf(
      "line numbers" to installed.copy(line = 452),
      "source file" to installed.copy(sourceFile = "Moved.kt"),
      "SMAP attribute" to installed.copy(smap = "SMAP\nApp.kt\nKotlin\n*S Kotlin\n*F\n+ 1 App.kt\norg/app/Tab\n*L\n1#1,40:1\n*E\n"),
      "local variable names" to installed.copy(localName = "renamed"),
      "stack map frames" to installed.copy(frame = false),
      "method parameter names" to installed.copy(parameterName = "flag"),
      "Kotlin's SMAP annotation" to installed.copy(smapAnnotation = "SMAP\n*L\n1#1,452:1\n*E\n"),
      "a coroutine's DebugMetadata" to installed.copy(coroutineLine = 452),
    )
    for ((what, build) in sameCode) {
      assertNotEquals("the fixture itself must differ in $what", installed.bytes().toList(), build.bytes().toList())
      assertEquals("$what is debug information", digest(installed), digest(build))
    }
    // The two line-bearing annotations are dropped whatever lines they carry, not only when absent on one side.
    assertEquals(digest(installed.copy(smapAnnotation = "12")), digest(installed.copy(smapAnnotation = "452")))
    assertEquals(digest(installed.copy(coroutineLine = 12)), digest(installed.copy(coroutineLine = 452)))
  }

  @Test fun `any change to what the class executes or declares moves it`() {
    val changed = mapOf(
      "a constant" to installed.copy(constant = "v2"),
      "an instruction" to installed.copy(jump = Opcodes.IFNE),
      "a field" to installed.copy(extraField = true),
      "the class's access" to installed.copy(finalClass = false),
      "an annotation that carries no lines" to installed.copy(tag = "added"),
    )
    for ((what, build) in changed) {
      assertNotEquals("$what is code, not debug information", digest(installed), digest(build))
    }
    assertNotEquals(digest(installed.copy(tag = "a")), digest(installed.copy(tag = "b")))
  }

  @Test fun `the digest is the 64 hex characters the install index carries`() {
    // The runtime's index reader drops any line whose digest is not 64 characters long.
    assertTrue(digest(installed).matches(Regex("[0-9a-f]{64}")))
    val compiled = requireNotNull(javaClass.classLoader.getResourceAsStream("${ClassCodeDigest::class.java.name.replace('.', '/')}.class")).use { it.readBytes() }
    assertTrue("a class the Kotlin compiler wrote is read too", ClassCodeDigest.of(compiled)?.matches(Regex("[0-9a-f]{64}")) == true)
  }

  @Test fun `bytes ASM cannot read have no digest`() {
    assertNull(ClassCodeDigest.of(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 1)))
    assertNull(ClassCodeDigest.of(ByteArray(0)))
  }
}
