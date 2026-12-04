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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

/**
 * A lambda inlined into `itemsIndexed {}` names the group that holds its content.
 *
 * Deleting one call from an `itemsIndexed(people) { index, person -> ... }` lambda re-shapes the regenerated
 * class `PersonListScreenKt$PersonListScreen$lambda$4$0$1$0$0$$inlined$itemsIndexed$default$3`. Its body opens no
 * restart group and carries no `@FunctionKeyMeta`: the group it runs in is the `ComposableLambdaImpl` that the
 * library's inlined code builds, under a key from the library's compile. With no key, the reload would dispose
 * every root composition: the list jumps to the top, and an open detail screen closes.
 *
 * The body opens its own content group, `startReplaceGroup(-1628219265)` (`CN(index,person)`), around everything
 * the user wrote, and the deletion sits inside it. The fixture below is that `invoke`, read off the shipped class:
 * the library's `$changed` prologue writes two slots into the lambda's group, then the content group holds one
 * movable call group per call. [ClassTable.enclosingGroupKeys] names the content group when what the body writes
 * outside it is the same on both sides.
 */
class EnclosingGroupKeysTest {

  private companion object {
    const val OWNER =
      "com/example/app/personlist/PersonListScreenKt\$PersonListScreen\$lambda\$4\$0\$1\$0\$0\$\$inlined\$itemsIndexed\$default\$3"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val INVOKE_DESC = "(Landroidx/compose/foundation/lazy/LazyItemScope;IL$COMPOSER;I)V"

    /** `CN(index,person)`: the content group Compose opens around the inlined lambda's body. */
    const val CONTENT_KEY = -1628219265

    /** The call groups' movable key: one per function, shared by every call group in it. */
    const val CALL_GROUP_KEY = -1992187783

    /** What the shipped class carries: the library's `SourceFile`, and an SMAP naming the user's file. */
    const val SMAP = "SMAP\nLazyDsl.kt\nKotlin\n*S Kotlin\n*F\n+ 1 LazyDsl.kt\n" +
      "androidx/compose/foundation/lazy/LazyDslKt\$itemsIndexed\$4\n+ 2 PersonListScreen.kt\n" +
      "com/example/app/personlist/PersonListScreenKt_INTERP\n*L\n1#1,523:1\n183#2:524\n*E\n"
    const val USER_INFO = "CN(index,person):PersonListScreen.kt#hocg8f"
    val USER_FILES = setOf("PersonListScreen.kt")
  }

  /** What the body does; each entry emits its bytecode in order. */
  private sealed interface Op
  private object Prologue : Op
  private class Content(val key: Int, val calls: List<String>, val info: String? = USER_INFO) : Op
  private class LooseCall(val mask: Int) : Op
  private object LooseRemember : Op
  private class MovableTop(val calls: List<String>) : Op
  private object StrayEnd : Op

  private fun MethodVisitor.composer() = visitVarInsn(Opcodes.ALOAD, 3)

  private fun MethodVisitor.callGroup(callee: String) {
    composer()
    visitLdcInsn(CALL_GROUP_KEY)
    visitLdcInsn(callee.hashCode())
    visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startMovableGroup", "(ILjava/lang/Object;)V", true)
    composer()
    visitInsn(Opcodes.ICONST_0)
    visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/app/personlist/Calls", callee, "(L$COMPOSER;I)V", false)
    composer()
    visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endMovableGroup", "()V", true)
  }

  private fun lambdaClass(vararg ops: Op): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("LazyDsl.kt", SMAP)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invoke", INVOKE_DESC, null, null).apply {
      visitCode()
      for (op in ops) {
        when (op) {
          Prologue -> {
            composer()
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changed", "(Ljava/lang/Object;)Z", true)
            visitInsn(Opcodes.POP)
            composer()
            visitVarInsn(Opcodes.ILOAD, 2)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "changed", "(I)Z", true)
            visitInsn(Opcodes.POP)
          }
          is Content -> {
            composer()
            visitLdcInsn(op.key)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startReplaceGroup", "(I)V", true)
            if (op.info != null) {
              composer()
              visitLdcInsn(op.info)
              visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "androidx/compose/runtime/ComposerKt",
                "sourceInformation",
                "(L$COMPOSER;Ljava/lang/String;)V",
                false,
              )
            }
            op.calls.forEach { callGroup(it) }
            composer()
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
          }
          is LooseCall -> {
            composer()
            visitLdcInsn(op.mask)
            visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/app/personlist/Calls", "Header", "(L$COMPOSER;I)V", false)
          }
          LooseRemember -> {
            composer()
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
            visitInsn(Opcodes.POP)
          }
          is MovableTop -> op.calls.forEach { callGroup(it) }
          StrayEnd -> {
            composer()
            visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endReplaceGroup", "()V", true)
          }
        }
      }
      composer()
      visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "skipToGroupEnd", "()V", true)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun invokeOf(bytes: ByteArray): MethodNode =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods.single { it.name == "invoke" }

  private fun table(apk: ByteArray) = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
  }

  private val withSpacer = lambdaClass(Prologue, Content(CONTENT_KEY, listOf("PersonView", "Spacer")))
  private val withoutSpacer = lambdaClass(Prologue, Content(CONTENT_KEY, listOf("PersonView")))

  @Test fun `deleting a call re-shapes the item lambda, the case this has to name`() {
    // The control: without a re-shape the rest of this file would pass for the wrong reason.
    assertTrue(ClassTable.requiresGroupReplace(invokeOf(withSpacer), invokeOf(withoutSpacer)))
    assertEquals("the class's own SourceFile is the library's", "LazyDsl.kt", table(withSpacer).previewRestructuredSourceFile(OWNER, withoutSpacer))
  }

  @Test fun `the deletion names the content group and nothing else`() {
    assertEquals(setOf(CONTENT_KEY), table(withSpacer).previewRestructuredGroupKeys(OWNER, withoutSpacer))
  }

  @Test fun `the call groups' shared movable key is never named`() {
    val keys = table(withSpacer).previewRestructuredGroupKeys(OWNER, withoutSpacer)
    assertFalse("bashing it would replace every call group of the function", CALL_GROUP_KEY in keys)
  }

  @Test fun `adding a call is still patched, not replaced`() {
    assertEquals(emptySet<Int>(), table(withoutSpacer).previewRestructuredGroupKeys(OWNER, withSpacer))
  }

  @Test fun `the content group proves the body on its running version`() {
    val proof = table(withSpacer).previewRestructureProof(OWNER, withoutSpacer)
    assertTrue(proof.provable)
    assertTrue(proof.keys.toString(), CONTENT_KEY in proof.keys)
  }

  @Test fun `both sides' content keys are named when the lambda's key moved`() {
    val moved = lambdaClass(Prologue, Content(CONTENT_KEY + 1, listOf("PersonView")))
    assertEquals(setOf(CONTENT_KEY, CONTENT_KEY + 1), ClassTable.enclosingGroupKeys(invokeOf(withSpacer), invokeOf(moved), USER_FILES))
  }

  @Test fun `a slot op the body adds outside its content group is not covered`() {
    // A `remember` in the lambda's own group shifts slots the replace does not reach.
    val push = lambdaClass(Prologue, LooseRemember, Content(CONTENT_KEY, listOf("PersonView")))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(withSpacer), invokeOf(push), USER_FILES))
    assertEquals("no key, so the reload keeps the whole-composition rebuild", emptySet<Int>(), table(withSpacer).previewRestructuredGroupKeys(OWNER, push))
    assertFalse(table(withSpacer).previewRestructureProof(OWNER, push).provable)
  }

  @Test fun `a call outside the content group whose mask moved is not covered`() {
    val apk = lambdaClass(Prologue, LooseCall(48), Content(CONTENT_KEY, listOf("PersonView", "Spacer")))
    val push = lambdaClass(Prologue, LooseCall(805306416), Content(CONTENT_KEY, listOf("PersonView")))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `a call outside the content group that did not change is fine`() {
    val apk = lambdaClass(Prologue, LooseCall(48), Content(CONTENT_KEY, listOf("PersonView", "Spacer")))
    val push = lambdaClass(Prologue, LooseCall(48), Content(CONTENT_KEY, listOf("PersonView")))
    assertEquals(setOf(CONTENT_KEY), ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `call groups opened at the top level name nothing`() {
    val apk = lambdaClass(Prologue, MovableTop(listOf("PersonView", "Spacer")))
    val push = lambdaClass(Prologue, MovableTop(listOf("PersonView")))
    assertTrue(ClassTable.requiresGroupReplace(invokeOf(apk), invokeOf(push)))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `a body whose groups do not balance is not read`() {
    val push = lambdaClass(Prologue, Content(CONTENT_KEY, listOf("PersonView")), StrayEnd)
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(withSpacer), invokeOf(push), USER_FILES))
  }

  @Test fun `a body that opens no group names nothing`() {
    val apk = lambdaClass(Prologue, LooseCall(48))
    val push = lambdaClass(Prologue, LooseCall(48))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `the user's file is read from the SMAP of a class the inliner regenerated`() {
    val node = ClassNode().also { ClassReader(withSpacer).accept(it, 0) }
    assertEquals(USER_FILES, ClassTable.userSourceFiles(node))
  }

  @Test fun `a class the user compiled names its own SourceFile`() {
    val node = ClassNode().apply {
      name = "com/example/app/AppKt"
      sourceFile = "App.kt"
    }
    assertEquals(setOf("App.kt"), ClassTable.userSourceFiles(node))
  }

  @Test fun `a regenerated class without an SMAP names no file`() {
    val node = ClassNode().apply {
      name = OWNER
      sourceFile = "LazyDsl.kt"
    }
    assertEquals(emptySet<String>(), ClassTable.userSourceFiles(node))
  }

  @Test fun `a top-level group the library's inline code opened names nothing`() {
    // foundation 1.6's `Column` opens `startReplaceableGroup(-483455358)` at every call site; replacing that key would
    // reset every Column's content in every composition.
    val apk = lambdaClass(Prologue, Content(-483455358, listOf("PersonView", "Spacer"), "C(Column)P(2,3,1)77@3865L61:Column.kt#2w3rfo"))
    val push = lambdaClass(Prologue, Content(-483455358, listOf("PersonView"), "C(Column)P(2,3,1)77@3865L61:Column.kt#2w3rfo"))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `a top-level group without source information names nothing`() {
    val apk = lambdaClass(Prologue, Content(CONTENT_KEY, listOf("PersonView", "Spacer"), info = null))
    val push = lambdaClass(Prologue, Content(CONTENT_KEY, listOf("PersonView"), info = null))
    assertNull(ClassTable.enclosingGroupKeys(invokeOf(apk), invokeOf(push), USER_FILES))
  }

  @Test fun `one re-shaped class that names no group sends the whole push to the rebuild`() {
    // Naming this lambda's group must not let another re-shaped class with no key ride the scoped replace: only the
    // named class's groups would be replaced, and the other's bodies patched into their old slots.
    val keysByOwner = listOf(OWNER to setOf(CONTENT_KEY), "com/example/OtherKt" to emptySet<Int>(), "com/example/Untouched" to emptySet())
    assertEquals(listOf("com/example/OtherKt"), HotSwanV2Server.keylessReshapedOwners(keysByOwner, setOf(OWNER, "com/example/OtherKt")))
    assertEquals(emptyList<String>(), HotSwanV2Server.keylessReshapedOwners(keysByOwner, setOf(OWNER)))
  }

  @Test fun `the kill switch sends the body back to the whole-composition rebuild`() {
    val before = System.getProperty("hotswan.enclosingGroupKeys")
    System.setProperty("hotswan.enclosingGroupKeys", "false")
    try {
      assertEquals(emptySet<Int>(), table(withSpacer).previewRestructuredGroupKeys(OWNER, withoutSpacer))
      assertFalse(table(withSpacer).previewRestructureProof(OWNER, withoutSpacer).provable)
    } finally {
      if (before == null) System.clearProperty("hotswan.enclosingGroupKeys") else System.setProperty("hotswan.enclosingGroupKeys", before)
    }
  }

  @Test fun `the fixture parses back to the shape it models`() {
    assertNotNull(invokeOf(withSpacer))
    assertEquals(listOf(0, 1, 1), ClassTable.groupShape(invokeOf(withSpacer)))
    assertEquals(listOf(0, 1), ClassTable.groupShape(invokeOf(withoutSpacer)))
  }
}
