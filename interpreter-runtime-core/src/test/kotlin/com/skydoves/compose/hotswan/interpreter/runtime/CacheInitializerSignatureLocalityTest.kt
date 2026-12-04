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
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * A `remember{}` initializer's signature must depend only on the initializer, never on where it
 * happens to sit in the enclosing method.
 *
 * `ClassTable.cacheInitializerSignatures` hashes the instruction window between each
 * `Composer.rememberedValue()` and its `Composer.updateRememberedValue(…)`. Method-global numbers
 * (label ordinals indexed across the whole method, local-variable slot indices) must stay out of
 * that hash: both renumber whenever anything earlier in the enclosing `@Composable` changes, so an
 * initializer with byte-for-byte identical instructions would hash differently,
 * `diffCacheInitializers` would flag it, `StackInterpreter.hotReloadCacheReinit` would re-run it, and
 * the user's `remember{}` state would be lost to an edit that touched none of it.
 *
 * This bites on the first edit after an install: kotlinc emits a different `$dirty`/defaults
 * prologue for a full compile than for an incremental one (an extra `Composer.changed` vs
 * `changedInstance` branch, so two extra labels), so that edit always compares full-build bytes
 * against incremental bytes.
 *
 * The two halves pinned here are a discriminating pair, and both must hold:
 *  - noise (prologue labels/slots renumbered) ⇒ **not** flagged;
 *  - a genuinely edited initializer ⇒ **still** flagged, so later reloads re-run exactly the
 *    edited `remember` initializers.
 */
class CacheInitializerSignatureLocalityTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val STATE_KT = "androidx/compose/runtime/SnapshotStateKt"
  }

  /**
   * `@Composable`-shaped keyless method carrying two `Composer.cache` lowerings, i.e. the exact
   * `rememberedValue() === Empty → init(); updateRememberedValue(v)` expansion kotlinc emits.
   *
   * @param prologueLabels how many extra labels the `$dirty`/defaults prologue emits before the
   *   first cache window. This is the noise axis: kotlinc emits 2 more of them for an incremental
   *   compile than for a full one, which shifts every global label ordinal.
   * @param slotBase base local-variable slot for the cache temporaries. The other noise axis: one
   *   added `val` earlier in the body renumbers every later slot.
   * @param firstInit the first initializer's constant: the semantic axis. Changing it is a real
   *   `remember { mutableStateOf("X" → "Y") }` edit and must still be detected.
   * @param firstInitCallee the first initializer's factory method: the other semantic axis.
   * @param firstInitTemplate when set, the first initializer builds its value from a string template with this
   *   recipe (`remember { mutableStateOf("Stop $id") }`), whose text lives only in the invokedynamic's arguments.
   */
  private fun screen(
    prologueLabels: Int = 0,
    slotBase: Int = 4,
    firstInit: String = "R1A",
    firstInitCallee: String = "mutableStateOf",
    firstInitTemplate: String? = null,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(L$COMPOSER;)V", null, null)
    mv.visitCode()
    // ── prologue: the `$dirty` bit computation. Pure noise for a cache initializer. ──
    repeat(prologueLabels) {
      val l = Label()
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitJumpInsn(Opcodes.IFNULL, l)
      mv.visitLabel(l)
    }
    cacheWindow(mv, slot = slotBase) {
      if (firstInitTemplate != null) {
        mv.visitLdcInsn(firstInit)
        mv.visitInvokeDynamicInsn(
          "makeConcatWithConstants",
          "(Ljava/lang/String;)Ljava/lang/String;",
          org.objectweb.asm.Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/StringConcatFactory",
            "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
              "Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            false,
          ),
          firstInitTemplate,
        )
      } else {
        mv.visitLdcInsn(firstInit)
      }
      mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        STATE_KT,
        firstInitCallee,
        "(Ljava/lang/Object;)Landroidx/compose/runtime/MutableState;",
        false,
      )
    }
    cacheWindow(mv, slot = slotBase + 2) {
      mv.visitIntInsn(Opcodes.BIPUSH, 42)
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * One `Composer.cache` expansion. [init] leaves the fresh value on the stack. The `IF_ACMPNE`
   * target sits after `updateRememberedValue`, i.e. outside the hashed window: the real shape, and
   * the one whose global ordinal must not leak into the signature.
   */
  private fun cacheWindow(mv: MethodVisitor, slot: Int, init: () -> Unit) {
    val skip = Label()
    val inWindow = Label()
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
    // ── window starts here ──
    mv.visitVarInsn(Opcodes.ASTORE, slot)
    mv.visitLabel(inWindow) // a label inside the window: exercises the LabelNode branch too
    mv.visitVarInsn(Opcodes.ALOAD, slot)
    mv.visitFieldInsn(Opcodes.GETSTATIC, COMPOSER, "Companion", "L$COMPOSER\$Companion;")
    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "$COMPOSER\$Companion", "getEmpty", "()Ljava/lang/Object;", false)
    mv.visitJumpInsn(Opcodes.IF_ACMPNE, skip)
    init()
    mv.visitVarInsn(Opcodes.ASTORE, slot + 1)
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitVarInsn(Opcodes.ALOAD, slot + 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
    // ── window ends here ──
    mv.visitLabel(skip)
  }

  /** Ordinals the table reports for `OWNER` after swapping [before] out for [after]. */
  private fun changedOrdinals(before: ByteArray, after: ByteArray): Set<Int> {
    val table = ClassTable()
    table.swapAndCollectComposableKeyDelta(before)
    return table.swapAndCollectComposableKeyDelta(after).changedCacheOrdinals[OWNER] ?: emptySet()
  }

  // ── noise must not re-init anything ───────────────────────────────────────

  @Test
  fun `prologue label shift alone re-inits nothing`() {
    // The first-edit case: full-build baseline vs incremental push. The initializer windows are
    // instruction-identical; only the method-global label ordinals moved.
    assertEquals(
      "a label renumbering outside the initializer must not re-init any remember{} slot",
      emptySet<Int>(),
      changedOrdinals(screen(prologueLabels = 0), screen(prologueLabels = 2)),
    )
  }

  @Test
  fun `local slot renumbering alone re-inits nothing`() {
    // One added `val` earlier in the body shifts every later slot index by one.
    assertEquals(
      "a local-slot renumbering outside the initializer must not re-init any remember{} slot",
      emptySet<Int>(),
      changedOrdinals(screen(slotBase = 4), screen(slotBase = 5)),
    )
  }

  @Test
  fun `label and slot shift together re-init nothing`() {
    assertEquals(
      "both noise axes at once must still preserve every slot",
      emptySet<Int>(),
      changedOrdinals(screen(prologueLabels = 0, slotBase = 4), screen(prologueLabels = 3, slotBase = 6)),
    )
  }

  // ── a real initializer edit is still re-run ────────────────────────────────

  @Test
  fun `a changed initializer constant is still flagged`() {
    assertEquals(
      "remember { mutableStateOf(\"R1A\" -> \"R2B\") } must still re-run its factory",
      setOf(0),
      changedOrdinals(screen(firstInit = "R1A"), screen(firstInit = "R2B")),
    )
  }

  @Test
  fun `a changed string template in an initializer is flagged`() {
    // A template's text lives only in the invokedynamic's bootstrap arguments; a signature that hashed the instruction
    // without them would re-run nothing here and keep the old remembered string.
    assertEquals(
      "remember { mutableStateOf(\"Stop \$id\" -> \"Stop no. \$id\") } must re-run its factory",
      setOf(0),
      changedOrdinals(screen(firstInitTemplate = "Stop \u0001"), screen(firstInitTemplate = "Stop no. \u0001")),
    )
  }

  @Test
  fun `a changed initializer callee is still flagged`() {
    assertEquals(
      "a different factory method in the initializer must still re-run it",
      setOf(0),
      changedOrdinals(screen(firstInitCallee = "mutableStateOf"), screen(firstInitCallee = "derivedStateOf")),
    )
  }

  @Test
  fun `a real edit is still flagged THROUGH the noise, and only that ordinal`() {
    // The combination that actually reaches a user: the first edit after an install changes an
    // initializer and crosses the full-build/incremental prologue boundary. Exactly one slot must
    // re-init (the edited one), and the untouched sibling must survive.
    assertEquals(
      "the edited ordinal must still be flagged, and only it, even when the prologue renumbered",
      setOf(0),
      changedOrdinals(
        screen(prologueLabels = 0, slotBase = 4, firstInit = "R1A"),
        screen(prologueLabels = 2, slotBase = 5, firstInit = "R2B"),
      ),
    )
  }

  @Test
  fun `identical bytecode re-inits nothing`() {
    assertEquals(
      "a no-op reload must never re-init a slot",
      emptySet<Int>(),
      changedOrdinals(screen(), screen()),
    )
  }
}
