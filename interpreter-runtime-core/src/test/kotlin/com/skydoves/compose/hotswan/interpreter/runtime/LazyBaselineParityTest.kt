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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.LdcInsnNode

/**
 * A baseline class registered on first use must look, to every [ClassTable] reader, exactly like one an eager fill
 * registered at startup (issue #63).
 *
 * Android registers each baseline class when the app first needs it, so a class nothing has run is absent from the
 * table. The interpreter reaches classes through [ClassTable.findInterpretedClass], which registers on a miss; these
 * pin the readers that ask about the running class instead: the residency check and a reload's previews and swap.
 * Each case runs the same push through both tables, every preview `HotSwanV2Server` can ask (it skips some for some
 * pushes) and then the swap, and the answers must match. The decisions also match when a preview reads an absent
 * class as new; what differs then is the analysis a request shares between its previews and its swap, which the
 * swap recomputes.
 */
class LazyBaselineParityTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val OTHER = "com/example/UnusedKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val SCREEN_DESC = "(Ljava/lang/String;Landroidx/compose/runtime/Composer;I)V"
    const val GROUP_KEY = 334518463
  }

  /** One keyed `@Composable` whose own data-slot walk is [dataSlots]; [literal] names the copy that runs. */
  private fun screenClass(dataSlots: List<String>, literal: String, opensOwnGroup: Boolean = true, name: String = OWNER): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitSource("Screen.kt", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", SCREEN_DESC, null, null)
    mv.visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
      visit("key", GROUP_KEY)
      visitEnd()
    }
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitLdcInsn(if (opensOwnGroup) GROUP_KEY else GROUP_KEY + 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 1)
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
    mv.visitLdcInsn(literal)
    mv.visitInsn(Opcodes.POP)
    mv.visitVarInsn(Opcodes.ALOAD, 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** The installed build, and one more baseline class nothing asks about. */
  private fun apk(opensOwnGroup: Boolean = true) = screenClass(listOf("changedInstance", "remember"), "apk", opensOwnGroup)
  private val unused = screenClass(listOf("remember"), "unused", name = OTHER)

  /** Every baseline class registered up front, as the eager fill leaves the table. */
  private fun eagerTable(apk: ByteArray): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> baselineBytes(apk)[n] }
    baselineBytes(apk).values.forEach { installIfAbsentFromBytecode(it) }
    setLazyBaselineProbe { _ -> null }
  }

  /** Nothing registered; a baseline class is registered when something first asks for it. */
  private fun lazyTable(apk: ByteArray): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> baselineBytes(apk)[n] }
    val self = this
    setLazyBaselineProbe { n -> baselineBytes(apk)[n]?.let { self.installIfAbsentFromBytecode(it) } }
  }

  private fun baselineBytes(apk: ByteArray) = mapOf(OWNER to apk, OTHER to unused)

  /** Everything a reload can ask about [push], previews before the swap as `HotSwanV2Server` asks, then what runs. */
  private fun reloadTranscript(t: ClassTable, push: ByteArray): List<String> {
    t.beginReloadAnalysis()
    val declined = t.previewDeclinedMethods(OWNER, push)
    val retaining = t.previewMethodsRetainingBaseline(OWNER, push)
    val restructuredFile = t.previewRestructuredSourceFile(OWNER, push)
    val groupKeys = t.previewRestructuredGroupKeys(OWNER, push)
    val proof = t.previewRestructureProof(OWNER, push)
    val delta = t.swapAndCollectComposableKeyDelta(push)
    val analysis = t.endReloadAnalysis()
    return listOf(
      "declined=${declined.keys}",
      "retaining=$retaining",
      "restructuredFile=$restructuredFile",
      "groupKeys=$groupKeys",
      "proof=${proof.keys}/${proof.provable}",
      "structural=${delta.structuralKeys}",
      "bodyChanged=${delta.bodyChangedKeys}",
      "declinedMethods=${delta.declinedMethods.map { it.method }}",
      "groupReplace=${delta.groupReplaceKeys}",
      "installed=${delta.installed}",
      "runs=${running(t)}",
      "analysis=$analysis",
    )
  }

  private fun running(t: ClassTable): String? =
    t.findInterpretedClass(OWNER)?.findDeclaredMethod("Screen$SCREEN_DESC")
      ?.instructions?.toArray()
      ?.filterIsInstance<LdcInsnNode>()
      ?.mapNotNull { it.cst as? String }
      ?.firstOrNull()

  /** [decision]: transcript lines the eager table must produce, so each case exercises the decision it names. */
  private fun assertSameReload(apk: ByteArray, push: ByteArray, vararg decision: String) {
    val eager = reloadTranscript(eagerTable(apk), push)
    assertTrue("precondition, the case reaches its decision: $eager", eager.containsAll(decision.toList()))
    val lazy = lazyTable(apk)
    assertEquals("a reload must not tell a baseline class registered on first use from one filled eagerly", eager, reloadTranscript(lazy, push))
    assertEquals("the class nothing asked about is still unparsed", listOf(OWNER), lazy.listInternalNames())
  }

  @Test fun `the residency check sees a baseline class nothing has run yet`() {
    assertTrue("precondition: the eager table holds it", eagerTable(apk()).isInterpreterResident(OWNER))
    assertTrue(
      "an exception handler whose catch type is a baseline class must match before anything ran the class",
      lazyTable(apk()).isInterpreterResident(OWNER),
    )
  }

  @Test fun `a data slot the push displaces rebuilds the group either way`() {
    // Slot 0 diverges, and the body opens its own group: the group is replaced (RebuildGroup).
    assertSameReload(
      apk(),
      screenClass(listOf("remember", "changedInstance", "remember"), "effect"),
      "restructuredFile=Screen.kt",
      "groupReplace=[$GROUP_KEY]",
      "declinedMethods=[]",
      "runs=effect",
    )
  }

  @Test fun `a displaced data slot in a body that opens no group is declined either way`() {
    assertSameReload(
      apk(opensOwnGroup = false),
      screenClass(listOf("remember", "changedInstance", "remember"), "effect", opensOwnGroup = false),
      "declined=[Screen$SCREEN_DESC]",
      "retaining=[Screen$SCREEN_DESC]",
      "declinedMethods=[$OWNER.Screen]",
      "runs=apk",
    )
  }

  @Test fun `an appended data slot installs either way`() {
    assertSameReload(
      apk(),
      screenClass(listOf("changedInstance", "remember", "changedInstance", "remember"), "wrap"),
      "declinedMethods=[]",
      "runs=wrap",
    )
  }

  @Test fun `a literal edit installs either way`() {
    assertSameReload(apk(), screenClass(listOf("changedInstance", "remember"), "edited"), "groupReplace=[]", "runs=edited")
  }
}
