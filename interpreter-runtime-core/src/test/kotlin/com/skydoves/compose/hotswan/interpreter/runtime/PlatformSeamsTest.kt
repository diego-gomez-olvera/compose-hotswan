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
import org.junit.Test

/**
 * Pins the platform seams the runtime depends on:
 *  - [PortFilePersistence]: the server's port-discovery publication. [NoOpPortFilePersistence] (the
 *    desktop / single-app default) writes nothing; the interface contract is honoured by any impl.
 *  - [ArtBridgePlatform]: the ART-runtime values [ReflectionArtBridge] gates on. On the host JVM
 *    (no `android.os.Build`, so `sdkInt` reads 0) the spreader stays enabled and the API floor is a
 *    stable constant.
 */
class PlatformSeamsTest {

  // ---- PortFilePersistence ----

  @Test fun `NoOp port persistence writes nothing and never throws`() {
    assertFalse("desktop default publishes no discovery record", NoOpPortFilePersistence.writePort(8601))
    NoOpPortFilePersistence.deletePort() // must not throw
  }

  private class RecordingPortFile : PortFilePersistence {
    var written: Int? = null
    var deleted = false
    override fun writePort(port: Int): Boolean {
      written = port
      return true
    }
    override fun deletePort() { deleted = true }
  }

  @Test fun `a PortFilePersistence receives the bound port then a delete`() {
    val pf = RecordingPortFile()
    assertTrue(pf.writePort(8603))
    assertEquals(8603, pf.written)
    assertFalse(pf.deleted)
    pf.deletePort()
    assertTrue(pf.deleted)
  }

  // ---- ArtBridgePlatform ----

  @Test fun `TIRAMISU floor is API 33`() {
    assertEquals(33, ArtBridgePlatform.TIRAMISU_SDK)
  }

  @Test fun `host JVM reports SDK 0 and therefore keeps the spreader fast-path enabled`() {
    // `:interpreter-runtime-core` is a pure kotlin("jvm") module: there is no android.jar on the test
    // runtime classpath at all, not even a stub, so the reflective read throws and defaults to 0.
    assertEquals("no android.os.Build to read → SDK 0", 0, ArtBridgePlatform.sdkInt)
    assertTrue("SDK 0 (host) must keep the spreader enabled — unchanged test behaviour", ArtBridgePlatform.spreaderApiSafe)
  }

  /**
   * What every host-run test in this module silently depends on.
   *
   * [ArtBridgePlatform.isHostJvm] decides which platform's wording `HotSwanV2Server` replies with, and
   * it is `true` here, so a test that constructs a server without saying otherwise is asserting
   * against the desktop branch. If `android.jar` ever joins this module's `testRuntimeClasspath`, the
   * predicate flips and many tests would quietly start asserting the Android sentence instead. This
   * fails first and says so.
   *
   * This half only pins the environment. The derivation itself is pinned below, separately, because
   * an assertion phrased in terms of `Class.forName("android.os.Build")` would merely re-evaluate
   * `isHostJvm`'s own definition and pass under any derivation at all.
   */
  @Test fun `isHostJvm is true here, so every server test asserts the desktop wording by default`() {
    assertTrue(
      "no android.os.Build on this classpath ⇒ host. If this ever fails, every server test in the " +
        "module just changed which platform's message it asserts against.",
      ArtBridgePlatform.isHostJvm,
    )
  }

  /**
   * `isHostJvm` must answer class presence, never the SDK level.
   *
   * The live value cannot tell the two derivations apart: on a host JVM `!hasBuildClass` and
   * `sdkInt == 0` both answer `true`, so a wrong derivation would only ever surface on a device. The
   * pure seam removes that blind spot. [ArtBridgePlatform.sdkInt] is passed a deliberately absurd
   * value: under the correct derivation it is ignored, and under an `sdkInt`-based one the second
   * case inverts.
   *
   * Why it matters: if a desktop platform actual ever reports a nonzero `sdkInt` so the ART quirk
   * gates read permissive, an `sdkInt == 0` derivation would classify desktop as a device and show
   * the Android remedy ("rebuild + reinstall") to a user with nothing to reinstall.
   */
  @Test fun `the isHostJvm derivation ignores sdkInt entirely`() {
    assertFalse(
      "android.os.Build present ⇒ device, whatever the SDK level says",
      ArtBridgePlatform.deriveIsHostJvm(hasBuildClass = true, sdkInt = 9999),
    )
    assertTrue(
      "android.os.Build absent ⇒ host, EVEN AT A HIGH sdkInt. This is the case a `sdkInt == 0` " +
        "derivation fails, and the reason the parameter is accepted and ignored.",
      ArtBridgePlatform.deriveIsHostJvm(hasBuildClass = false, sdkInt = 9999),
    )
    assertFalse("…and at 0 too", ArtBridgePlatform.deriveIsHostJvm(hasBuildClass = true, sdkInt = 0))
    assertTrue(ArtBridgePlatform.deriveIsHostJvm(hasBuildClass = false, sdkInt = 0))
  }

  @Test fun `readSystemProperty is null-safe off a device`() {
    // No android.os.SystemProperties provider on the host classpath → null, never a throw.
    ArtBridgePlatform.readSystemProperty("debug.hotswan.spreaderCache")
  }

  // ---- MainThreadExecutor ----

  private class RecordingMainThread : MainThreadExecutor {
    val posts = mutableListOf<String>()
    override fun post(action: () -> Unit) {
      posts += "post"
      action()
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      posts += "delayed:$delayMs"
      action()
    }
  }

  @Test fun `MainThreadExecutor routes post and postDelayed (delay carried) and runs the action`() {
    val mt = RecordingMainThread()
    var ran = 0
    mt.post { ran++ }
    mt.postDelayed(120L) { ran++ }
    assertEquals(listOf("post", "delayed:120"), mt.posts)
    assertEquals("both actions executed", 2, ran)
  }

  @Test fun `desktop server binds a distinct default port ABOVE the Android interpreter scan window`() {
    // Desktop KMP coexistence invariant: the in-process desktop HotSwanV2Server must not share the
    // Android port. An adb-forwarded Android server occupies host 8601, so a shared port would let
    // one target bury the other. installInterpreterBaselineDesktop() defaults basePort to this.
    val interp = com.skydoves.compose.hotswan.protocol.Protocol.DEFAULT_INTERPRETER_PORT
    val desktop = com.skydoves.compose.hotswan.protocol.Protocol.DEFAULT_DESKTOP_PORT
    assertEquals(8621, desktop)
    assertTrue("desktop + interpreter default ports must differ", desktop != interp)
    // Drift guard: the desktop port must sit above HotSwanV2Server's [interp, interp+
    // PORT_SCAN_RANGE) scan window (8601..8620); otherwise a future widening of PORT_SCAN_RANGE could make an
    // Android multi-app server port-scan onto the desktop's port. This test fails if that ever happens.
    assertTrue(
      "desktop port ($desktop) must clear the interpreter scan window [interp, interp+${HotSwanV2Server.PORT_SCAN_RANGE})",
      desktop >= interp + HotSwanV2Server.PORT_SCAN_RANGE,
    )
  }
}
