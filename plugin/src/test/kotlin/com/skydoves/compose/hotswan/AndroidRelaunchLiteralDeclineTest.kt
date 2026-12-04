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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * A relaunched Android app runs its installed APK: every literal patch and swapped class of the
 * session is gone, and a literal save would restate one file over that. The runtime names its process with a
 * `sessionId` on the heartbeat the IDE already sends before a push to a remembered port; the literal path declines
 * once when that process is not the one the last reload landed in.
 */
class AndroidRelaunchLiteralDeclineTest {

  private fun heartbeat(session: String?) =
    """{"timestamp":1786528167454,""" + (session?.let { "\"sessionId\":\"$it\"," } ?: "") +
      """"packageName":"com.example.app"}"""

  @Test fun `the heartbeat names its process, and a runtime older than the field names none`() {
    assertEquals("0a0b0c0d-1e1f", heartbeatSessionId(heartbeat("0a0b0c0d-1e1f")))
    assertNull(heartbeatSessionId(heartbeat(null)))
    assertNull("an empty id is no id", heartbeatSessionId(heartbeat("")))
  }

  @Test fun `only a known process other than the one a reload landed in is a relaunch`() {
    val watch = AndroidSessionWatch()
    assertFalse("before any landing, nothing is declined", watch.relaunched("p2"))
    watch.landed("p1")
    assertFalse(watch.relaunched("p1"))
    assertTrue(watch.relaunched("p2"))
    assertFalse("an unreadable session keeps today's path", watch.relaunched(null))
    watch.landed(null)
    assertEquals("an unreadable landing keeps the one before", "p1", watch.landedIn())
    watch.landed("p2")
    assertFalse(watch.relaunched("p2"))
  }

  @Test fun `the same app in a new process reads as a relaunch through the real probe`() {
    // The positive control: process P1 took the reload, process P2 is the same package after a relaunch. Both answer
    // the same package, so the admission test lets P2 through; only the session tells them apart.
    val watch = AndroidSessionWatch()
    withHeartbeat(heartbeat("P1")) { port ->
      assertTrue(peerIsExpectedApp(probePeerPackageName(port, 3_000), "com.example.app"))
      watch.landed(probePeerHeartbeat(port, 3_000)?.let(::heartbeatSessionId))
    }
    withHeartbeat(heartbeat("P2")) { port ->
      assertTrue(peerIsExpectedApp(probePeerPackageName(port, 3_000), "com.example.app"))
      assertTrue(watch.relaunched(probePeerHeartbeat(port, 3_000)?.let(::heartbeatSessionId)))
    }
  }

  @Test fun `the decline is asked only after a landing, and names a relaunch only`() {
    val watch = AndroidSessionWatch()
    var asked = 0
    val now = { session: String? -> { asked++; session } }
    assertNull("no landing yet: nothing to compare, and no heartbeat spent", androidLiteralDecline(true, watch, now("p2")))
    assertEquals(0, asked)
    watch.landed("p1")
    assertNull("not asked for (no Android leg, or another caller)", androidLiteralDecline(false, watch, now("p2")))
    assertEquals(0, asked)
    assertNull("the same process", androidLiteralDecline(true, watch, now("p1")))
    assertEquals(ANDROID_LITERAL_RELAUNCH_DECLINE, androidLiteralDecline(true, watch, now("p2")))
    assertNull("an unreadable process keeps today's path", androidLiteralDecline(true, watch, now(null)))
    System.setProperty("hotswan.androidRelaunchDecline", "false")
    try {
      assertNull("the switch off", androidLiteralDecline(true, watch, now("p2")))
    } finally {
      System.clearProperty("hotswan.androidRelaunchDecline")
    }
  }

  @Test fun `the switch reads its property`() {
    assertTrue(androidRelaunchDeclineEnabled())
    System.setProperty("hotswan.androidRelaunchDecline", "false")
    try {
      assertFalse(androidRelaunchDeclineEnabled())
    } finally {
      System.clearProperty("hotswan.androidRelaunchDecline")
    }
  }

  @Test fun `the literal push declines before any leg, and landings are recorded where reloads land`() {
    val service = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").replace(Regex("""\s+"""), " ")
    val patch = service.substringAfter("fun runLiteralPatch(")
    val declineAt = patch.indexOf("androidLiteralDecline(declineAfterRelaunch && android != null, androidSessionWatch)")
    assertTrue("the decline is asked", declineAt > 0)
    assertTrue("...before the frame is built, so no leg is pushed", declineAt < patch.indexOf("val frame = buildLiteralPatchFrame("))
    assertTrue("...and returns what it named", patch.contains("?.let { return Result(false, null, it, literalDecline = it) }"))
    assertTrue("the forward keeps the process it heard", service.contains("lastAndroidSession = primarySession"))
    val flow = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt").replace(Regex("""\s+"""), " ")
    assertTrue(flow.contains("hotReload.runLiteralPatch(patches, types, declineAfterRelaunch = true, iosKeys = iosKeys)"))
    assertTrue("a decline is logged as one", flow.contains("log(\"literal fast path declined (reason=\${patchResult.literalDecline}) — using the structural reload\")"))
    assertTrue("a literal patch that landed records its process", flow.contains("if (literalPlan.includeAndroid) hotReload.noteAndroidReloadLanded()"))
    assertTrue(
      "a structural reload records it only when the whole reload landed",
      flow.contains("if (result.ok && !result.partial && !result.legSkipped) hotReload.noteAndroidReloadLanded()"),
    )
  }

  private fun withHeartbeat(reply: String, block: (Int) -> Unit) {
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      val serving = thread(isDaemon = true) {
        runCatching {
          while (!server.isClosed) {
            server.accept().use { socket ->
              val input = DataInputStream(socket.getInputStream())
              if (input.readByte() == FRAME_TYPE_HEARTBEAT) {
                input.readFully(ByteArray(input.readInt()))
                val body = reply.toByteArray(Charsets.UTF_8)
                DataOutputStream(socket.getOutputStream()).apply {
                  writeByte(FRAME_TYPE_HEARTBEAT.toInt())
                  writeInt(body.size)
                  write(body)
                  flush()
                }
              }
            }
          }
        }
      }
      block(server.localPort)
      server.close()
      serving.join(2_000)
    }
  }

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    error("$relative not found")
  }
}
