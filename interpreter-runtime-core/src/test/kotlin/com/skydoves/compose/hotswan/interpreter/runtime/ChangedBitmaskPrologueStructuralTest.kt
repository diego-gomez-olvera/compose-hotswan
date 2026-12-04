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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * The `$changed`-bitmask prologue is not group structure.
 *
 * `ClassTable.composeStructureFingerprint` decides `structuralKeys`, and a structural verdict makes
 * `HotSwanV2Server` call `invalidateGroupsWithKey`, which bashes the group key and re-creates the
 * group and everything under it. The `Composer.changed` / `Composer.changedInstance` calls of the
 * parameter-comparison prologue (which the Compose compiler opens every restart-group composable
 * with) must not feed that hash. How many of them it emits, and which overload, follows the
 * parameter type's stability resolution at that compilation, not the source: recompiling one file
 * incrementally falls back to the runtime-`$stable` shape and emits an extra
 * `Composer.changed(Object)Z` beside the `changedInstance` a whole-module compile produces from the
 * identical source. (`CacheInitializerSignatureLocalityTest` covers the same skew where it
 * renumbers labels.) Hashing the prologue makes untouched composables look structural, so a
 * one-literal edit re-creates large parts of the composition and the screen keeps the old text.
 *
 * Three properties are pinned, and together they discriminate: the second keeps the exclusion from
 * dropping edits, the third keeps it from becoming a hole.
 *  1. prologue-only skew: not structural;
 *  2. but still body-changed, so the edit is not silently dropped: it takes the mild,
 *     state-preserving `invalidateAllPreservingState` path instead of the group-bashing one;
 *  3. a genuinely added composable call: still structural. Under-detection here means a structural
 *     edit composed against a stale slot layout, which is worse.
 */
class ChangedBitmaskPrologueStructuralTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val KEY = 704217

    /** Binary-retention, so it lands in `invisibleAnnotations` exactly as kotlinc emits it. */
    const val FUNCTION_KEY_META = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
  }

  /**
   * A restart-group `@Composable` in the shape kotlinc emits: `startRestartGroup`, the `$changed`
   * prologue, a body, `endRestartGroup`.
   *
   * @param paramComparisons which prologue comparison calls to emit. `changedInstance` alone is what
   *   a whole-module compile produces for this shape; `changedInstance` + `changed` is what the same
   *   source produces when only this file is recompiled. The noise axis.
   * @param extraChildCall when non-null, an additional child `@Composable` call site in the body,
   *   i.e. a real structural edit (`+ Spacer()`). The semantic axis.
   * @param literal the body's string constant: a body-only edit; must never be structural.
   */
  private fun screen(
    paramComparisons: List<String> = listOf("changedInstance"),
    extraChildCall: String? = null,
    literal: String = "hello",
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "Screen",
      "(Ljava/lang/String;L$COMPOSER;I)V",
      null,
      null,
    )
    mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
      visit("key", KEY)
      visitEnd()
    }
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(KEY)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
    // ── the `$changed` bitmask prologue: pure compile-mode noise ──
    for (call in paramComparisons) {
      val skip = Label()
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, call, "(Ljava/lang/Object;)Z", true)
      mv.visitJumpInsn(Opcodes.IFEQ, skip)
      mv.visitLabel(skip)
    }
    // ── body ──
    mv.visitLdcInsn(literal)
    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/TextKt", "Text", "(Ljava/lang/String;)V", false)
    if (extraChildCall != null) {
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/TextKt", extraChildCall, "()V", false)
    }
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A table holding [first] as the already-installed baseline, then the delta of swapping [second]. */
  private fun swapDelta(first: ByteArray, second: ByteArray): ClassTable.ComposableKeyDelta {
    val table = ClassTable().apply { setArtClassProbe { _ -> false } }
    table.swapAndCollectComposableKeyDelta(first)
    return table.swapAndCollectComposableKeyDelta(second)
  }

  @Test
  fun `an extra Composer changed in the prologue is NOT a structural change`() {
    val delta = swapDelta(
      screen(paramComparisons = listOf("changedInstance")),
      screen(paramComparisons = listOf("changedInstance", "changed")),
    )
    assertFalse(
      "the `\$changed` prologue is not group structure — bashing the group key here re-creates " +
        "every group under it and leaves the screen stale",
      KEY in delta.structuralKeys,
    )
  }

  @Test
  fun `the prologue skew is still reported as a body change, so nothing is silently dropped`() {
    // Deliberately a prologue-only difference (same literal, same call sites). Demoting the verdict
    // from structural to body-only must not become silence: `methodBodyFingerprint` keeps
    // hashing these calls precisely so this push still triggers the mild, state-preserving
    // `invalidateAllPreservingState` re-run. Under-detection is the worse failure of the two.
    val delta = swapDelta(
      screen(paramComparisons = listOf("changedInstance")),
      screen(paramComparisons = listOf("changedInstance", "changed")),
    )
    assertTrue(
      "demoting to body-only must still recompose — the state-preserving path, not silence",
      KEY in delta.bodyChangedKeys,
    )
  }

  @Test
  fun `a real added composable call is STILL structural, prologue skew or not`() {
    val delta = swapDelta(
      screen(paramComparisons = listOf("changedInstance")),
      screen(paramComparisons = listOf("changedInstance", "changed"), extraChildCall = "Spacer"),
    )
    assertTrue(
      "an added child call shifts the group layout — it must still re-create the group",
      KEY in delta.structuralKeys,
    )
  }

  @Test
  fun `a body-only literal edit stays non-structural`() {
    val delta = swapDelta(screen(literal = "hello"), screen(literal = "goodbye"))
    assertFalse(KEY in delta.structuralKeys)
    assertTrue(KEY in delta.bodyChangedKeys)
  }

  /**
   * The guard is `Composer`-owned only. A user composable calling its own `changed(…)` helper is
   * ordinary call structure; if that call is added or removed, the group layout really did move.
   */
  @Test
  fun `a user-owned method named changed is NOT exempt`() {
    val a = userChangedCall(calls = 1)
    val b = userChangedCall(calls = 2)
    val delta = swapDelta(a, b)
    assertTrue(
      "only androidx Composer.changed* is prologue noise; a same-named user call is real structure",
      KEY in delta.structuralKeys,
    )
  }

  private fun userChangedCall(calls: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv: MethodVisitor = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "Screen",
      "(Ljava/lang/String;L$COMPOSER;I)V",
      null,
      null,
    )
    mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
      visit("key", KEY)
      visitEnd()
    }
    mv.visitCode()
    repeat(calls) {
      mv.visitVarInsn(Opcodes.ALOAD, 0)
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/UserKt", "changed", "(Ljava/lang/Object;)Z", false)
      mv.visitInsn(Opcodes.POP)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * The fingerprint seam itself, so a future refactor that moves the exclusion cannot pass by
   * accident: the two prologue shapes must hash equal, and an added call site must not.
   */
  @Test
  fun `composeStructureFingerprint ignores the prologue but not a call site`() {
    val one = structureFp(screen(paramComparisons = listOf("changedInstance")))
    val two = structureFp(screen(paramComparisons = listOf("changedInstance", "changed")))
    val three = structureFp(screen(paramComparisons = listOf("changedInstance"), extraChildCall = "Spacer"))
    assertEquals("prologue shapes must be indistinguishable to the STRUCTURE hash", one, two)
    assertNotEquals("an added child call must still move the STRUCTURE hash", one, three)
  }

  private fun structureFp(bytes: ByteArray): Long {
    val node = org.objectweb.asm.tree.ClassNode()
    org.objectweb.asm.ClassReader(bytes).accept(node, 0)
    val m = node.methods.first { it.name == "Screen" }
    val companion = Class.forName("com.skydoves.compose.hotswan.interpreter.runtime.ClassTable")
      .getDeclaredField("Companion").apply { isAccessible = true }.get(null)
    return companion.javaClass
      .getDeclaredMethod("composeStructureFingerprint", org.objectweb.asm.tree.MethodNode::class.java)
      .apply { isAccessible = true }
      .invoke(companion, m) as Long
  }
}
