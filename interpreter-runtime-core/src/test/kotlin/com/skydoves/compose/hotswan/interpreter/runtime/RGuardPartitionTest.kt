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

/**
 * Per-class R-guard partition.
 *
 * A batch is not rejected as a whole because some classes reference R fields the install-time DEX lacks:
 *  - a mixed batch registers the R-clean classes and skips only the R-referencing ones;
 *  - a fully clean batch is untouched (`message==""`, same map instance), so the `Ok` wire form stays identical;
 *  - an all-R batch registers nothing but names every skipped class (an explicit signal, never a silent drop;
 *    skipped classes are not in `cleanClasses`, so they cannot crash on a missing R field).
 */
class RGuardPartitionTest {

  /** A class that does `GETSTATIC <owner>.<name> : I` once (named [internalName]). */
  private fun classRefingR(internalName: String, owner: String, name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "use", "()V", null, null)
    mv.visitCode()
    mv.visitFieldInsn(Opcodes.GETSTATIC, owner, name, "I")
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(1, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A class with no R reference (just an empty static method). */
  private fun cleanClass(internalName: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "use", "()V", null, null)
    mv.visitCode()
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  // Install-time DEX: `R$string.present` exists, `R$string.fresh` / `R$drawable.added` don't.
  private val artHasField: (String, String) -> Boolean = { owner, name ->
    owner == "com/x/R\$string" && name == "present"
  }

  @Test fun `fully clean batch is returned unchanged with empty message`() {
    val batch = linkedMapOf(
      "com/x/AKt" to cleanClass("com/x/AKt"),
      "com/x/BKt" to classRefingR("com/x/BKt", "com/x/R\$string", "present"), // present, so clean
    )
    val r = RGuardPartition.partition(batch) { o, n -> artHasField(o, n) }
    assertSame("clean batch must reuse the input map (zero-copy ⇒ wire-compatible Ok)", batch, r.cleanClasses)
    assertTrue(r.skippedClasses.isEmpty())
    assertTrue(r.missingFields.isEmpty())
    assertEquals("", r.message)
  }

  @Test fun `mixed batch registers clean and skips only the R-referencing class`() {
    val batch = linkedMapOf(
      "com/x/CleanKt" to cleanClass("com/x/CleanKt"),
      "com/x/FreshKt" to classRefingR("com/x/FreshKt", "com/x/R\$string", "fresh"), // missing
      "com/x/OkRefKt" to classRefingR("com/x/OkRefKt", "com/x/R\$string", "present"), // present
    )
    val r = RGuardPartition.partition(batch) { o, n -> artHasField(o, n) }
    assertEquals(setOf("com/x/CleanKt", "com/x/OkRefKt"), r.cleanClasses.keys)
    assertEquals(listOf("com/x/FreshKt"), r.skippedClasses)
    assertEquals(listOf("com/x/R\$string.fresh"), r.missingFields)
    assertTrue(r.message.contains("com/x/FreshKt"))
    assertTrue(r.message.contains("reinstall"))
  }

  @Test fun `all-R batch registers nothing but names every skipped class`() {
    val batch = linkedMapOf(
      "com/x/OneKt" to classRefingR("com/x/OneKt", "com/x/R\$string", "fresh"),
      "com/x/TwoKt" to classRefingR("com/x/TwoKt", "com/x/R\$drawable", "added"),
    )
    val r = RGuardPartition.partition(batch) { o, n -> artHasField(o, n) }
    assertTrue(r.cleanClasses.isEmpty())
    assertEquals(listOf("com/x/OneKt", "com/x/TwoKt"), r.skippedClasses)
    assertEquals(
      setOf("com/x/R\$string.fresh", "com/x/R\$drawable.added"),
      r.missingFields.toSet(),
    )
    assertTrue(r.message.contains("com/x/OneKt"))
    assertTrue(r.message.contains("com/x/TwoKt"))
  }

  @Test fun `request order is preserved in cleanClasses and skippedClasses`() {
    val batch = linkedMapOf(
      "com/x/Z1Kt" to classRefingR("com/x/Z1Kt", "com/x/R\$string", "fresh"),
      "com/x/A2Kt" to cleanClass("com/x/A2Kt"),
      "com/x/Kt" to classRefingR("com/x/Kt", "com/x/R\$string", "fresh"),
      "com/x/B4Kt" to cleanClass("com/x/B4Kt"),
    )
    val r = RGuardPartition.partition(batch) { o, n -> artHasField(o, n) }
    assertEquals(listOf("com/x/A2Kt", "com/x/B4Kt"), r.cleanClasses.keys.toList())
    assertEquals(listOf("com/x/Z1Kt", "com/x/Kt"), r.skippedClasses)
  }
}
