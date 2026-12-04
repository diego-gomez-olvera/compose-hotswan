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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.util.Base64

/**
 * A restart must not silently discard every prior edit behind a green reply.
 *
 * The host's push diff is stateful. `EmittedClassFingerprint` promotes a class's fingerprint into a committed
 * file once a push is confirmed, and the push filters then drop every class whose bytes still hash to that
 * value, so an already-delivered class is never sent again. That is correct only while the process it was
 * delivered into is alive: when the app dies, every hot-swapped class reverts to its install-time DEX body, and
 * nothing resets those fingerprint files. `RestartRequired` is itself served by `am force-stop` + a `monkey`
 * LAUNCHER relaunch of the same APK, so HotSwan's own recovery path is a full edit-discarding restart.
 *
 * The `Ok` reply therefore carries a process identity the host can compare, the Android counterpart of iOS's
 * `OpStreamReloadResponse.Ok.imageId` for `dlopen`'d warm-restart images.
 *
 * These tests pin the three properties a host needs to act on it, and the one it needs in order not to
 * over-act: the token must differ across processes, must be stable within one, must ride the reply, and must
 * advance whenever the delivered set is dropped.
 */
class RestartIdentityTest {

  /** Drops the recompose posts: androidx.compose is not on this module's test classpath. */
  private object DroppingMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  @Before fun resetGlobalLatches() {
    ReloadCrashBackstop.resetForTest()
  }

  private fun server(table: ClassTable = ClassTable()) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = 0,
    portScanRange = 1,
    mainThread = DroppingMainThread,
  )

  private fun facadeBytes(name: String, value: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
      "X",
      "I",
      null,
      value,
    ).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun request(buildId: String, vararg classes: Pair<String, ByteArray>) =
    Messages.InterpreterReloadRequest(
      buildId = buildId,
      compilerPluginVersion = "test",
      interpClasses = classes.associate { (n, b) -> n to Base64.getEncoder().encodeToString(b) },
    )

  private fun reload(s: HotSwanV2Server, buildId: String = "b1", value: Int = 1) =
    s.handleReload(request(buildId, "com/app/ColorKt" to facadeBytes("com/app/ColorKt", value)))
      as Messages.InterpreterReloadResponse.Ok

  // ── the identity ────────────────────────────────────────────────────────────────────────────

  /**
   * The load-bearing property. Two `HotSwanV2Server`s stand in for two app processes (exactly one is constructed
   * per process); if their tokens matched, a host comparing them would conclude "same process, my delivered-set
   * is still valid" after a restart that had just thrown that set away.
   */
  @Test fun `two processes report different identities`() {
    assertNotEquals(
      "a restart MUST be distinguishable — this comparison is the entire mechanism",
      server().imageId,
      server().imageId,
    )
  }

  /**
   * The opposite failure, and just as bad: a token that churns within one process would make every push look
   * like a restart, invalidating the delivered-set on every save and defeating the push diff (the reason the
   * fingerprints exist).
   */
  @Test fun `one process reports a stable identity across reloads`() {
    val s = server()
    val first = reload(s, value = 1).imageId
    val second = reload(s, value = 2).imageId
    assertNotNull(first)
    assertEquals("the same live process must keep one identity", first, second)
    assertEquals("…and it must be the server's own", s.imageId, second)
  }

  @Test fun `the reply is attributable to the server that answered`() {
    val s = server()
    val ok = reload(s)
    assertEquals(s.imageId, ok.imageId)
    assertTrue("the token must be non-blank to be comparable", !ok.imageId.isNullOrBlank())
  }

  /**
   * The token names the delivered-set epoch, not merely the process. A buildId mismatch wipes the ClassTable
   * in-process (the host's committed fingerprints stop describing this server at that instant), so the epoch
   * advances. The same branch currently latches `RESTART_REQUIRED_SENTINEL`, so no later `Ok` can observe it;
   * pinned anyway, because a future wipe path that skipped the bump would silently re-open the hole with the
   * contract still reading true.
   */
  @Test fun `wiping the delivered set advances the identity`() {
    val s = server()
    reload(s, buildId = "build-A")
    val before = s.imageId
    val second = s.handleReload(
      request("build-B", "com/app/ColorKt" to facadeBytes("com/app/ColorKt", 9)),
    )
    assertTrue(
      "a buildId change must still latch RestartRequired",
      second is Messages.InterpreterReloadResponse.RestartRequired,
    )
    assertNotEquals("the delivered set was dropped, so the epoch must advance", before, s.imageId)
  }

  /** The token is opaque to consumers but must not be trivially collidable across processes. */
  @Test fun `identities are drawn from a wide space, not a small counter`() {
    val tokens = (1..16).map { server().imageId }
    assertEquals("16 processes, 16 distinct tokens", 16, tokens.toSet().size)
    assertTrue("shape is <nonce>@<epoch>; got ${tokens.first()}", tokens.first().endsWith("@0"))
    assertTrue(tokens.first().length > 8)
  }
}
