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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * The literal overlay must not outlive the bytecode it was compensating for.
 *
 * `Interpreter.literalXxx(key, default)` reads `(literalMap[key] as? T) ?: default`, so an overlay
 * entry beats the constant baked into the running bytecode. That is the point of the fast path,
 * but it must not make the overlay permanent. The IDE's literal fast path is all-or-nothing
 * (`HotSwanService` pushes a `LITERAL_PATCH` only behind `LiteralDiffAnalyzer`'s `isLiteralOnly`
 * gate), so a save that changes a literal and anything structural routes entirely to the Gradle
 * reload and pushes no patch: the recompiled default is then the only carrier of the new value,
 * and a stale overlay entry would shadow it. The same happens after a branch switch, a stash, or an
 * undo under a running app.
 *
 * Keys also embed a character offset, so editing above a patched literal shifts the offsets below
 * it and the same key string can come to name a different literal of the same type; a stale entry
 * would then apply the old value to an unrelated site. Dropping every key a pushed class re-bakes
 * closes both cases.
 *
 * The prune is per key, never "clear the overlay on any push": `res:*` entries must survive.
 * `resourceXxx`'s `default` is the original `stringResource(R.string.X)` call, which reads the
 * installed APK's `resources.arsc`; a class push does not reinstall it, so for a value-only XML
 * edit the overlay is the only carrier of the user's change. That is why the collector keys off the
 * callee (`literalXxx` only) rather than sniffing a `res:` prefix.
 *
 * Non-vacuity: making `invalidateLiteralOverlayFor` return no key without touching the map makes
 * cases 1 to 3 fail.
 */
class LiteralOverlayInvalidationTest {

  private val fileKey = "Screen.kt:120:0"
  private val otherKey = "Other.kt:44:0"
  private val resourceKey = "res:string:app_name"

  @Before
  fun clearOverlay() {
    // The overlay is process-global (`@Volatile private var literalMap`), so a leaked entry from a
    // sibling test would make these assertions read as passes for the wrong reason.
    Interpreter.invalidateLiteralOverlayForTesting()
  }

  /**
   * Emit a class that calls `Interpreter.literalString(<key>, <baked>)`, exactly the shape the
   * `LiteralWrapTransformer` produces, which is what the collector has to recognise. Only the
   * constant-load + INVOKESTATIC pair matters; the method never runs.
   */
  private fun classCallingLiteral(
    internalName: String,
    key: String,
    baked: String,
    callee: String = "literalString",
    descriptor: String = "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
  ): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "render", "()V", null, null)
    mv.visitCode()
    mv.visitLdcInsn(key)
    mv.visitLdcInsn(baked)
    mv.visitMethodInsn(
      Opcodes.INVOKESTATIC,
      "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter",
      callee,
      descriptor,
      false,
    )
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(2, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  @Test
  fun `a reload that re-bakes a patched literal drops the overlay so the new constant wins`() {
    // 1. The user tweaks a literal alone → the IDE's fast path pushes a LITERAL_PATCH.
    assertEquals(1, Interpreter.applyLiteralPatch(mapOf(fileKey to "PATCHED")))
    assertEquals("PATCHED", Interpreter.literalString(fileKey, "ORIGINAL"))

    // 2. The user then changes that literal and something structural in one save. The analyzer's
    //    isLiteralOnly gate fails, so no patch is pushed: the whole edit goes through Gradle and
    //    arrives as new bytecode whose baked default is "FINAL".
    val pushed = classCallingLiteral("demo/Screen", fileKey, "FINAL")
    assertEquals(1, Interpreter.invalidateLiteralOverlayFor(listOf(pushed)).size)

    // 3. The screen must show what the user last wrote.
    assertEquals(
      "the re-baked constant must win once its class has been reloaded — a surviving overlay entry " +
        "shadows the compiled value for the rest of the session",
      "FINAL",
      Interpreter.literalString(fileKey, "FINAL"),
    )
    assertFalse("the overlay is empty again once its only entry was superseded", Interpreter.hasLiteralPatches)
  }

  @Test
  fun `a patch on a class the push does NOT carry survives`() {
    Interpreter.applyLiteralPatch(mapOf(fileKey to "PATCHED", otherKey to "KEEP"))

    // The reload carries only `demo/Screen`; `Other.kt`'s class was not recompiled, so its baked
    // default is still the old one and its overlay entry is still the live carrier of the edit.
    val pushed = classCallingLiteral("demo/Screen", fileKey, "FINAL")
    assertEquals(1, Interpreter.invalidateLiteralOverlayFor(listOf(pushed)).size)

    assertEquals("FINAL", Interpreter.literalString(fileKey, "FINAL"))
    assertEquals(
      "a key no pushed class re-bakes must keep its overlay — dropping it would revert that edit",
      "KEEP",
      Interpreter.literalString(otherKey, "ORIGINAL"),
    )
  }

  @Test
  fun `the offset-shift cross-talk case is closed by construction`() {
    // Editing above a patched literal shifts the offsets below it, so after the recompile the same
    // key string can name a different literal of the same type. Dropping every key the push re-bakes
    // means the stale value can never be applied to that unrelated site.
    Interpreter.applyLiteralPatch(mapOf(fileKey to "PATCHED"))
    val pushed = classCallingLiteral("demo/Screen", fileKey, "A DIFFERENT LITERAL")
    Interpreter.invalidateLiteralOverlayFor(listOf(pushed))
    assertEquals("A DIFFERENT LITERAL", Interpreter.literalString(fileKey, "A DIFFERENT LITERAL"))
  }

  @Test
  fun `a resource overlay is NEVER dropped, even when the pushed class mentions its key`() {
    // `resourceXxx`'s default reads the installed APK's resources.arsc, which a class push does not
    // reinstall, so the overlay is the only carrier of a value-only XML edit and must outlive every
    // code reload. The collector keys off the callee, so a `resourceString` site is invisible to it
    // even though its key sits in the same map.
    Interpreter.applyLiteralPatch(mapOf(resourceKey to "PATCHED APP NAME"))
    val pushed = classCallingLiteral(
      "demo/Screen",
      resourceKey,
      "baked",
      callee = "resourceString",
    )
    assertEquals(
      "a resourceXxx site must not count as re-baking its key",
      0,
      Interpreter.invalidateLiteralOverlayFor(listOf(pushed)).size,
    )
    assertEquals("PATCHED APP NAME", Interpreter.resourceString(resourceKey, "baked"))
  }

  @Test
  fun `an empty overlay costs nothing and a malformed class cannot fail a good push`() {
    assertEquals("no overlay ⇒ short-circuit before any parsing", 0, Interpreter.invalidateLiteralOverlayFor(listOf(byteArrayOf(1, 2, 3))).size)

    Interpreter.applyLiteralPatch(mapOf(fileKey to "PATCHED"))
    assertEquals(
      "a class the reader cannot parse must be skipped, never thrown out of an otherwise-good push",
      0,
      Interpreter.invalidateLiteralOverlayFor(listOf(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 1, 2))).size,
    )
    assertTrue("and the overlay is untouched by that failure", Interpreter.hasLiteralPatches)
  }
}
