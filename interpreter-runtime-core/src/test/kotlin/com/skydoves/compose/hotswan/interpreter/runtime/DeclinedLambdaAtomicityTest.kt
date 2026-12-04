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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.LdcInsnNode
import java.util.Base64

/**
 * A decline must be atomic: the lambda classes compiled out of a refused method are refused with it.
 *
 * When the slot-walk guard declines a method and keeps the installed body for it, a lambda class the
 * new body would have created (for example a `LaunchedEffect` lambda capturing a new `MutableState`)
 * must not be registered in the same push. The retained old body never created the state that lambda
 * captures, so the field is `null` and `State.getValue()` throws on the main thread while the reply
 * still reads as applied. Declined parent plus a nested lambda class in the same push means a torn
 * body.
 *
 * Every test below comes in pairs: the class that must be withheld, and the class that must not be
 * (a sibling method's lambda, a file-scoped helper with no owning method, the other overload of the
 * same source name). A decline is a truthful refusal, and over-withholding is not a lesser error: it
 * leaves a lambda a compilation behind the parent that did apply, the same tear mirrored, plus a
 * silently stalled edit.
 */
class DeclinedLambdaAtomicityTest {

  private companion object {
    const val OWNER = "com/example/AppKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val FUNCTION_KEY_META = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
    const val COMPOSABLE_DESC = "(Ljava/lang/String;L$COMPOSER;I)V"

    /** `AppKt$SavedItemsPanel$1`: the lambda of the method this suite declines. */
    const val DECLINED_LAMBDA = "com/example/AppKt\$SavedItemsPanel\$1"

    /** `AppKt$SavedItemsPanel$1$1`: nested one level deeper; its EnclosingMethod names the lambda. */
    const val DECLINED_LAMBDA_NESTED = "com/example/AppKt\$SavedItemsPanel\$1\$1"

    /** `AppKt$RouteListPanel$1`: a sibling method's lambda. Nothing about it is in question. */
    const val SIBLING_LAMBDA = "com/example/AppKt\$RouteListPanel\$1"

    /** `AppKt$WhenMappings`: a real Kotlin artefact that carries no EnclosingMethod at all. */
    const val WHEN_MAPPINGS = "com/example/AppKt\$WhenMappings"
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /**
   * `com/example/AppKt` with two restart-group `@Composable`s built the way the Compose compiler
   * builds them. [skewed] names the ones that get an extra `$changed` parameter comparison: the
   * edit that displaces the `remember{}` slot the installed build wrote, i.e. the shape the guard
   * refuses.
   */
  private fun ownerClass(
    skewed: Set<String> = emptySet(),
    literal: String = "apk",
    /**
     * Names that get an extra `remember{}` appended after the existing one. A pure append is
     * prefix-safe, so it is applied rather than declined, but it does move the method's slot walk
     * off the installed build's, which is what makes the body that lands the one owning the live
     * slots from then on. See `ClassTable.admitMethod`.
     */
    appended: Set<String> = emptySet(),
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    listOf("SavedItemsPanel" to 111, "RouteListPanel" to 222).forEach { (name, key) ->
      val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, COMPOSABLE_DESC, null, null)
      mv.visitAnnotation(FUNCTION_KEY_META, false).apply {
        visit("key", key)
        visitEnd()
      }
      mv.visitCode()
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitLdcInsn(key)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "startRestartGroup", "(I)L$COMPOSER;", true)
      mv.visitVarInsn(Opcodes.ASTORE, 1)
      val prologue = if (name in skewed) listOf("changedInstance", "changed") else listOf("changedInstance")
      for (call in prologue) {
        val skip = Label()
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, call, "(Ljava/lang/Object;)Z", true)
        mv.visitJumpInsn(Opcodes.IFEQ, skip)
        mv.visitLabel(skip)
      }
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitInsn(Opcodes.ACONST_NULL)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      if (name in appended) {
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
        mv.visitInsn(Opcodes.POP)
        mv.visitVarInsn(Opcodes.ALOAD, 1)
        mv.visitInsn(Opcodes.ACONST_NULL)
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
      }
      mv.visitLdcInsn("$name:$literal")
      mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/TextKt", "Text", "(Ljava/lang/String;)V", false)
      mv.visitVarInsn(Opcodes.ALOAD, 1)
      mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "endRestartGroup", "()Ljava/lang/Object;", true)
      mv.visitInsn(Opcodes.POP)
      mv.visitInsn(Opcodes.RETURN)
      mv.visitMaxs(0, 0)
      mv.visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * A generated class carrying an `EnclosingMethod` (`visitOuterClass`), which is what the Kotlin
   * compiler stamps on every class declared inside a method body.
   * [outerMethod]/[outerDesc] null ⇒ the attribute names only the class, the shape `WhenMappings`
   * and `ComposableSingletons$…` have and the reason they are never owned by a method.
   */
  private fun nestedClass(
    name: String,
    outerClass: String?,
    outerMethod: String?,
    outerDesc: String?,
    literal: String = "v1",
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    if (outerClass != null) cw.visitOuterClass(outerClass, outerMethod, outerDesc)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "invoke", "()Ljava/lang/Object;", null, null)
    mv.visitCode()
    mv.visitLdcInsn(literal)
    mv.visitInsn(Opcodes.ARETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun tableWith(baseline: Map<String, ByteArray>): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { name -> baseline[name] }
  }

  private fun server(table: ClassTable) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = 0,
    portScanRange = 1,
    mainThread = object : MainThreadExecutor {
      override fun post(action: () -> Unit) = Unit
      override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
    },
    hostJvm = false,
  )

  private fun reload(table: ClassTable, classes: Map<String, ByteArray>, buildId: String = "b1") =
    server(table).handleReload(
      Messages.InterpreterReloadRequest(
        buildId = buildId,
        compilerPluginVersion = "test",
        interpClasses = classes.mapValues { Base64.getEncoder().encodeToString(it.value) },
      ),
    ) as Messages.InterpreterReloadResponse.Ok

  private fun invokeLiteral(table: ClassTable, internalName: String): String? =
    table.findInterpretedClass(internalName)
      ?.findDeclaredMethod("invoke()Ljava/lang/Object;")
      ?.instructions?.toArray()
      ?.filterIsInstance<LdcInsnNode>()
      ?.firstNotNullOfOrNull { it.cst as? String }

  // ── the ownership test, pure ────────────────────────────────────────────────────────────────────

  @Test
  fun `the closure withholds a declined method's lambda and everything nested inside it`() {
    val batch = linkedMapOf(
      OWNER to ownerClass(),
      DECLINED_LAMBDA to nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC),
      // Deeper nesting names the lambda, not the composable, so a single lookup misses it and only
      // a transitive closure catches it (real output:
      // `AppKt$RouteTimeline$1$1$2` → `AppKt$RouteTimeline$1$1.invokeSuspend`).
      DECLINED_LAMBDA_NESTED to
        nestedClass(DECLINED_LAMBDA_NESTED, DECLINED_LAMBDA, "invoke", "()Ljava/lang/Object;"),
    )

    val result = DeclinedClosurePartition.partition(batch) { name, _ ->
      if (name == OWNER) setOf("SavedItemsPanel$COMPOSABLE_DESC") else emptySet()
    }

    assertEquals(listOf(DECLINED_LAMBDA, DECLINED_LAMBDA_NESTED), result.withheldClasses)
    assertEquals(
      "the owner itself still registers — its OTHER methods carry the user's edit and the decline " +
        "is handled inside the swap, per method",
      listOf(OWNER),
      result.cleanClasses.keys.toList(),
    )
  }

  @Test
  fun `it withholds nothing that a declined method does not own`() {
    val batch = linkedMapOf(
      OWNER to ownerClass(),
      DECLINED_LAMBDA to nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC),
      // A sibling composable's lambda. Withholding it would stall an edit that applied perfectly.
      SIBLING_LAMBDA to nestedClass(SIBLING_LAMBDA, OWNER, "RouteListPanel", COMPOSABLE_DESC),
      // No EnclosingMethod at all: the real shape of `AppKt$WhenMappings` and of a
      // `ComposableSingletons$AppKt` lambda, both file-scoped and shared across call sites.
      WHEN_MAPPINGS to nestedClass(WHEN_MAPPINGS, null, null, null),
      // Owned by a method of a class this push does not carry, so nothing declined it.
      "com/other/Foreign\$x\$1" to
        nestedClass("com/other/Foreign\$x\$1", "com/other/Foreign", "x", "()V"),
    )

    val result = DeclinedClosurePartition.partition(batch) { name, _ ->
      if (name == OWNER) setOf("SavedItemsPanel$COMPOSABLE_DESC") else emptySet()
    }

    assertEquals(listOf(DECLINED_LAMBDA), result.withheldClasses)
    assertTrue(SIBLING_LAMBDA in result.cleanClasses)
    assertTrue(WHEN_MAPPINGS in result.cleanClasses)
    assertTrue("com/other/Foreign\$x\$1" in result.cleanClasses)
  }

  @Test
  fun `overloads are told apart by the descriptor, which a name-prefix test cannot do`() {
    val declinedDesc = "(Ljava/lang/String;L$COMPOSER;I)V"
    val appliedDesc = "(IL$COMPOSER;I)V"
    // Both lambda classes share the class-name prefix `AppKt$Overloaded$`. Only the attribute's
    // descriptor separates them, and withholding the applied overload's lambda would leave it a
    // compilation behind the parent that did apply.
    val batch = linkedMapOf(
      OWNER to ownerClass(),
      "com/example/AppKt\$Overloaded\$1" to
        nestedClass("com/example/AppKt\$Overloaded\$1", OWNER, "Overloaded", declinedDesc),
      "com/example/AppKt\$Overloaded\$2" to
        nestedClass("com/example/AppKt\$Overloaded\$2", OWNER, "Overloaded", appliedDesc),
    )

    val result = DeclinedClosurePartition.partition(batch) { name, _ ->
      if (name == OWNER) setOf("Overloaded$declinedDesc") else emptySet()
    }

    assertEquals(listOf("com/example/AppKt\$Overloaded\$1"), result.withheldClasses)
    assertTrue("com/example/AppKt\$Overloaded\$2" in result.cleanClasses)
  }

  @Test
  fun `a push that declines nothing is returned identically — the no-regression proof`() {
    val batch = linkedMapOf(
      OWNER to ownerClass(),
      DECLINED_LAMBDA to nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC),
      SIBLING_LAMBDA to nestedClass(SIBLING_LAMBDA, OWNER, "RouteListPanel", COMPOSABLE_DESC),
    )

    val result = DeclinedClosurePartition.partition(batch) { _, _ -> emptySet() }

    assertSame("the ordinary push must not even be copied", batch, result.cleanClasses)
    assertTrue(result.withheldClasses.isEmpty())
  }

  @Test
  fun `EnclosingMethod is read exactly as the compiler wrote it, and absence is not an owner`() {
    val owned = DeclinedClosurePartition.enclosingOf(
      nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC),
    )
    assertEquals(DeclinedClosurePartition.Enclosing(OWNER, "SavedItemsPanel$COMPOSABLE_DESC"), owned)
    // Declared in a class but not in a method (a field initializer's lambda): not method-owned.
    assertEquals(
      DeclinedClosurePartition.Enclosing(OWNER, null),
      DeclinedClosurePartition.enclosingOf(nestedClass("com/example/AppKt\$f", OWNER, null, null)),
    )
    assertNull(DeclinedClosurePartition.enclosingOf(nestedClass(WHEN_MAPPINGS, null, null, null)))
    assertNull("malformed bytes must degrade, never throw", DeclinedClosurePartition.enclosingOf(ByteArray(4)))
  }

  // ── the whole transaction, through the real server ──────────────────────────────────────────────

  @Test
  fun `the crash configuration - a declined parent's lambda never reaches the table`() {
    val apkOwner = ownerClass()
    val table = tableWith(mapOf(OWNER to apkOwner))
    reload(table, mapOf(OWNER to apkOwner), buildId = "b0")

    // The edit: `SavedItemsPanel` gains a parameter comparison that displaces its remember{} slot
    // (declined), and both composables ship a new lambda class.
    val ok = reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(skewed = setOf("SavedItemsPanel"), literal = "edited"),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "new-child"),
        SIBLING_LAMBDA to
          nestedClass(SIBLING_LAMBDA, OWNER, "RouteListPanel", COMPOSABLE_DESC, literal = "new-sibling"),
      ),
      buildId = "b0",
    )

    // The point: the old body would construct this class and read state it never created.
    assertNull(
      "the lambda of a declined method must not be installed — this is the NullPointerException",
      table.findInterpretedClass(DECLINED_LAMBDA),
    )
    // …and the other direction, which matters just as much.
    assertEquals(
      "the sibling composable applied, so its lambda must apply with it",
      "new-sibling",
      invokeLiteral(table, SIBLING_LAMBDA),
    )
    assertNotNull("the owner class itself still registers", table.findInterpretedClass(OWNER))

    assertTrue("the withholding is named to the user: ${ok.message}", ok.message.contains("NOT applied"))
    assertTrue(
      "…including the lambda count, so the refusal is not quietly partial: ${ok.message}",
      ok.message.contains("1 nested lambda class(es)"),
    )
    assertTrue(
      "a withheld class must be named back so the pusher does not record it as delivered — " +
        "otherwise the next build classifies it unchanged and the parent later lands without it",
      DECLINED_LAMBDA in ok.refusedClasses,
    )
    assertFalse("…and a class that DID apply must not be", SIBLING_LAMBDA in ok.refusedClasses)
    assertEquals("the withheld class is not counted as applied work", 2, ok.appliedCount)
    assertEquals(2, ok.reloadedCount)
  }

  @Test
  fun `a decline rolls its lambdas back too, not merely skips them`() {
    // A decline reinstates the installed build's body for the method, undoing an earlier reload
    // that had legitimately applied it. A lambda left at that earlier reload's version would then be
    // newer than the parent constructing it: the same tear, arrived at from the other side.
    val apkOwner = ownerClass()
    val apkLambda = nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "apk-child")
    val table = tableWith(mapOf(OWNER to apkOwner, DECLINED_LAMBDA to apkLambda))
    reload(table, mapOf(OWNER to apkOwner, DECLINED_LAMBDA to apkLambda), buildId = "b0")

    // Reload #1: an ordinary edit. Parent aligns with the APK, so parent and lambda both apply.
    reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(literal = "v2"),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "v2-child"),
      ),
      buildId = "b0",
    )
    assertEquals("precondition: reload #1 applied the lambda", "v2-child", invokeLiteral(table, DECLINED_LAMBDA))

    // Reload #2: now the parent's slot walk diverges, so it is declined and rolled back to the APK.
    reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(skewed = setOf("SavedItemsPanel"), literal = "v3"),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "v3-child"),
      ),
      buildId = "b0",
    )

    assertEquals(
      "the parent is back on the installed build's body, so the lambda must be too — neither the " +
        "withheld v3 nor the orphaned v2",
      "apk-child",
      invokeLiteral(table, DECLINED_LAMBDA),
    )
  }

  @Test
  fun `but a decline that keeps THIS SESSION's body must not roll its lambdas back`() {
    // The other side of the test above. The revert follows the parent: it exists so a retained body
    // never gets children from a different compilation. When the retained body is one this session
    // applied (because that is the body that wrote the live slots), its children are that session's
    // too, and putting them back to the installed build would re-create the same tear from the other
    // side.
    val apkOwner = ownerClass()
    val apkLambda = nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "apk-child")
    val table = tableWith(mapOf(OWNER to apkOwner, DECLINED_LAMBDA to apkLambda))
    reload(table, mapOf(OWNER to apkOwner, DECLINED_LAMBDA to apkLambda), buildId = "b0")

    // Reload #1: appends a remember{} to SavedItemsPanel. Prefix-safe, so it applies, and from
    // here the composition's slots for that method were written by this body, not the APK's.
    reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(appended = setOf("SavedItemsPanel"), literal = "v2"),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "v2-child"),
      ),
      buildId = "b0",
    )
    assertEquals("precondition: reload #1 applied", "v2-child", invokeLiteral(table, DECLINED_LAMBDA))

    // Reload #2: a displaced slot on top of that. This fixture carries no `SourceFile`, so the
    // group cannot be replaced by key and the push really is declined, but what it retains is
    // reload #1's body, so reload #1's lambda has to stay with it.
    reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(
          skewed = setOf("SavedItemsPanel"),
          appended = setOf("SavedItemsPanel"),
          literal = "v3",
        ),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "v3-child"),
      ),
      buildId = "b0",
    )

    assertEquals(
      "the parent kept reload #1's body, so the lambda must stay on reload #1's too — reverting it " +
        "to the installed build hands the retained body children from a different compilation",
      "v2-child",
      invokeLiteral(table, DECLINED_LAMBDA),
    )
  }

  @Test
  fun `an ordinary reload still installs every lambda it carries`() {
    // The load-bearing no-regression case: declines are rare, and stalling lambdas on ordinary
    // pushes would be far worse than the crash the withholding prevents.
    val apkOwner = ownerClass()
    val table = tableWith(mapOf(OWNER to apkOwner))
    reload(table, mapOf(OWNER to apkOwner), buildId = "b0")

    val ok = reload(
      table,
      linkedMapOf(
        OWNER to ownerClass(literal = "edited"),
        DECLINED_LAMBDA to
          nestedClass(DECLINED_LAMBDA, OWNER, "SavedItemsPanel", COMPOSABLE_DESC, literal = "fresh-a"),
        DECLINED_LAMBDA_NESTED to
          nestedClass(DECLINED_LAMBDA_NESTED, DECLINED_LAMBDA, "invoke", "()Ljava/lang/Object;", "fresh-b"),
        SIBLING_LAMBDA to
          nestedClass(SIBLING_LAMBDA, OWNER, "RouteListPanel", COMPOSABLE_DESC, literal = "fresh-c"),
      ),
      buildId = "b0",
    )

    assertEquals("fresh-a", invokeLiteral(table, DECLINED_LAMBDA))
    assertEquals("fresh-b", invokeLiteral(table, DECLINED_LAMBDA_NESTED))
    assertEquals("fresh-c", invokeLiteral(table, SIBLING_LAMBDA))
    assertEquals(4, ok.appliedCount)
    assertTrue("nothing refused: ${ok.refusedClasses}", ok.refusedClasses.isEmpty())
    assertEquals("and nothing to say about it", "", ok.message)
  }
}
