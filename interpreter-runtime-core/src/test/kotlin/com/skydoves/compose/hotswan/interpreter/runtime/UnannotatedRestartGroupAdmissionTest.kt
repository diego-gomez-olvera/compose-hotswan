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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes

/**
 * A `@Composable` names its own group in the bytecode whether or not the toolchain writes
 * `@FunctionKeyMeta`, and the slot-walk admission has to read it from there when it does not.
 *
 * `LaunchedEffect` memoises its block, so adding `LaunchedEffect(Unit) { … }` inserts a
 * `rememberedValue` / `updateRememberedValue` pair into the restart group's own data slots. With
 * Compose's `OptimizeNonSkippingGroups` it opens no group of its own, so [ClassTable.groupShape] is
 * identical on both sides and [ClassTable.requiresGroupReplace] sees nothing.
 * [ClassTable.classifySlotWalk] does see the divergence, but only if [ClassTable.admitMethod] asks
 * it; some Compose compilers emit no `@FunctionKeyMeta` at all. Patching the divergent body into a
 * slot table one slot short makes `rememberedValue()` return a neighbouring value and the
 * interpreted `CHECKCAST` throw (for example `Boolean cannot be cast to Function2`).
 *
 * So when the annotation is absent the key is taken from `$composer.startRestartGroup(k)`: the same
 * number, written by the same compiler, in the one place it is always present.
 *
 * The first test pins that case. The rest pin the other direction: an unannotated body that adds
 * no slot must stay quiet, the annotation keeps winning where it exists, and no key is invented
 * for a body that does not open exactly one restart group of its own.
 */
class UnannotatedRestartGroupAdmissionTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val SOURCE_FILE = "Screen.kt"

    /** The `startRestartGroup` key the fixture's composable opens its own group with. */
    const val RESTART_KEY = -1530579052

    /** A different number, so "annotation wins" is observable rather than assumed. */
    const val ANNOTATION_KEY = 424242

    /** The key of a child `startReplaceGroup`: a group the composable opens but does not own. */
    const val CHILD_GROUP_KEY = 616161

    const val FUNCTION_KEY_META_DESC = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
  }

  /**
   * One restart-group `@Composable` compiled into a whole class.
   *
   * [dataSlots] is the group's own data-slot walk in body order: `"changed"` for a `$changed`
   * comparison and `"remember"` for the `rememberedValue()` + `updateRememberedValue()` pair a
   * `remember{}` / a memoised `LaunchedEffect` block lowers to. [annotationKey] writes a
   * `@FunctionKeyMeta(key = …)`; `null` is the Compose ≥ 1.9 shape that has none.
   * [restartGroupKeys] is what the body opens: one entry is the ordinary composable, two is the
   * ambiguous shape no key may be derived from, zero is a `@NonRestartableComposable`.
   * [labelBeforeKey] plants a `Label` between the key and the call, which is where a naive
   * "previous array element" scan loses it.
   */
  private fun screenClass(
    dataSlots: List<String>,
    annotationKey: Int? = null,
    restartGroupKeys: List<Int> = listOf(RESTART_KEY),
    labelBeforeKey: Boolean = false,
    sourceFile: String? = SOURCE_FILE,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource(sourceFile, null)
    val mv = cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "Screen",
      "(Ljava/lang/String;L$COMPOSER;I)V",
      null,
      null,
    )
    if (annotationKey != null) {
      mv.visitAnnotation(FUNCTION_KEY_META_DESC, false).apply {
        visit("key", annotationKey)
        visit("startOffset", 0)
        visit("endOffset", 1)
        visitEnd()
      }
    }
    mv.visitCode()
    for (key in restartGroupKeys) {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(key)
      if (labelBeforeKey) {
        // A label with a line number on it: an unreferenced label is dropped by `ClassWriter`, so it
        // would not reach the parsed tree at all and the fixture would prove nothing.
        val l = Label()
        mv.visitLabel(l)
        mv.visitLineNumber(42, l)
      }
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      mv.visitVarInsn(Opcodes.ASTORE, 1)
    }
    for (slot in dataSlots) {
      if (slot == "remember") {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
        mv.visitInsn(Opcodes.POP)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      } else {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, slot, "(Ljava/lang/Object;)Z", true)
        mv.visitInsn(Opcodes.POP)
      }
    }
    // One child group, identical on both sides. It is the group a `startReplaceGroup` key names
    // (something this body does not own), so a derivation that accepted any group-opening call would
    // find two different keys here and have to answer `null`.
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(CHILD_GROUP_KEY)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
    repeat(restartGroupKeys.size) {
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A [ClassTable] whose installed-build baseline for [OWNER] is [apk]. */
  private fun tableWithBaseline(apk: ByteArray): ClassTable = ClassTable().apply {
    setBaselineBytesProbe { name -> if (name == OWNER) apk else null }
    setArtClassProbe { false }
  }

  /**
   * The walk the APK wrote, and the walk the pushed body walks after one `LaunchedEffect(Unit){…}`
   * is inserted ahead of the composable's existing `remember`. Slot 2 of the group changes meaning:
   * where the APK wrote a `changed` comparison, the push now reads a memoised lambda.
   */
  private val apkWalk = listOf("changed", "changed", "remember")
  private val pushedWalk = listOf("changed", "remember", "changed", "remember")

  // ── an added data slot ─────────────────────────────────────────────────────────────────────────

  @Test
  fun `an added LaunchedEffect on an UNANNOTATED composable is a scoped group replace, not a silent patch`() {
    val table = tableWithBaseline(screenClass(apkWalk))
    val pushed = screenClass(pushedWalk)

    assertEquals(
      "the file has to be named, or HotSwanV2Server never leaves the patching invalidation",
      SOURCE_FILE,
      table.previewRestructuredSourceFile(OWNER, pushed),
    )
    val keys = table.previewRestructuredGroupKeys(OWNER, pushed)
    assertTrue("the group to replace is the one the body opens itself", RESTART_KEY in keys)
    assertTrue(
      "and NOT a child group it merely opens — replacing one of those bashes state for an edit " +
        "that never touched it",
      CHILD_GROUP_KEY !in keys,
    )
    assertTrue(
      "a derived key names a group `namesARecreatableGroup` can prove, so the edit is REPLACED, " +
        "never withheld",
      table.previewDeclinedMethods(OWNER, pushed).isEmpty(),
    )
  }

  @Test
  fun `the swap performs the admission the preview reported`() {
    val table = tableWithBaseline(screenClass(apkWalk))
    val pushed = screenClass(pushedWalk)
    val previewKeys = table.previewRestructuredGroupKeys(OWNER, pushed)

    val delta = table.swapAndCollectComposableKeyDelta(pushed)

    assertTrue(
      "the swap must ask the same question the preview did — otherwise an unannotated body is " +
        "previewed as a rebuild and swapped as a " +
        "plain install",
      delta.groupReplaceKeys.isNotEmpty(),
    )
    assertTrue(
      "and it must not answer with keys the preview never reported",
      previewKeys.containsAll(delta.groupReplaceKeys),
    )
    assertTrue("nothing is declined on this path", delta.declinedMethods.isEmpty())
  }

  // ── the line in the other direction ────────────────────────────────────────────────────────────

  @Test
  fun `a body edit that adds no data slot stays quiet on an unannotated composable`() {
    // Control: an edit like `val probe = currentStep + 1` compiles to arithmetic, not to a slot.
    val table = tableWithBaseline(screenClass(apkWalk))
    val sameWalk = screenClass(apkWalk + emptyList())

    assertNull(table.previewRestructuredSourceFile(OWNER, sameWalk))
    assertTrue(table.previewRestructuredGroupKeys(OWNER, sameWalk).isEmpty())
    assertTrue(table.previewDeclinedMethods(OWNER, sameWalk).isEmpty())
  }

  @Test
  fun `the annotation still decides where one exists, and the call site is not consulted beside it`() {
    // A real annotated composable's `@FunctionKeyMeta(key)` IS its `startRestartGroup(key)`, so the
    // two can only be told apart by making them disagree. Here `namesARecreatableGroup` cannot prove
    // the annotation key opens anything, so the admission declines, as it does for any annotated
    // body. Were the derived key used (or merely added beside the annotation's) the proof would
    // succeed and this would come back as a RebuildGroup naming [RESTART_KEY] instead.
    val table = tableWithBaseline(screenClass(apkWalk, annotationKey = ANNOTATION_KEY))
    val pushed = screenClass(pushedWalk, annotationKey = ANNOTATION_KEY)

    assertTrue(
      "the derived key must not be reached for an annotated body",
      table.previewRestructuredGroupKeys(OWNER, pushed).isEmpty(),
    )
    assertNull(table.previewRestructuredSourceFile(OWNER, pushed))
    assertEquals(
      "the annotated path declines exactly as for any annotated body",
      setOf("Screen(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V"),
      table.previewDeclinedMethods(OWNER, pushed).keys,
    )
  }

  @Test
  fun `an annotated composable whose annotation names the group it opens is a scoped group replace`() {
    // The ordinary annotated shape: the two keys agree, as the compiler writes them. This is the
    // common path and must be untouched.
    val table = tableWithBaseline(screenClass(apkWalk, annotationKey = RESTART_KEY))
    val pushed = screenClass(pushedWalk, annotationKey = RESTART_KEY)

    assertEquals(SOURCE_FILE, table.previewRestructuredSourceFile(OWNER, pushed))
    assertTrue(RESTART_KEY in table.previewRestructuredGroupKeys(OWNER, pushed))
    assertTrue(table.previewDeclinedMethods(OWNER, pushed).isEmpty())
  }

  @Test
  fun `a body that opens two restart groups derives no key at all`() {
    // Ambiguous ownership: bashing the wrong one of two live groups is the "replace a group at
    // random" hazard, so no key is derived and the plain `Install` stands.
    val table = tableWithBaseline(screenClass(apkWalk, restartGroupKeys = listOf(RESTART_KEY, 99887766)))
    val pushed = screenClass(pushedWalk, restartGroupKeys = listOf(RESTART_KEY, 99887766))

    assertNull(table.previewRestructuredSourceFile(OWNER, pushed))
    assertTrue(table.previewRestructuredGroupKeys(OWNER, pushed).isEmpty())
  }

  @Test
  fun `a body that opens no restart group derives no key at all`() {
    // `@NonRestartableComposable`: its data slots belong to its caller's group, so no key it could
    // name would reach them; `namesARecreatableGroup` already refuses this shape.
    val table = tableWithBaseline(screenClass(apkWalk, restartGroupKeys = emptyList()))
    val pushed = screenClass(pushedWalk, restartGroupKeys = emptyList())

    assertNull(table.previewRestructuredSourceFile(OWNER, pushed))
    assertTrue(table.previewRestructuredGroupKeys(OWNER, pushed).isEmpty())
  }

  @Test
  fun `a label between the key and the call does not hide it`() {
    // Real bytecode carries `LabelNode`/`LineNumberNode` pseudo-instructions between the two; a scan
    // that reads `arr[i - 1]` rather than the previous real instruction finds nothing there.
    val table = tableWithBaseline(screenClass(apkWalk, labelBeforeKey = true))
    val pushed = screenClass(pushedWalk, labelBeforeKey = true)

    assertEquals(SOURCE_FILE, table.previewRestructuredSourceFile(OWNER, pushed))
    assertTrue(RESTART_KEY in table.previewRestructuredGroupKeys(OWNER, pushed))
  }
}
