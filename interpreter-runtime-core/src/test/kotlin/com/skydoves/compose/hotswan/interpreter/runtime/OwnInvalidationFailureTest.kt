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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

/**
 * A reload whose own invalidation threw must not be confirmed as clean.
 *
 * `handleReload`'s main-thread invalidation block is wrapped in
 * `catch (e: Exception) { HotLog.e(TAG, "reload recompose failed (classes already swapped; screen
 * may be stale)", e) }`, so the runtime knows the screen may be stale. But the settle that follows
 * reads `RecomposerInvalidator.getCaughtLiveEditErrors`, i.e. Compose's caught-error list, and our
 * throwable is not in it: Compose never saw it. Unless the record carries it separately, the confirm
 * answers `settled = true, caughtCount = 0` and the pusher prints the same
 * `hotReload: rendered … with 0 caught error(s)` as for a perfect reload.
 *
 * These tests are split across two levels, because a pure decision-table test alone cannot show
 * that the production path feeds the table:
 *
 *  - [`the driven seam`][ourInvalidationThrowingIsNeverAGreen] runs the real `handleReload` and
 *    reads the real published record. In the unit environment Compose is not on the classpath, so
 *    `invalidateAllPreservingState` throws an `IllegalStateException` ("…Recomposer not on
 *    classpath") at `HotSwanV2Server.kt`'s bare call, which is the production shape. The throw, the
 *    catch, the settle and the confirm are the shipped ones.
 *  - the rest pin the decision table directly, including the add-only direction (a healthy settle
 *    must be untouched) and the wire-skew direction (a pusher that has never heard of
 *    `invalidationError` must still stop saying `rendered`).
 */
class OwnInvalidationFailureTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  private fun server() = HotSwanV2Server(
    InterpreterDispatcher(ClassTable(), StubArtBridge()),
    javaClass.classLoader!!,
    basePort = freePort(),
    mainThread = ImmediateMainThread,
  )

  private fun error(cls: String, message: String = "", detail: String = "") =
    RecomposerInvalidator.CaughtLiveEditError(
      exceptionClass = cls,
      recoverable = false,
      reloadAttributable = detail.isNotEmpty(),
      detail = detail,
      message = message,
    )

  private fun record(
    generation: Long = 7,
    superseded: Boolean = false,
    caught: List<RecomposerInvalidator.CaughtLiveEditError>? = emptyList(),
    invalidationError: String = "",
  ) = HotSwanV2Server.ReloadSettleRecord(
    generation = generation,
    superseded = superseded,
    recomposerIdle = true,
    settleMs = 240,
    caught = caught,
    invalidationError = invalidationError,
  )

  // ── the driven seam ───────────────────────────────────────────────────────────────────────

  @Test
  fun `a reload whose invalidation THREW is not certified clean`() =
    ourInvalidationThrowingIsNeverAGreen()

  private fun ourInvalidationThrowingIsNeverAGreen() {
    val s = server()
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = emptyMap(),
      ),
    )
    val gen = (reply as Messages.InterpreterReloadResponse.Ok).reloadGeneration
    assertTrue("the runtime must have named a generation to ask about", gen >= 0)

    val confirm = s.buildReloadConfirm(s.awaitSettle(gen, 0))

    // The key assertion: `0` here is the false green, which the pusher renders as
    // `… with 0 caught throwable(s)`.
    assertNotEquals(
      "our invalidation threw — reporting 0 caught is the false green this feature exists to remove",
      0,
      confirm.caughtCount,
    )
    assertTrue("…and it must be a real count, not the -1 'unproven' sentinel", confirm.caughtCount > 0)
    assertTrue(
      "the throwable must be NAMED, not merely counted: ${confirm.invalidationError}",
      confirm.invalidationError.contains("IllegalStateException"),
    )
    // …and it must still be attributable to this push, or the pusher cannot use it.
    assertEquals(gen, confirm.generation)
  }

  // ── the decision table ────────────────────────────────────────────────────────────────────

  @Test
  fun `an OLD pusher, which cannot read invalidationError at all, still stops saying rendered`() {
    // The skew that matters: an older Gradle plugin reads only `settled` + `caughtCount`. A field it
    // cannot see would leave it printing the same false green, so the count has to move too; that is
    // why this is not simply an extra field.
    val c = server().buildReloadConfirm(
      record(caught = emptyList(), invalidationError = "java.lang.IllegalStateException: boom"),
    )
    assertTrue("`settled` stays true — the settle really did run and really did read the list", c.settled)
    assertEquals("the old pusher's `threw` test is `settled && caughtCount > 0`", 1, c.caughtCount)
  }

  @Test
  fun `Compose's own caught error keeps naming priority, and ours is counted alongside it`() {
    // Both can be true at once: the composition threw and our invalidation then threw (or vice
    // versa). Compose's account is the more specific one about the composition, so it keeps the
    // `firstError*` fields, but the count must not silently drop ours.
    val c = server().buildReloadConfirm(
      record(
        caught = listOf(error("java.lang.ClassCastException", message = "Fn1 cannot be cast")),
        invalidationError = "java.lang.IllegalStateException: no running Recomposers",
      ),
    )
    assertEquals("1 caught by Compose + 1 of ours", 2, c.caughtCount)
    assertEquals("java.lang.ClassCastException", c.firstErrorClass)
    assertEquals("Fn1 cannot be cast", c.firstErrorMessage)
    assertTrue(c.invalidationError.contains("no running Recomposers"))
  }

  @Test
  fun `when only WE threw, the fields name OUR throwable rather than leaving them blank`() {
    val c = server().buildReloadConfirm(
      record(caught = emptyList(), invalidationError = "java.lang.IllegalStateException: Compose runtime: not on classpath"),
    )
    assertEquals("java.lang.IllegalStateException", c.firstErrorClass)
    // The class must be split off cleanly even though the message itself contains a colon, the
    // shape the unit environment actually produces.
    assertEquals("Compose runtime: not on classpath", c.firstErrorMessage)
  }

  @Test
  fun `+ONLY — a healthy settle is untouched by any of this`() {
    val c = server().buildReloadConfirm(record(caught = emptyList()))
    assertTrue(c.settled)
    assertEquals("a clean reload must still report exactly 0", 0, c.caughtCount)
    assertEquals("", c.invalidationError)
    assertEquals("", c.firstErrorClass)
    assertEquals("", c.firstErrorMessage)
  }

  @Test
  fun `an unread error list stays UNPROVEN even when our invalidation threw`() {
    // `caught == null` means the settle never got to read the list (a newer reload re-armed). `-1`
    // must never be promoted into a count, not even ours. The pusher reports `render-unconfirmed`,
    // which is still not the false green.
    val c = server().buildReloadConfirm(
      record(caught = null, invalidationError = "java.lang.IllegalStateException: boom"),
    )
    assertFalse(c.settled)
    assertEquals(-1, c.caughtCount)
    assertTrue("…and the fact is still carried for a pusher that can read it", c.invalidationError.isNotBlank())
  }

  // ── the names behind appliedCount ─────────────────────────────────────────────────────────

  @Test
  fun `a class the ART guard REFUSES is named on the reply, not merely subtracted from a count`() {
    // `appliedCount` alone cannot be acted on by the pusher's delivered-class ledger, which is keyed
    // by name: without these the refused class's fingerprint is promoted as delivered, the next
    // build classifies it unchanged, and the edit is lost silently.
    val table = ClassTable().apply { setArtClassProbe { true } }
    val s = HotSwanV2Server(
      InterpreterDispatcher(table, StubArtBridge()),
      javaClass.classLoader!!,
      basePort = freePort(),
      mainThread = ImmediateMainThread,
    )
    // A stateful Kotlin `object`: DEX-resident and not shadow-register-eligible (a second identity
    // would split its state), so the table refuses it on purpose.
    val refused = statefulObjectBytes("com/example/StatefulObject")
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf(
          "com/example/StatefulObject" to java.util.Base64.getEncoder().encodeToString(refused),
        ),
      ),
    ) as Messages.InterpreterReloadResponse.Ok

    // `reloadedCount` counts what the table actually took, not what the push carried: the IDE's
    // "applied" number is scraped from the `reloadedCount=` marker, so counting a refused class there
    // would be a false green. The name assertion below is the part this test exists for.
    assertEquals("a refused class is not counted as reloaded", 0, reply.reloadedCount)
    assertEquals("…and refused", 0, reply.appliedCount)
    assertEquals(
      "the pusher needs the NAME to keep it out of the delivered ledger",
      listOf("com/example/StatefulObject"),
      reply.refusedClasses,
    )
  }

  @Test
  fun `a class the app already holds byte for byte is not named as refused`() {
    // A class kept out of the pusher's delivered record is re-sent with the APK's own bytes on every reload, and
    // naming each byte-identical copy as refused would print `partial ... rebuild + reinstall to apply` on every
    // reload, for edits that had all applied. Not naming it lets the pusher record the class as delivered
    // (`HeldRideAlongNotRefusedTest` covers the table's half).
    val bytes = statefulObjectBytes("com/example/StatefulObject")
    val digest = ClassTable.sha256Hex(bytes)
    val table = ClassTable().apply {
      setArtClassProbe { true }
      setInstallDigestProbe { if (it == "com/example/StatefulObject") digest else null }
    }
    val s = HotSwanV2Server(
      InterpreterDispatcher(table, StubArtBridge()),
      javaClass.classLoader!!,
      basePort = freePort(),
      mainThread = ImmediateMainThread,
    )
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf("com/example/StatefulObject" to java.util.Base64.getEncoder().encodeToString(bytes)),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals("nothing was taken in: the app already runs these bytes", 0, reply.appliedCount)
    assertTrue("and nothing was refused: ${reply.refusedClasses}", reply.refusedClasses.isEmpty())
  }

  @Test
  fun `+ONLY — a push the table TAKES names nothing as refused`() {
    val table = ClassTable().apply { setArtClassProbe { false } }
    val s = HotSwanV2Server(
      InterpreterDispatcher(table, StubArtBridge()),
      javaClass.classLoader!!,
      basePort = freePort(),
      mainThread = ImmediateMainThread,
    )
    val bytes = statefulObjectBytes("com/example/BrandNew")
    val reply = s.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf("com/example/BrandNew" to java.util.Base64.getEncoder().encodeToString(bytes)),
      ),
    ) as Messages.InterpreterReloadResponse.Ok
    assertEquals(1, reply.appliedCount)
    assertTrue("a healthy push must report an EMPTY refusal list", reply.refusedClasses.isEmpty())
  }

  /** A Kotlin-`object`-shaped class: an `INSTANCE` static plus mutable instance state. */
  private fun statefulObjectBytes(internalName: String): ByteArray {
    val cw = org.objectweb.asm.ClassWriter(
      org.objectweb.asm.ClassWriter.COMPUTE_MAXS or org.objectweb.asm.ClassWriter.COMPUTE_FRAMES,
    )
    cw.visit(
      org.objectweb.asm.Opcodes.V11,
      org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_FINAL,
      internalName,
      null,
      "java/lang/Object",
      null,
    )
    cw.visitField(
      org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC or
        org.objectweb.asm.Opcodes.ACC_FINAL,
      "INSTANCE",
      "L$internalName;",
      null,
      null,
    ).visitEnd()
    cw.visitField(org.objectweb.asm.Opcodes.ACC_PRIVATE, "counter", "I", null, null).visitEnd()
    val getC = cw.visitMethod(
      org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_FINAL,
      "getCounter",
      "()I",
      null,
      null,
    )
    getC.visitCode()
    getC.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0)
    getC.visitFieldInsn(org.objectweb.asm.Opcodes.GETFIELD, internalName, "counter", "I")
    getC.visitInsn(org.objectweb.asm.Opcodes.IRETURN)
    getC.visitMaxs(1, 1)
    getC.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  // ── the rendering of our throwable ────────────────────────────────────────────────────────

  @Test
  fun `describeOwnFailure always yields a parseable class, even with no message`() {
    val s = server()
    val noMessage = s.describeOwnFailure(IllegalStateException())
    assertTrue(noMessage.startsWith("java.lang.IllegalStateException"))
    val c = s.buildReloadConfirm(record(caught = emptyList(), invalidationError = noMessage))
    assertEquals(
      "a throwable with no message must still name its class, never an empty accusation",
      "java.lang.IllegalStateException",
      c.firstErrorClass,
    )
  }

  @Test
  fun `describeOwnFailure flattens a multi-line message — it becomes ONE IDE log line`() {
    val flat = server().describeOwnFailure(RuntimeException("line one\nline two\rline three"))
    assertFalse("a newline would break the marker line: $flat", flat.contains('\n'))
    assertFalse(flat.contains('\r'))
    assertTrue(flat.contains("line one"))
    assertTrue(flat.contains("line two"))
  }

  @Test
  fun `describeOwnFailure caps a pathological message rather than shipping a novel`() {
    val flat = server().describeOwnFailure(RuntimeException("x".repeat(10_000)))
    assertTrue("must be capped: ${flat.length}", flat.length < 1_000)
    assertTrue(flat.startsWith("java.lang.RuntimeException"))
  }
}
