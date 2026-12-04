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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * A read timeout must not tell the user to re-check the connection it just proved works.
 *
 * `sendAndReceive` connects with the blocking `Socket(InetAddress, port)` constructor (no connect
 * timeout), so a `SocketTimeoutException` can only come from `soTimeout`, after the TCP connect
 * succeeded. A read timeout therefore proves the forward is up and the app accepted the connection;
 * the usual cause is Android's cached-process freezer on a background app.
 *
 * Two seams are covered:
 *  - the pure wording ([HotReloadMarkers.readTimeout]), both legs and both remedies;
 *  - the real `@TaskAction` against a loopback server that accepts and then says nothing, asserting
 *    which marker comes out, so a catch that is never wired cannot pass.
 */
class ReadTimeoutRemedyTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: SilentApp? = null

  @After fun tearDown() {
    server?.close()
  }

  /**
   * Accepts, optionally answers the heartbeat (`0x03`), and never answers the reload (`0x11`): the
   * wire behaviour of an app Android has frozen, or one whose main thread is stuck.
   *
   * [answerHeartbeat] selects the remedy: `false` models the frozen process (nothing answers), `true`
   * the awake-but-wedged one (the identity probe got through).
   */
  private class SilentApp(val answerHeartbeat: Boolean) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val held = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val s = socket.accept()
          held += s
          val input = DataInputStream(s.getInputStream())
          val type = input.readByte()
          val size = input.readInt()
          DataInputStream(s.getInputStream()).readFully(ByteArray(size))
          if (type == FRAME_TYPE_HEARTBEAT && answerHeartbeat) {
            val json = """{"kind":"heartbeat","sessionId":"s1"}""".toByteArray(Charsets.UTF_8)
            s.getOutputStream().write(
              byteArrayOf(
                FRAME_TYPE_HEARTBEAT,
                (json.size ushr 24).toByte(), (json.size ushr 16).toByte(),
                (json.size ushr 8).toByte(), json.size.toByte(),
              ) + json,
            )
            s.getOutputStream().flush()
          }
          // Everything else: hold the connection open and reply nothing. Closing it would produce an
          // EOFException, i.e. the `connectionClosed` marker, which is a different failure.
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    val port: Int get() = socket.localPort

    override fun close() {
      held.forEach { runCatching { it.close() } }
      runCatching { socket.close() }
      thread.interrupt()
    }
  }

  private fun newTask(port: Int): HotReloadTask {
    val classDir = tmp.newFolder("interp", "debug")
    File(classDir, "com/example/ProbeKt.class").apply {
      parentFile.mkdirs()
      val cw = ClassWriter(0)
      cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/example/ProbeKt", null, "java/lang/Object", null)
      cw.visitSource("Probe.kt", null)
      cw.visitEnd()
      writeBytes(cw.toByteArray())
    }
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.host.set("127.0.0.1")
    task.port.set(port)
    // `false` keeps the test off `adb` entirely; the catch under test is transport-independent and
    // the android-leg wording is pinned by the pure tests below.
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("test")
    task.readTimeoutMs.set(1_200)
    task.expectedApplicationIds.set(emptySet<String>())
    return task
  }

  // ── the seam that matters: which marker the real @TaskAction produces ──────────────────────────

  /**
   * A frozen app is caught at the identity heartbeat, before anything is written, and the message
   * still states that the connection was accepted and names the frozen-process remedy.
   */
  @Test fun `a push that connects and is never answered fails at the heartbeat, not as a connect failure`() {
    val app = SilentApp(answerHeartbeat = false).also { server = it }
    try {
      newTask(app.port).push()
      fail("push() must fail: the app accepted the connection and never replied")
    } catch (e: GradleException) {
      val msg = e.message!!
      assertTrue("nothing may be written into a silent socket: $msg", msg.contains("nothing was pushed"))
      assertTrue("must stay in the family the IDE's failure-reason regex matches: $msg", msg.startsWith("hotReload: failed to talk"))
      assertTrue("must state what the timeout PROVED: $msg", msg.contains("the connection was ACCEPTED"))
      assertFalse(
        "must NOT send the user back to check the port it just proved is answering: $msg",
        msg.contains("still holding port ${app.port}?"),
      )
      assertTrue("the frozen-process remedy: $msg", msg.contains("did not answer this push's identity heartbeat"))
      assertTrue("names the wait it actually waited: $msg", msg.contains("1200ms"))
    }
  }

  @Test fun `an app that answered the heartbeat gets the OPPOSITE remedy`() {
    val app = SilentApp(answerHeartbeat = true).also { server = it }
    try {
      newTask(app.port).push()
      fail("push() must fail: the reload frame was never answered")
    } catch (e: GradleException) {
      val msg = e.message!!
      assertTrue("the app is reachable, so 'wake it up' would be wrong advice: $msg", msg.contains("DID answer this push's identity heartbeat"))
      assertFalse("must not also prescribe the frozen remedy: $msg", msg.contains("Bring the app to the foreground"))
    }
  }

  // ── the pure wording ───────────────────────────────────────────────────────────────────────────

  /**
   * The android leg's socket is the isolated `adb forward` host end (8640+), so the message must name
   * that port and the real `tcp:<host> tcp:<device>` forward. A same-port forward would re-open the
   * collision with an iOS simulator holding 8601 that `ANDROID_LOCAL_FORWARD_BASE` exists to prevent.
   */
  @Test fun `the android read-timeout remedy never re-asks for the forward it just proved`() {
    val msg = HotReloadMarkers.readTimeout(
      host = "127.0.0.1",
      localPort = 8640,
      devicePort = 8601,
      serial = "",
      useAdb = true,
      timeoutMs = 60_000,
      appAnsweredHeartbeat = false,
    )
    assertEquals(
      "hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — the connection was ACCEPTED " +
        "and then no reply came, which proves `adb forward tcp:8640 tcp:8601` is active and the app " +
        "IS listening on it; neither is the cause. The app did not answer this push's identity " +
        "heartbeat either — a background process Android has FROZEN behaves exactly like this. " +
        "Bring the app to the foreground and save again. (no reply in 60000ms)",
      msg,
    )
    // The connect-failure remedy must not appear on a read timeout.
    assertFalse("the connect-failure wording must be gone: $msg", msg.contains("is the app running and is `adb forward"))
    // ...and a same-port forward that was never issued must not be quoted.
    assertFalse("must never quote a same-port forward: $msg", msg.contains("tcp:8601 tcp:8601"))
  }

  @Test fun `the read-timeout remedy quotes the serial the task passed`() {
    val msg = HotReloadMarkers.readTimeout(
      host = "127.0.0.1",
      localPort = 8640,
      devicePort = 8601,
      serial = "PHONE000001",
      useAdb = true,
      timeoutMs = 60_000,
      appAnsweredHeartbeat = true,
    )
    assertTrue(msg, msg.contains("`adb -s PHONE000001 forward tcp:8640 tcp:8601`"))
  }

  @Test fun `the desktop leg never mentions adb`() {
    for (answered in listOf(true, false)) {
      val msg = HotReloadMarkers.readTimeout(
        host = "127.0.0.1",
        localPort = 8621,
        devicePort = 8621,
        serial = "",
        useAdb = false,
        timeoutMs = 60_000,
        appAnsweredHeartbeat = answered,
      )
      assertFalse("a desktop-only user may have no Android SDK: $msg", msg.contains("adb"))
      assertTrue(msg.contains("desktop app is running and still holding port 8621"))
    }
  }

  /**
   * Every non-timeout failure must still reach [HotReloadMarkers.connectFailure] unchanged.
   * `HotReloadMarkerContractTest` pins that string for `ConnectException`, so a timeout catch widened
   * to every `Exception` would turn it red.
   */
  @Test fun `the two builders are distinct and only one of them prescribes a check`() {
    val connect = HotReloadMarkers.connectFailure("127.0.0.1", 8640, 8601, "", true, "ConnectException", "Connection refused")
    val timeout = HotReloadMarkers.readTimeout("127.0.0.1", 8640, 8601, "", true, 60_000, false)
    assertTrue("a refused connect genuinely cannot tell the two apart", connect.contains("is the app running and is `adb forward"))
    assertFalse(timeout.contains("is the app running and is `adb forward"))
    assertTrue("both must stay findable by the IDE's failure-reason regex", connect.startsWith("hotReload: failed to talk") && timeout.startsWith("hotReload: failed to talk"))
  }
}
