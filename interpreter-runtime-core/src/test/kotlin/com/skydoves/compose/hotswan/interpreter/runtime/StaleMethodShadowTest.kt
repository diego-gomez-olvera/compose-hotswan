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
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * A method a push dropped does not answer a tolerant lookup for its successor.
 *
 * A swap merges the pushed methods into the running table and keeps the ones the push no longer declares, for a
 * caller that was not re-pushed. The two tolerant lookups behind [InterpretedClass.findDeclaredMethod] match a
 * call site's spelling against mangled names, and a mangle is exactly what an edit can change while the JVM
 * descriptor stays: `fun tint(): Color` edited to return `DpSize` (both a `long`) leaves `tint-0d7_KjU()J` beside
 * `tint-MYxV2XQ()J`, and the call site's `tint()J` fits both. Each body here returns a distinct constant, so the
 * answer names the body that was found.
 */
class StaleMethodShadowTest {

  private companion object {
    const val OWNER = "synth/TintKt"
  }

  /** `OWNER` declaring each `name + desc` of [methods], whose body returns the paired `long`. */
  private fun facade(vararg methods: Pair<String, Long>): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    for ((nameAndDesc, value) in methods) {
      val paren = nameAndDesc.indexOf('(')
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, nameAndDesc.substring(0, paren), nameAndDesc.substring(paren), null, null)
        .apply {
          visitCode()
          visitLdcInsn(value)
          visitInsn(Opcodes.LRETURN)
          visitMaxs(0, 0)
          visitEnd()
        }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** What `OWNER` answers for [lookup] after installing [first] and swapping in [second]: the found body's constant. */
  private fun resolved(first: ByteArray, second: ByteArray, lookup: String): Long? {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(first)
    }
    table.swapAndCollectComposableKeyDelta(second)
    return table.findInterpretedClass(OWNER)!!.findDeclaredMethod(lookup)?.let(::constantOf)
  }

  private fun constantOf(m: MethodNode): Long = (m.instructions.toArray().first { it is LdcInsnNode } as LdcInsnNode).cst as Long

  @Test
  fun `the call site's spelling reaches the body the last push declared, in either order`() {
    // `fun tint(): Color` edited to `fun tint(): DpSize`; the call site spells the top-level `tint()J`.
    assertEquals(222L, resolved(facade("tint-0d7_KjU()J" to 111L), facade("tint-MYxV2XQ()J" to 222L), "tint()J"))
    assertEquals(222L, resolved(facade("tint-MYxV2XQ()J" to 111L), facade("tint-0d7_KjU()J" to 222L), "tint()J"))
  }

  @Test
  fun `a method the last push dropped still answers a caller that names it`() {
    // The function was deleted; a caller that was not re-pushed keeps the body it had.
    assertEquals(111L, resolved(facade("tint-0d7_KjU()J" to 111L), facade("other()J" to 222L), "tint()J"))
  }

  @Test
  fun `a re-mangled name reaches the body the last push declared, in either order`() {
    // The mangle-suffix lookup: the call site's own hash (`8_81llA`) is neither copy's, and the descriptor is
    // identical, so counting the dropped copy would make the lookup refuse and the call run ART's stale body.
    assertEquals(222L, resolved(facade("glow-0d7_KjU(J)J" to 111L), facade("glow-MYxV2XQ(J)J" to 222L), "glow-8_81llA(J)J"))
    assertEquals(222L, resolved(facade("glow-MYxV2XQ(J)J" to 111L), facade("glow-0d7_KjU(J)J" to 222L), "glow-8_81llA(J)J"))
  }

  @Test
  fun `an exact key that names the dropped copy yields to the declared one`() {
    // `fun elevation(): Float` edited to return `Dp`: the call site still spells `elevation()F`, which is now the
    // dropped copy's exact key, and the declared copy is re-mangled.
    assertEquals(222L, resolvedJ(facadeJ("elevation()F" to 111L), facadeJ("elevation-qbOdLTo()F" to 222L), "elevation()F"))
  }

  @Test
  fun `an exact key of a dropped method still answers when nothing declared fits`() {
    assertEquals(111L, resolved(facade("tint()J" to 111L), facade("other()J" to 222L), "tint()J"))
  }

  /** [facade] for `()F` methods: each returns its paired value as a float. */
  private fun facadeJ(vararg methods: Pair<String, Long>): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    for ((nameAndDesc, value) in methods) {
      val paren = nameAndDesc.indexOf('(')
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, nameAndDesc.substring(0, paren), nameAndDesc.substring(paren), null, null)
        .apply {
          visitCode()
          visitLdcInsn(value.toFloat())
          visitInsn(Opcodes.FRETURN)
          visitMaxs(0, 0)
          visitEnd()
        }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun resolvedJ(first: ByteArray, second: ByteArray, lookup: String): Long? {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(first)
    }
    table.swapAndCollectComposableKeyDelta(second)
    return table.findInterpretedClass(OWNER)!!.findDeclaredMethod(lookup)
      ?.let { m -> ((m.instructions.toArray().first { it is LdcInsnNode } as LdcInsnNode).cst as Float).toLong() }
  }

  @Test
  fun `a deletion counts once, and a method added back counts as added`() {
    // The table keeps the dropped method, so measuring against it would mark every later push of the class as
    // removing it, sending each of those reloads down the whole-tree pass for the rest of the session.
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      installNewFromBytecode(facade("tint()J" to 1L, "gone()J" to 2L))
    }
    assertEquals(setOf("gone()J"), table.swapAndCollectComposableKeyDelta(facade("tint()J" to 3L)).codeRemovedMethods)
    assertEquals(emptySet<String>(), table.swapAndCollectComposableKeyDelta(facade("tint()J" to 4L)).codeRemovedMethods)
    assertEquals(setOf("gone()J"), table.swapAndCollectComposableKeyDelta(facade("tint()J" to 5L, "gone()J" to 6L)).codeAddedMethods)
  }

  @Test
  fun `two current copies with one base name and descriptor are still refused`() {
    // `fun f(c: Color)` and `fun f(u: ULong)` both erase to `f-<hash>(J)J`: there is no honest answer.
    val both = facade("glow-0d7_KjU(J)J" to 222L, "glow-MYxV2XQ(J)J" to 333L)
    assertNull(resolved(facade("glow-0d7_KjU(J)J" to 111L), both, "glow-8_81llA(J)J"))
  }
}
