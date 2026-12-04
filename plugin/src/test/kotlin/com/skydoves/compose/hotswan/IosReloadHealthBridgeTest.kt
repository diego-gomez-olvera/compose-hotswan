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

import com.skydoves.compose.hotswan.bridge.IOS_RELOAD_HEALTH_PORT_UNRESOLVED
import com.skydoves.compose.hotswan.bridge.IosReloadHealthClient
import com.skydoves.compose.hotswan.bridge.ReloadHealthTarget
import com.skydoves.compose.hotswan.bridge.aggregateReloadHealth
import com.skydoves.compose.hotswan.bridge.iosReloadHealthTargetLabel
import com.skydoves.compose.hotswan.bridge.pollReloadHealthTarget
import com.skydoves.compose.hotswan.bridge.resolveReloadHealthTargets
import com.skydoves.compose.hotswan.bridge.unreachableReloadHealthReason
import com.skydoves.compose.hotswan.stats.ReloadHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * The iOS leg of `/api/reload-health` (the `0x1D`/`0x1E` health frame against the KN simulator
 * server's crash-backstop containment ledger): target resolution from an `iossim:<UDID>` selection,
 * the honest containment→[ReloadHealth] mapping, aggregation next to the Android/Desktop legs, and
 * graceful degrade: no server, or an older runtime without the frame, makes the leg report
 * unavailable, never an error.
 */
class IosReloadHealthBridgeTest {

  private val androidPort = 8641
  private val android = "emulator-5554"
  private val udid = "0A1B2C3D-4E5F-6789-ABCD-EF0123456789"
  private val iosSerial = IOS_SERIAL_PREFIX + udid

  // ───────────────────────────── which server(s) to poll ─────────────────────────────

  @Test fun `an ios-only session polls the simulator server on its DISCOVERED port`() {
    assertEquals(
      listOf(ReloadHealthTarget(iosReloadHealthTargetLabel(udid), 8603, ios = true)),
      resolveReloadHealthTargets(listOf(iosSerial), androidPort, resolveIosPort = { u ->
        assertEquals("the resolver must get the BARE udid (iossim: prefix stripped)", udid, u)
        8603
      }),
    )
  }

  @Test fun `an undiscoverable ios server still yields a target (reported unavailable, never dropped)`() {
    assertEquals(
      listOf(ReloadHealthTarget(iosReloadHealthTargetLabel(udid), IOS_RELOAD_HEALTH_PORT_UNRESOLVED, ios = true)),
      resolveReloadHealthTargets(listOf(iosSerial), androidPort, resolveIosPort = { null }),
    )
  }

  @Test fun `all three legs selected polls android first, then desktop, then ios`() {
    assertEquals(
      listOf(
        ReloadHealthTarget("android", androidPort),
        ReloadHealthTarget("desktop", DESKTOP_INTERPRETER_PORT),
        ReloadHealthTarget(iosReloadHealthTargetLabel(udid), 8605, ios = true),
      ),
      resolveReloadHealthTargets(listOf(android, DESKTOP_DEVICE_SERIAL, iosSerial), androidPort) { 8605 },
    )
  }

  @Test fun `two selected simulators get one leg each`() {
    val udid2 = "FFFFFFFF-1111-2222-3333-444444444444"
    val ports = mapOf(udid to 8601, udid2 to 8602)
    assertEquals(
      listOf(
        ReloadHealthTarget(iosReloadHealthTargetLabel(udid), 8601, ios = true),
        ReloadHealthTarget(iosReloadHealthTargetLabel(udid2), 8602, ios = true),
      ),
      resolveReloadHealthTargets(listOf(iosSerial, IOS_SERIAL_PREFIX + udid2), androidPort) { ports[it] },
    )
  }

  @Test fun `android-only and desktop-only resolutions are untouched by the default ios resolver`() {
    assertEquals(
      listOf(ReloadHealthTarget("android", androidPort)),
      resolveReloadHealthTargets(listOf(android), androidPort),
    )
    assertEquals(
      listOf(ReloadHealthTarget("desktop", DESKTOP_INTERPRETER_PORT)),
      resolveReloadHealthTargets(listOf(DESKTOP_DEVICE_SERIAL), androidPort),
    )
  }

  // ───────────────── the containment→ReloadHealth mapping (parse) ─────────────────

  @Test fun `a containment payload maps onto ReloadHealth honestly`() {
    val health = IosReloadHealthClient.parse(
      """{"containedCount":2,"lastContainedAt":1753900000000,"lastContainedKey":"IllegalStateException","reloadGeneration":7}""",
    )
    assertEquals(
      ReloadHealth(
        // A containment is a caught crash: the backstop swallowed it to keep the app alive.
        caughtCount = 2,
        firstClass = "IllegalStateException",
        // A reported containment means the process survived by construction (the unrecoverable
        // loop-guard shape aborts the app, leaving this leg unreachable instead).
        recoverable = true,
        // Not a signature change: claiming reloadAttributable would tell the user "rebuild+reinstall".
        reloadAttributable = false,
      ),
      health,
    )
  }

  @Test fun `a clean payload maps to zero caught and not recoverable`() {
    assertEquals(
      ReloadHealth(caughtCount = 0, firstClass = null, recoverable = false, reloadAttributable = false),
      IosReloadHealthClient.parse("""{"containedCount":0,"reloadGeneration":3}"""),
    )
  }

  @Test fun `optional fields may be absent (clean device omits them)`() {
    val health = IosReloadHealthClient.parse("""{"containedCount":1,"reloadGeneration":1}""")
    assertEquals(1, health?.caughtCount)
    assertNull(health?.firstClass)
  }

  @Test fun `unknown extra fields and a missing reloadGeneration are tolerated`() {
    val health = IosReloadHealthClient.parse(
      """{"future":"field","containedCount":1,"lastContainedKey":"ClassCastException","somethingElse":[1,2]}""",
    )
    assertEquals(1, health?.caughtCount)
    assertEquals("ClassCastException", health?.firstClass)
  }

  @Test fun `a payload without containedCount is unparseable (null, not a fabricated zero)`() {
    assertNull(IosReloadHealthClient.parse("""{"reloadGeneration":1}"""))
    assertNull(IosReloadHealthClient.parse("not json at all"))
    assertNull(IosReloadHealthClient.parse(""))
  }

  // ───────────────────────── aggregation with an iOS leg ─────────────────────────

  private fun iosTarget(port: Int = 8601) = ReloadHealthTarget(iosReloadHealthTargetLabel(udid), port, ios = true)

  @Test fun `an ios containment degrades the aggregate and names the contained class`() {
    val agg = aggregateReloadHealth(
      listOf(
        ReloadHealthTarget("android", androidPort) to ReloadHealth(0, null, false),
        iosTarget() to ReloadHealth(1, "IllegalStateException", recoverable = true),
      ),
    )
    assertTrue(agg.available)
    assertEquals(1, agg.caughtCount)
    assertTrue("a containment on the iOS leg must never be masked by a clean Android leg", agg.degraded)
    assertEquals("IllegalStateException", agg.firstClass)
    assertTrue(agg.recoverable)
    assertFalse(agg.reloadAttributable)
  }

  @Test fun `an unreachable ios leg does not hide a live android leg`() {
    val agg = aggregateReloadHealth(
      listOf(
        ReloadHealthTarget("android", androidPort) to ReloadHealth(0, null, false),
        iosTarget(IOS_RELOAD_HEALTH_PORT_UNRESOLVED) to null,
      ),
    )
    assertTrue(agg.available)
    assertFalse(agg.degraded)
  }

  @Test fun `an ios-only session with no reachable server is available=false with an ios-shaped reason`() {
    val targets = listOf(iosTarget(IOS_RELOAD_HEALTH_PORT_UNRESOLVED))
    assertFalse(aggregateReloadHealth(targets.map { it to null }).available)
    assertEquals(
      "could not reach the iOS simulator app (is it running with a HotSwan reload server?)",
      unreachableReloadHealthReason(targets),
    )
  }

  @Test fun `the multi-leg unreachable reason names the ios leg alongside the others`() {
    val reason = unreachableReloadHealthReason(
      listOf(ReloadHealthTarget("android", androidPort), iosTarget(8601)),
    )
    assertTrue(reason, reason.contains("android:$androidPort"))
    assertTrue(reason, reason.contains("${iosReloadHealthTargetLabel(udid)}:8601"))
  }

  // ─────────────────────── the wire poll (graceful degrade) ───────────────────────

  @Test fun `an unresolved ios target polls unavailable WITHOUT dialing anything`() {
    assertNull(pollReloadHealthTarget(iosTarget(IOS_RELOAD_HEALTH_PORT_UNRESOLVED)))
  }

  @Test fun `polling a live 0x1E-speaking server round-trips the containment ledger`() {
    val payload = """{"containedCount":1,"lastContainedAt":42,"lastContainedKey":"IllegalStateException","reloadGeneration":2}"""
      .toByteArray(Charsets.UTF_8)
    val health = pollAgainstFakeServer(replyType = 0x1E, replyPayload = payload) { port ->
      pollReloadHealthTarget(iosTarget(port))
    }
    assertEquals(ReloadHealth(1, "IllegalStateException", recoverable = true, reloadAttributable = false), health)
  }

  @Test fun `the raw reply keeps what ReloadHealth does not carry, the stopped composition`() {
    val sent = """{"containedCount":1,"lastContainedAt":42,"lastContainedKey":"IllegalStateException","reloadGeneration":2,""" +
      """"runningRecomposers":0}"""
    val json = pollAgainstFakeServer(replyType = 0x1E, replyPayload = sent.toByteArray(Charsets.UTF_8)) { port ->
      IosReloadHealthClient.pollJson(port)
    }
    assertEquals(sent, json)
    assertTrue(IosReloadHealthClient.compositionStopped(json!!))
    assertEquals("IllegalStateException", IosReloadHealthClient.lastContainedKey(json))
  }

  @Test fun `only a zero says the composition has stopped`() {
    val cases = mapOf(
      """{"runningRecomposers":0}""" to true,
      """{"containedCount":1, "runningRecomposers" : 0 ,"reloadGeneration":3}""" to true,
      """{"containedCount":1,"reloadGeneration":3}""" to false,
      """{"runningRecomposers":1}""" to false,
      """{"runningRecomposers":10}""" to false,
      """{"runningRecomposers":01}""" to false,
      "" to false,
    )
    for ((json, stopped) in cases) assertEquals(json, stopped, IosReloadHealthClient.compositionStopped(json))
    assertNull(IosReloadHealthClient.lastContainedKey("""{"containedCount":0}"""))
  }

  @Test fun `an OLD runtime replying its 0x1C op-stream frame degrades to unavailable, never an error`() {
    // A pre-health KN server routes the unknown 0x1D frame to its op-stream handler, which answers an
    // 0x1C Failed frame. The poll must map that to null (leg unavailable): not throw, not fabricate.
    val failedPayload = byteArrayOf(0x03, 0, 0, 0, 0) // RESP_FAILED + empty message, shape-irrelevant
    val health = pollAgainstFakeServer(replyType = 0x1C, replyPayload = failedPayload) { port ->
      IosReloadHealthClient.poll(port)
    }
    assertNull(health)
  }

  @Test fun `no server at all polls unavailable`() {
    val freePort = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { it.localPort } // bound then released: nothing listens now
    assertNull(IosReloadHealthClient.poll(freePort))
  }

  /**
   * One-shot loopback fake of the KN socket server: accepts a single connection, reads the 5-byte
   * request header (+ any declared payload), replies `[replyType][size:4 BE][replyPayload]`, closes.
   * The request's type byte is captured and asserted on the test thread (a worker-thread assertion
   * would be silently swallowed), pinning that the poll really speaks the `0x1D` health frame.
   */
  private fun <T> pollAgainstFakeServer(
    replyType: Int,
    replyPayload: ByteArray,
    poll: (port: Int) -> T,
  ): T {
    val seenRequestType = java.util.concurrent.atomic.AtomicInteger(-1)
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      val worker = thread(isDaemon = true) {
        runCatching {
          server.accept().use { socket ->
            val input = socket.getInputStream()
            val header = ByteArray(5)
            var read = 0
            while (read < 5) {
              val r = input.read(header, read, 5 - read)
              if (r < 0) return@use
              read += r
            }
            seenRequestType.set(header[0].toInt() and 0xFF)
            val declared = ((header[1].toInt() and 0xFF) shl 24) or
              ((header[2].toInt() and 0xFF) shl 16) or
              ((header[3].toInt() and 0xFF) shl 8) or
              (header[4].toInt() and 0xFF)
            var skipped = 0
            while (skipped < declared) {
              val r = input.read(ByteArray(declared - skipped))
              if (r < 0) break
              skipped += r
            }
            val frame = ByteArray(5 + replyPayload.size)
            frame[0] = replyType.toByte()
            frame[1] = (replyPayload.size ushr 24).toByte()
            frame[2] = (replyPayload.size ushr 16).toByte()
            frame[3] = (replyPayload.size ushr 8).toByte()
            frame[4] = replyPayload.size.toByte()
            System.arraycopy(replyPayload, 0, frame, 5, replyPayload.size)
            socket.getOutputStream().apply { write(frame); flush() }
          }
        }
      }
      val result = poll(server.localPort)
      worker.join(5_000)
      assertEquals("the poll must send the 0x1D health request", 0x1D, seenRequestType.get())
      return result
    }
  }
}
