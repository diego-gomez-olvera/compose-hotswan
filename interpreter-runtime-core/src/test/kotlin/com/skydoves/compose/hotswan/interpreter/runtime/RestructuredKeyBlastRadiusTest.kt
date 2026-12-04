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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * The blast radius of a scoped group replace.
 *
 * `invalidateGroupsWithKey(k)` is not an invalidation: Compose disposes the matched group and
 * re-inserts it, so every `remember{}` inside dies. A key is therefore a licence to destroy state,
 * and handing the server a key for a group that did not re-nest destroys it for nothing.
 *
 * A file facade holds every top-level `@Composable` of its file. Wrapping two siblings of one
 * composable in a `Column { }` must name that composable's group only: collecting the keys of every
 * composable in the file would dispose unrelated state (a selected tab, navigation) held by a
 * different composable of the same file.
 *
 * `rememberReinitCount` cannot see such a teardown. It is `changedCacheOrdinals.values.sumOf { it.size }`,
 * the slots the interpreter re-armed on purpose because their `remember{}` initializer changed, and
 * Compose's own group dispose puts nothing in that map.
 *
 * One re-nesting body must name its own group and no other, while the whole-class scan that a
 * keyless re-nesting body still depends on stays exactly as it was.
 */
class RestructuredKeyBlastRadiusTest {

  private companion object {
    const val OWNER = "com/example/app/AppKt"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val DESC = "(Landroidx/compose/runtime/Composer;I)V"

    /** `NearbyMessage`: the body the user edited. */
    const val RENESTER_KEY = -923899410

    /** The bystander: a different composable in the same file, holding `topTab`. */
    const val BYSTANDER_KEY = 2022314651

    /** The `rememberComposableLambda` key of the bystander's own content lambda. */
    const val BYSTANDER_LAMBDA_KEY = 613988357

    /** The replace group an unnamed body opens around its content (`CN(…)` for an inlined crossinline lambda). */
    const val CONTENT_KEY = -1628219265
  }

  private fun MethodVisitor.open(depth: Int, key: Int) {
    visitVarInsn(Opcodes.ALOAD, 0)
    visitLdcInsn(key)
    visitMethodInsn(
      Opcodes.INVOKEINTERFACE,
      COMPOSER,
      if (depth == 0) "startRestartGroup" else "startReplaceGroup",
      "(I)L$COMPOSER;",
      true,
    )
    visitInsn(Opcodes.POP)
  }

  private fun MethodVisitor.close(depth: Int) {
    visitVarInsn(Opcodes.ALOAD, 0)
    visitMethodInsn(
      Opcodes.INVOKEINTERFACE,
      COMPOSER,
      if (depth == 0) "endRestartGroup" else "endReplaceGroup",
      "()Ljava/lang/Object;",
      true,
    )
    visitInsn(Opcodes.POP)
  }

  private fun MethodVisitor.node(open: Boolean) {
    visitVarInsn(Opcodes.ALOAD, 0)
    visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, if (open) "startReusableNode" else "endNode", "()V", true)
  }

  /** `rememberComposableLambda(key, tracked, block, composer, changed)`: the shape the key is read from. */
  private fun MethodVisitor.composableLambda(key: Int) {
    visitLdcInsn(key)
    visitInsn(Opcodes.ICONST_1)
    visitInsn(Opcodes.ACONST_NULL)
    visitVarInsn(Opcodes.ALOAD, 0)
    visitIntInsn(Opcodes.BIPUSH, 54)
    visitMethodInsn(
      Opcodes.INVOKESTATIC,
      "androidx/compose/runtime/internal/ComposableLambdaKt",
      "rememberComposableLambda",
      "(IZLjava/lang/Object;L$COMPOSER;I)Landroidx/compose/runtime/internal/ComposableLambda;",
      false,
    )
    visitInsn(Opcodes.POP)
  }

  /**
   * One file facade holding two composables.
   *
   * @param wrapped the `Column { }` edit: `NearbyMessage`'s two children move from siblings
   *   (`[0,1,1]`) to grandchildren (`[0,1,2,2]`), which is the shape `requiresGroupReplace` flags.
   * @param renesterKeyed false ⇒ the re-nesting body carries no `@FunctionKeyMeta`.
   * @param renesterOpensOwnGroup false ⇒ it does not open its own restart group either: the
   *   trailing-lambda shape, whose group is opened by the `ComposableLambdaImpl` its caller built.
   *   That is the one case the whole-class scan is the only answer to, so it must still run. True
   *   with no annotation is a composable function on a toolchain that writes no `@FunctionKeyMeta`.
   * @param bystanderKeyed false ⇒ the bystander carries no `@FunctionKeyMeta` either.
   * @param unnamedTopIsNode with [renesterOpensOwnGroup] false: the body's top level is the node an inline
   *   `Column` emits, not a replace group around its content, so no group of its own holds the re-nest.
   */
  private fun facade(
    wrapped: Boolean,
    renesterKeyed: Boolean = true,
    renesterKey: Int = RENESTER_KEY,
    renesterOpensOwnGroup: Boolean = true,
    bystanderKeyed: Boolean = true,
    unnamedTopIsNode: Boolean = false,
  ): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    cw.visitSource("App.kt", null)

    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "NearbyMessage", DESC, null, null).apply {
      if (renesterKeyed) {
        visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
          visit("key", renesterKey)
          visitEnd()
        }
      }
      visitCode()
      when {
        renesterOpensOwnGroup -> open(0, RENESTER_KEY)
        unnamedTopIsNode -> node(open = true)
        else -> {
          open(1, CONTENT_KEY) // a replace group: the restart group belongs to the caller's lambda
          visitVarInsn(Opcodes.ALOAD, 0)
          visitLdcInsn("CN(it):App.kt#abc123")
          visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "androidx/compose/runtime/ComposerKt",
            "sourceInformation",
            "(L$COMPOSER;Ljava/lang/String;)V",
            false,
          )
        }
      }
      if (wrapped) {
        open(1, 111) // the new `Column`
        open(2, 222) // Spacer
        close(2)
        open(2, 333) // Text
        close(2)
        close(1)
      } else {
        open(1, 222) // Spacer
        close(1)
        open(1, 333) // Text
        close(1)
      }
      when {
        renesterOpensOwnGroup -> close(0)
        unnamedTopIsNode -> node(open = false)
        else -> close(1)
      }
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }

    // Byte-identical in both builds: the user did not touch it, and its group did not re-nest.
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "ExampleApp", DESC, null, null).apply {
      if (bystanderKeyed) {
        visitAnnotation("Landroidx/compose/runtime/internal/FunctionKeyMeta;", false).apply {
          visit("key", BYSTANDER_KEY)
          visitEnd()
        }
      }
      visitCode()
      open(0, BYSTANDER_KEY)
      composableLambda(BYSTANDER_LAMBDA_KEY)
      close(0)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun table(apk: ByteArray) = ClassTable().apply {
    setArtClassProbe { _ -> false }
    setBaselineBytesProbe { n -> if (n == OWNER) apk else null }
  }

  @Test
  fun `a re-nesting body names its own group and not the whole file's`() {
    val keys = table(facade(wrapped = false)).previewRestructuredGroupKeys(OWNER, facade(wrapped = true))

    assertEquals(
      "only the group that re-nested may be disposed — a whole-file collector would return " +
        "one key per composable in the file",
      setOf(RENESTER_KEY),
      keys,
    )
  }

  @Test
  fun `the bystander composable's own group key is never handed to invalidateGroupsWithKey`() {
    val keys = table(facade(wrapped = false)).previewRestructuredGroupKeys(OWNER, facade(wrapped = true))

    // Replacing this key would dispose the bystander and take `topTab` with it.
    assertFalse(
      "ExampleApp did not re-nest — replacing its group destroys every remember{} it owns",
      BYSTANDER_KEY in keys,
    )
    assertFalse(
      "…and neither did the composable lambda it creates",
      BYSTANDER_LAMBDA_KEY in keys,
    )
  }

  @Test
  fun `a re-nesting body that names no group of its own still gets the whole-class sweep`() {
    // The `item { Column { … } }` shape: the body re-nests but carries no `@FunctionKeyMeta`, so its
    // group key is emitted by whoever built its `ComposableLambda`, and what it opens at its top level is
    // the inline `Column`'s node, which has no key of its own. Nothing narrow can reach it, and narrowing
    // it away would trade over-disposal for a stale screen or a whole-composition rebuild. The scan is
    // conditional, not deleted.
    val keys = table(facade(wrapped = false, renesterKeyed = false, renesterOpensOwnGroup = false, unnamedTopIsNode = true))
      .previewRestructuredGroupKeys(
        OWNER,
        facade(wrapped = true, renesterKeyed = false, renesterOpensOwnGroup = false, unnamedTopIsNode = true),
      )

    assertTrue("the class re-nests, so it must still yield keys", keys.isNotEmpty())
    assertTrue(
      "the sweep is the only thing that can name the group here, so it still runs unnarrowed",
      BYSTANDER_LAMBDA_KEY in keys && BYSTANDER_KEY in keys,
    )
  }

  @Test
  fun `a re-nesting body that names no group but opens one around its content names only that one`() {
    // An inlined `itemsIndexed {}` lambda. Its own group is keyed by the library, but Compose opens a
    // replace group around the lambda's content, and the re-nest sits in it.
    val keys = table(facade(wrapped = false, renesterKeyed = false, renesterOpensOwnGroup = false))
      .previewRestructuredGroupKeys(OWNER, facade(wrapped = true, renesterKeyed = false, renesterOpensOwnGroup = false))

    assertEquals(setOf(CONTENT_KEY), keys)
  }

  @Test
  fun `on a toolchain that writes no FunctionKeyMeta, a re-nesting function still names only its own group`() {
    // Some toolchains write no `@FunctionKeyMeta` at all, so a composable function's group key lives only
    // in the `startRestartGroup` it opens. Read from there, as the slot-walk admission already does,
    // instead of sending every re-nest in the file to the whole-class scan.
    val apk = facade(wrapped = false, renesterKeyed = false, bystanderKeyed = false)
    val keys = table(apk).previewRestructuredGroupKeys(
      OWNER,
      facade(wrapped = true, renesterKeyed = false, bystanderKeyed = false),
    )
    assertEquals(setOf(RENESTER_KEY), keys)
  }

  @Test
  fun `when the two sides carry different keys, BOTH are collected`() {
    // The capture-reorder case: the group standing in the live slot table was opened by the running
    // body, so replacing only the pushed key replaces nothing. Narrowing the collector to "its own
    // group" must not quietly drop the running half.
    val keys = table(facade(wrapped = false, renesterKey = RENESTER_KEY))
      .previewRestructuredGroupKeys(OWNER, facade(wrapped = true, renesterKey = RENESTER_KEY + 1))

    assertEquals(setOf(RENESTER_KEY + 1, RENESTER_KEY), keys)
  }

  @Test
  fun `a push that re-nests nothing yields no keys at all`() {
    val same = facade(wrapped = false)

    assertEquals(
      "no re-nesting ⇒ nothing may be disposed, and the narrowing must not invent a reason to",
      emptySet<Int>(),
      table(same).previewRestructuredGroupKeys(OWNER, same),
    )
  }

  /** Drops the recompose posts: this module's test classpath has no Compose runtime to post them to. */
  private object DroppingMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  /**
   * A runtime that cannot rebuild what a file re-shapes holds the file's classes back, and the reply names them in
   * `refusedClasses`, the list the host subtracts from what it records as delivered. Recorded as delivered, a
   * held-back class would read as unchanged on the next build and never be sent again. This JVM has no Compose
   * runtime, so neither rebuild path exists and the push takes the held-back branch.
   */
  @Test
  fun `a file held back for want of a rebuild is named as refused`() {
    ReloadCrashBackstop.resetForTest()
    val server = HotSwanV2Server(
      InterpreterDispatcher(table(facade(wrapped = false)), StubArtBridge()),
      javaClass.classLoader!!,
      basePort = 0,
      portScanRange = 1,
      mainThread = DroppingMainThread,
    )
    val ok = server.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "held-back",
        compilerPluginVersion = "test",
        interpClasses = mapOf(OWNER to java.util.Base64.getEncoder().encodeToString(facade(wrapped = true))),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertTrue("held back, so not installed: ${ok.message}", ok.message.contains("held back"))
    assertEquals("named as refused", listOf(OWNER), ok.refusedClasses)
  }
}
