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
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * A memoised lambda whose body moved is a stale lambda.
 *
 * Kotlin 2.0+ lowers a lambda to an `invokedynamic` whose `LambdaMetafactory` implementation handle
 * names a private static method on the same class, and the Compose compiler wraps that indy in a
 * `Composer.cache{}` keyed on the captures. Edit the lambda's body and the captures do not move, so
 * the cache window is byte-for-byte identical: `cacheInitializerSignatures` hashes an indy as
 * `name + desc + bsm.name` and never reads `bsmArgs`, so the implementation handle, the only part
 * that says which code the lambda runs, is not in the signature. The slot survives, the same
 * `Function` instance is handed back, and a consumer that reacts to the lambda's identity rather
 * than invoking it every composition never learns anything changed.
 *
 * `LazyColumn` is such a consumer: it gets its items through `rememberUpdatedState(content)` feeding
 * `derivedStateOf(referentialEqualityPolicy()) { LazyListIntervalContent(latestContent.value) }`, and
 * writing the same instance back into a `mutableStateOf` is not a state write. Adding an `item {}`
 * therefore installs the new body but never calls it, while editing an existing item lands.
 *
 * The repair re-arms exactly the cache slots that bind a lambda whose own body moved, so the call
 * site mints a fresh instance over the same captures. A lambda holds nothing but its captures, so
 * nothing of the user's is dropped.
 *
 * Both halves of the pair pinned here must hold:
 *  - a moved lambda body is flagged, on both the keyless and the `@FunctionKeyMeta`-keyed path
 *    (a composable lambda usually carries a key, so the keyed path is the one that matters);
 *  - everything else is not flagged: an unrelated owner, a non-lambda sibling slot, a
 *    `sourceInformation` string shifting because of an edit elsewhere in the file. Over-re-arming
 *    loses state.
 */
class StaleMemoisedLambdaReinitTest {

  private companion object {
    const val OWNER = "com/example/ScreenKt"
    const val OTHER = "com/example/OtherKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val STATE_KT = "androidx/compose/runtime/SnapshotStateKt"
    const val FKM = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
    const val KEY = 424242

    val LMF = Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/invoke/LambdaMetafactory",
      "metafactory",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
        "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
        "Ljava/lang/invoke/CallSite;",
      false,
    )

    /**
     * A bootstrap that is not `LambdaMetafactory` but does take method handles as bootstrap
     * arguments: `ObjectMethods.bootstrap`, the record `equals`/`hashCode`/`toString` shape. It
     * builds no lambda, so a handle in its `bsmArgs` naming an edited method means nothing, and
     * matching on the handle without checking the bootstrap would re-arm the slot for nothing.
     */
    val NOT_LMF = Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/runtime/ObjectMethods",
      "bootstrap",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/TypeDescriptor;" +
        "Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",
      false,
    )
  }

  /**
   * The class under test.
   *
   * Method `Screen(Composer)` carries two `Composer.cache` windows, in body order:
   *  - ordinal 0: a lambda-producing window, `invokedynamic` bound to `Screen$lambda$0` (or to
   *    [lambdaOwner], to model an indy whose body lives on another class).
   *  - ordinal 1: a plain, non-lambda window (`mutableStateOf(…)`). The control: nothing about a
   *    lambda edit may reach it.
   *
   * Method `Screen$lambda$0()` is the lambda's lifted body. [lambdaBody] is its semantic content and
   * [lambdaSourceInfo] is pure Compose noise (a `sourceInformation` string, which shifts on any
   * earlier edit in the file); the two must not be confusable.
   *
   * @param keyed emit `@FunctionKeyMeta(key=)` on `Screen`, i.e. take the keyed branch.
   * @param screenBody a literal in `Screen`'s own body, outside every cache window. Lets a test hold
   *   the enclosing method byte-identical, which a gate on the enclosing body having changed would
   *   miss.
   */
  private fun screen(
    lambdaBody: String = "ITEMS-A",
    lambdaSourceInfo: String = "C49@1514L545",
    lambdaOwner: String = OWNER,
    keyed: Boolean = false,
    screenBody: String = "SCREEN",
    secondLambdaBody: String? = null,
    lambdaDesc: String = "()V",
    firstBinds: String = "Screen\$lambda\$0",
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)

    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(L$COMPOSER;)V", null, null)
    if (keyed) {
      mv.visitAnnotation(FKM, true).apply {
        visit("key", KEY)
        visitEnd()
      }
    }
    mv.visitCode()
    mv.visitLdcInsn(screenBody)
    mv.visitInsn(Opcodes.POP)
    // ordinal 0: the memoised lambda.
    cacheWindow(mv, slot = 4) {
      mv.visitInvokeDynamicInsn(
        "invoke",
        "(Ljava/lang/String;)Lkotlin/jvm/functions/Function0;",
        LMF,
        org.objectweb.asm.Type.getType("()Ljava/lang/Object;"),
        Handle(Opcodes.H_INVOKESTATIC, lambdaOwner, firstBinds, lambdaDesc, false),
        org.objectweb.asm.Type.getType(lambdaDesc),
      )
    }
    // ordinal 1: a plain, non-lambda slot. Must never be touched by a lambda-body edit.
    cacheWindow(mv, slot = 8) {
      mv.visitLdcInsn("STATE")
      mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        STATE_KT,
        "mutableStateOf",
        "(Ljava/lang/Object;)Landroidx/compose/runtime/MutableState;",
        false,
      )
    }
    // ordinal 2, present only when [secondLambdaBody] is set: a second memoised lambda, bound to a
    // different lifted body. Pins that the reported ordinal is the window's own, not a constant.
    if (secondLambdaBody != null) {
      cacheWindow(mv, slot = 12) {
        mv.visitInvokeDynamicInsn(
          "invoke",
          "(Ljava/lang/String;)Lkotlin/jvm/functions/Function0;",
          LMF,
          org.objectweb.asm.Type.getType("()Ljava/lang/Object;"),
          Handle(Opcodes.H_INVOKESTATIC, OWNER, "Screen\$lambda\$1", "()V", false),
          org.objectweb.asm.Type.getType("()V"),
        )
      }
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()

    liftedLambda(cw, "Screen\$lambda\$0", lambdaBody, lambdaSourceInfo, lambdaDesc)
    if (secondLambdaBody != null) liftedLambda(cw, "Screen\$lambda\$1", secondLambdaBody, lambdaSourceInfo)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** The lifted body of a lambda: one semantic literal plus one `sourceInformation` noise string. */
  private fun liftedLambda(cw: ClassWriter, name: String, body: String, sourceInfo: String, desc: String = "()V") {
    val lm = cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, name, desc, null, null)
    lm.visitCode()
    lm.visitInsn(Opcodes.ACONST_NULL)
    lm.visitLdcInsn(sourceInfo)
    lm.visitMethodInsn(
      Opcodes.INVOKESTATIC,
      "androidx/compose/runtime/ComposerKt",
      "sourceInformation",
      "(L$COMPOSER;Ljava/lang/String;)V",
      false,
    )
    lm.visitLdcInsn(body)
    lm.visitInsn(Opcodes.POP)
    if (desc.endsWith(")V")) {
      lm.visitInsn(Opcodes.RETURN)
    } else {
      lm.visitInsn(Opcodes.ACONST_NULL)
      lm.visitInsn(Opcodes.ARETURN)
    }
    lm.visitMaxs(0, 0)
    lm.visitEnd()
  }

  /** One `Composer.cache` expansion; [init] leaves the fresh value on the stack. */
  private fun cacheWindow(mv: MethodVisitor, slot: Int, init: () -> Unit) {
    val skip = Label()
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
    mv.visitVarInsn(Opcodes.ASTORE, slot)
    mv.visitVarInsn(Opcodes.ALOAD, slot)
    mv.visitFieldInsn(Opcodes.GETSTATIC, COMPOSER, "Companion", "L$COMPOSER\$Companion;")
    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "$COMPOSER\$Companion", "getEmpty", "()Ljava/lang/Object;", false)
    mv.visitJumpInsn(Opcodes.IF_ACMPNE, skip)
    init()
    mv.visitVarInsn(Opcodes.ASTORE, slot + 1)
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitVarInsn(Opcodes.ALOAD, slot + 1)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
    mv.visitLabel(skip)
  }

  /** Ordinals the table reports under [identity] after swapping [before] out for [after]. */
  private fun changedOrdinals(before: ByteArray, after: ByteArray, identity: Any = OWNER): Set<Int> {
    val table = ClassTable()
    table.swapAndCollectComposableKeyDelta(before)
    return table.swapAndCollectComposableKeyDelta(after).changedCacheOrdinals[identity] ?: emptySet()
  }

  // ── moved lambda bodies ───────────────────────────────────────────────────

  @Test
  fun `a moved lambda body re-arms the cache slot that binds it`() {
    // The cache window is byte-identical (same indy name/desc/bsm), so the signature diff alone
    // reports nothing and the memoised lambda would be handed back verbatim.
    assertEquals(
      "the slot memoising an edited lambda must re-init so the call site mints a fresh instance",
      setOf(0),
      changedOrdinals(screen(lambdaBody = "ITEMS-A"), screen(lambdaBody = "ITEMS-B")),
    )
  }

  @Test
  fun `it re-arms on the FunctionKeyMeta-keyed path too`() {
    // A composable lambda that memoises a LazyListScope builder carries a key, so it takes the
    // keyed branch and is filed under the int key, not the class name.
    assertEquals(
      "the keyed branch must re-arm the same slot",
      setOf(0),
      changedOrdinals(
        screen(lambdaBody = "ITEMS-A", keyed = true),
        screen(lambdaBody = "ITEMS-B", keyed = true),
        identity = KEY,
      ),
    )
  }

  @Test
  fun `it re-arms even when the enclosing method is byte-identical`() {
    // The enclosing @Composable can be untouched while the lambda it memoises moved: the indy target
    // is a different method. Gating the diff on the enclosing body having changed misses exactly this.
    assertEquals(
      "an unchanged enclosing method must not shield a moved lambda's slot",
      setOf(0),
      changedOrdinals(
        screen(lambdaBody = "ITEMS-A", keyed = true, screenBody = "SCREEN"),
        screen(lambdaBody = "ITEMS-B", keyed = true, screenBody = "SCREEN"),
        identity = KEY,
      ),
    )
  }

  /**
   * `rememberSaveable { mutableStateOf("abc") }` edited to `{ mutableIntStateOf(7) }`. The lambda keeps its name and
   * takes a new descriptor, so it is not a moved body (no method has both name and descriptor in both versions) and
   * the window, which hashes the indy without its handle, is unchanged. Without a re-arm the slot hands
   * `rememberSaveable` the old init and the composition casts its `MutableState` to `MutableIntState`.
   */
  @Test
  fun `a lambda whose return type changed re-arms the slot that binds it`() {
    assertEquals(
      "the slot binds a method the prior version did not declare, so its lambda runs other code",
      setOf(0),
      changedOrdinals(
        screen(lambdaBody = "ABC", lambdaDesc = "()Landroidx/compose/runtime/MutableState;"),
        screen(lambdaBody = "SEVEN", lambdaDesc = "()Landroidx/compose/runtime/MutableIntState;"),
      ),
    )
  }

  /**
   * A lambda inserted inside an earlier window renumbers the ones after it, so a window can move onto an existing
   * method with the same body as before. Neither a moved body nor a new method, but the slot's lambda resolves its old
   * name, which now holds the inserted body.
   */
  @Test
  fun `a window that now binds another existing lambda re-arms its slot`() {
    assertEquals(
      setOf(0),
      changedOrdinals(
        screen(secondLambdaBody = "TAIL"),
        screen(secondLambdaBody = "TAIL", firstBinds = "Screen\$lambda\$1"),
      ),
    )
  }

  @Test
  fun `a lambda whose return type changed is left alone with the kill switch off`() {
    val prop = "hotswan.stalelambda"
    val saved = System.getProperty(prop)
    try {
      System.setProperty(prop, "false")
      assertEquals(
        emptySet<Int>(),
        changedOrdinals(
          screen(lambdaBody = "ABC", lambdaDesc = "()Landroidx/compose/runtime/MutableState;"),
          screen(lambdaBody = "SEVEN", lambdaDesc = "()Landroidx/compose/runtime/MutableIntState;"),
        ),
      )
    } finally {
      if (saved == null) System.clearProperty(prop) else System.setProperty(prop, saved)
    }
  }

  @Test
  fun `the reported ordinal is the binding window's own`() {
    assertEquals(
      "editing the SECOND lambda must re-arm the second lambda's window, not the first",
      setOf(2),
      changedOrdinals(
        screen(secondLambdaBody = "TAIL-A"),
        screen(secondLambdaBody = "TAIL-B"),
      ),
    )
  }

  // ── and nothing else ──────────────────────────────────────────────────────

  @Test
  fun `an unchanged lambda re-arms nothing`() {
    assertEquals(
      "a no-op reload must never re-arm a slot",
      emptySet<Int>(),
      changedOrdinals(screen(), screen()),
    )
  }

  @Test
  fun `the non-lambda sibling slot is never dragged in`() {
    assertEquals(
      "a lambda-body edit must not re-init the mutableStateOf slot next to it — that is user state",
      setOf(0),
      changedOrdinals(screen(lambdaBody = "ITEMS-A"), screen(lambdaBody = "ITEMS-B")),
    )
  }

  @Test
  fun `a lambda lifted onto another class re-arms nothing`() {
    // The handle names a method we cannot diff from this class's method table. Claiming it moved
    // would be a guess, and a guess here drops a slot.
    assertEquals(
      "an indy bound to a foreign owner must not be treated as moved",
      emptySet<Int>(),
      changedOrdinals(
        screen(lambdaBody = "ITEMS-A", lambdaOwner = OTHER),
        screen(lambdaBody = "ITEMS-B", lambdaOwner = OTHER),
      ),
    )
  }

  @Test
  fun `a sourceInformation shift inside the lambda re-arms nothing`() {
    // Compose noise: the string carries source offsets, so it moves whenever anything earlier in the
    // file is edited. Re-arming on it would re-create every memoised lambda on every reload.
    assertEquals(
      "a sourceInformation-only difference is not a moved body",
      emptySet<Int>(),
      changedOrdinals(
        screen(lambdaSourceInfo = "C49@1514L545"),
        screen(lambdaSourceInfo = "C61@1902L545"),
      ),
    )
  }

  @Test
  fun `a non-LambdaMetafactory indy in the window re-arms nothing`() {
    val before = screenWithNonLambdaIndy("A")
    val after = screenWithNonLambdaIndy("B")
    assertEquals(
      "a string-concat indy builds no lambda; its window must not be re-armed by a body edit",
      emptySet<Int>(),
      changedOrdinals(before, after),
    )
  }

  @Test
  fun `the kill switch disarms it`() {
    val prop = "hotswan.stalelambda"
    val saved = System.getProperty(prop)
    try {
      System.setProperty(prop, "false")
      assertEquals(
        "`setprop debug.hotswan.stalelambda false` must restore the pre-repair behaviour exactly, " +
          "so an A/B can move the symptom",
        emptySet<Int>(),
        changedOrdinals(screen(lambdaBody = "ITEMS-A"), screen(lambdaBody = "ITEMS-B")),
      )
    } finally {
      if (saved == null) System.clearProperty(prop) else System.setProperty(prop, saved)
    }
  }

  /** A class whose only cache window holds a non-`LambdaMetafactory` indy, plus a moved helper. */
  private fun screenWithNonLambdaIndy(bodyLiteral: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(L$COMPOSER;)V", null, null)
    mv.visitCode()
    cacheWindow(mv, slot = 4) {
      // The same implementation handle the LambdaMetafactory case carries; only the bootstrap
      // differs. This is the discriminating shape for the bootstrap guard: match on the handle
      // without checking the bootstrap and this slot gets re-armed for a lambda that never existed.
      mv.visitInvokeDynamicInsn(
        "equals",
        "()Ljava/lang/Object;",
        NOT_LMF,
        org.objectweb.asm.Type.getObjectType(OWNER),
        "f",
        Handle(Opcodes.H_INVOKESTATIC, OWNER, "Screen" + "$" + "lambda" + "$" + "0", "()V", false),
      )
    }
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    liftedLambda(cw, "Screen\$lambda\$0", bodyLiteral, "C49@1514L545")
    cw.visitEnd()
    return cw.toByteArray()
  }
}
