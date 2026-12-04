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
import java.net.SocketException

/**
 * A missing INTERNET permission must be reported as exactly that.
 *
 * An Android process without `android.permission.INTERNET` cannot call `socket(2)` at all, not even for
 * loopback, so `HotSwanV2Server.start()` dies at `socket.reuseAddress = true` with
 * `java.net.SocketException: socket failed: EPERM (Operation not permitted)` before any bind is attempted. A
 * generic "start failed (ports in use, or other bind failure)" warning would leave the app looking healthy while
 * its entire push path is dead, and would name port exhaustion, the one cause that can never reach that catch
 * because `start()` handles every `BindException` itself.
 *
 * These tests assert on content, not on wording, so the message can be rephrased but cannot lose the three
 * things a user needs: what is missing, what it costs, and the single edit that fixes it.
 */
class ServerStartFailureAdvisoryTest {

  /** The exact throwable a device produces, cause chain and all. */
  private fun measuredEpermFailure(): Throwable = SocketException(
    "socket failed: EPERM (Operation not permitted)",
  ).apply { initCause(RuntimeException("android.system.ErrnoException: socket failed: EPERM (Operation not permitted)")) }

  // ─── Detection ────────────────────────────────────────────────────────────────────────────────

  @Test fun `the EPERM socket failure is recognised`() {
    assertTrue(ServerStartFailureAdvisory.isSocketPermissionDenied(measuredEpermFailure()))
  }

  @Test fun `EPERM is recognised when it is only in the cause, not the top frame`() {
    // The wrapper that reaches HotSwanRoot need not be the frame that names the errno.
    val wrapped = IllegalStateException("could not start the reload server", measuredEpermFailure())
    assertTrue(ServerStartFailureAdvisory.isSocketPermissionDenied(wrapped))
  }

  @Test fun `an unrelated failure is not blamed on the permission`() {
    assertFalse(
      "a wrong diagnostic is worse than a generic one — it sends the user to fix something that " +
        "is not broken",
      ServerStartFailureAdvisory.isSocketPermissionDenied(
        IllegalArgumentException("port out of range:70000"),
      ),
    )
    assertFalse(ServerStartFailureAdvisory.isSocketPermissionDenied(null))
  }

  @Test fun `EACCES is deliberately NOT claimed as the permission`() {
    // EACCES is what a privileged port (< 1024) yields; HotSwan's window starts at 8601, so guessing here would
    // be a misleading diagnosis.
    assertFalse(
      ServerStartFailureAdvisory.isSocketPermissionDenied(
        SocketException("bind failed: EACCES (Permission denied)"),
      ),
    )
  }

  @Test fun `a cyclic cause chain terminates instead of hanging the startup thread`() {
    val a = RuntimeException("a")
    val b = RuntimeException("b", a)
    a.initCause(b) // self-referential through b: legal to build, fatal to walk naively.

    assertFalse(ServerStartFailureAdvisory.isSocketPermissionDenied(a))
  }

  // ─── The message ──────────────────────────────────────────────────────────────────────────────

  @Test fun `the permission message names the permission, the cost, and the fix`() {
    val message = ServerStartFailureAdvisory.describe(measuredEpermFailure())

    assertTrue("it must name the permission", message.contains("android.permission.INTERNET"))
    assertTrue("…and print the line to paste", message.contains("<uses-permission android:name=\"android.permission.INTERNET\" />"))
    assertTrue("…and say WHERE to paste it", message.contains("src/debug/AndroidManifest.xml"))
    assertTrue(
      "…and say what it costs: 'permission denied' alone does not tell a user hot reload is over",
      message.contains("HOT RELOAD IS OFF"),
    )
    assertTrue("…and why nothing else looks wrong", message.contains("launches and runs normally"))
    assertTrue(
      "…and pre-empt the obvious objection to a dev tool wanting INTERNET",
      message.contains("loopback") && message.contains("sends nothing off the device"),
    )
    assertTrue("…and reassure about release builds", message.contains("Release builds are unaffected"))
  }

  @Test fun `the generic message says the cost and refuses to blame a busy port`() {
    val message = ServerStartFailureAdvisory.describe(IllegalArgumentException("port out of range:70000"))

    assertTrue(message.contains("HOT RELOAD IS OFF"))
    assertTrue("it must identify the actual failure", message.contains("port out of range:70000"))
    assertTrue("…by type as well as text", message.contains("java.lang.IllegalArgumentException"))
    assertTrue(
      "the message this replaced blamed 'all ports 8601..8620 in use', which start() handles " +
        "itself and can never throw — the replacement must not repeat that",
      message.contains("NOT a busy port"),
    )
    assertFalse("…so no port range may appear at all", message.contains("8601"))
  }

  @Test fun `the generic message survives a throwable with no message, and a null`() {
    assertTrue(ServerStartFailureAdvisory.describe(SocketException()).contains("java.net.SocketException"))
    assertTrue(ServerStartFailureAdvisory.describe(null).contains("cause unavailable"))
  }

  @Test fun `the two branches are actually different messages`() {
    assertEquals(
      ServerStartFailureAdvisory.missingPermissionMessage(),
      ServerStartFailureAdvisory.describe(measuredEpermFailure()),
    )
    assertFalse(
      ServerStartFailureAdvisory.describe(IllegalStateException("something else"))
        .contains("android.permission.INTERNET"),
    )
  }
}
