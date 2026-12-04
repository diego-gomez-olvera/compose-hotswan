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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A push may not reach an app this build does not produce.
 *
 * Two independent mechanisms can point a push at the wrong app:
 *
 *  1. A `hotReload<Variant>` task propagated to a library module carries no `applicationId`, so it
 *     skips port auto-discovery and targets the 8601 default, which another HotSwan app may hold.
 *  2. `<filesDir>/hotswan_v2_port` is deleted only by a clean `HotSwanV2Server.stop()`, so it
 *     survives a force-stop, crash or OOM-kill. After app A dies and app B takes the freed port,
 *     A's port file still names it, so even A's own app-module task (which does run discovery)
 *     would deliver into B.
 *
 * Mechanism 2 is why the remedy cannot be "choose a better port": the port channel is unauthenticated by
 * construction, so the identity has to come from the app.
 *
 * The tests cover two seams:
 *  - the pure rules ([mismatchedAppIdentity], [recoverEndpointByIdentity]), every branch, both ways;
 *  - the real `@TaskAction` ([HotReloadTask.push]) run against a loopback server that speaks the
 *    wire protocol, asserting on what left the machine rather than on what was logged. A refusal
 *    test that only asserted "an exception was thrown" would pass with the payload already delivered.
 */
class AppIdentityGateTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeApp? = null

  @After fun tearDown() {
    server?.close()
  }

  // ── the fake device ─────────────────────────────────────────────────────────────────────────────

  /**
   * Speaks exactly what [HotReloadTask.push] speaks: a heartbeat (`0x03`) answered by the runtime's own
   * encoder (`Messages.Heartbeat`: a `timestamp`, the `sessionId`, [packageName] and [hotswanVersion]),
   * then an `InterpreterReloadRequest` (`0x11`) answered `ok` (`0x12`).
   *
   * [packageName] `null` models a runtime that names no app: the desktop shell, which has no package
   * concept. [hotswanVersion] defaults to the version [newTask] pushes as; `null` models a runtime from
   * before the version report (an even older one also names no app), and is written as such a runtime
   * writes it: without the key.
   *
   * [reloadPayloads] is the load-bearing assertion surface: it records every reload body the server
   * actually received, so "nothing was delivered" is checked against the socket, not against a log.
   */
  private class FakeApp(
    val sessionId: String,
    val packageName: String?,
    val hotswanVersion: String? = PUSHER_VERSION,
  ) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val reloadPayloads = CopyOnWriteArrayList<String>()
    val heartbeats = CopyOnWriteArrayList<Long>()
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          socket.accept().use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            val body = ByteArray(size).also { b -> input.readFully(b) }
            when (type) {
              FRAME_TYPE_HEARTBEAT -> {
                heartbeats += System.nanoTime()
                val reply = if (hotswanVersion != null) {
                  Protocol.encodeHeartbeat(
                    Messages.Heartbeat(sessionId = sessionId, packageName = packageName.orEmpty(), hotswanVersion = hotswanVersion),
                  )
                } else {
                  // The heartbeat of a runtime without the version report: `{"timestamp":...,"sessionId":...,"packageName":...}`.
                  val pkg = if (packageName == null) "" else ",\"packageName\":\"$packageName\""
                  frame(FRAME_TYPE_HEARTBEAT, "{\"timestamp\":1790999823944,\"sessionId\":\"$sessionId\"$pkg}")
                }
                it.getOutputStream().write(reply)
              }
              0x11.toByte() -> {
                reloadPayloads += String(body, Charsets.UTF_8)
                it.getOutputStream().write(
                  frame(
                    0x12,
                    """{"kind":"ok","reloadedCount":1,"skippedRClasses":[],""" +
                      """"structuralKeyCount":0,"bodyChangedKeyCount":1,"rememberReinitCount":0,""" +
                      """"processSessionId":"$sessionId"}""",
                  ),
                )
              }
            }
            it.getOutputStream().flush()
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    val port: Int get() = socket.localPort

    override fun close() {
      runCatching { socket.close() }
      thread.interrupt()
    }

    private fun frame(type: Byte, json: String): ByteArray {
      val p = json.toByteArray(Charsets.UTF_8)
      return byteArrayOf(
        type,
        (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte(),
      ) + p
    }
  }

  /**
   * A frozen app: the kernel accepts the connection, and nothing ever reads it or answers. Counts the
   * connections, which is how a test sees that nothing after the heartbeat was attempted.
   */
  private class SilentApp : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val accepted = CopyOnWriteArrayList<java.net.Socket>()
    private val thread = Thread {
      runCatching { while (!socket.isClosed) accepted += socket.accept() }
    }.apply {
      isDaemon = true
      start()
    }
    val port: Int get() = socket.localPort

    override fun close() {
      accepted.forEach { runCatching { it.close() } }
      runCatching { socket.close() }
      thread.interrupt()
    }
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  private fun classBytes(name: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource("Probe.kt", null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A task wired exactly as the plugin wires one, pointed at [port], with one class to push. */
  private fun newTask(port: Int, expected: Set<String>, appId: String? = null): HotReloadTask {
    val classDir = tmp.newFolder("interp", "debug")
    File(classDir, "com/example/ProbeKt.class").apply {
      parentFile.mkdirs()
      writeBytes(classBytes("com/example/ProbeKt"))
    }
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set(PUSHER_VERSION)
    task.readTimeoutMs.set(5_000)
    task.expectedApplicationIds.set(expected)
    if (appId != null) task.applicationId.set(appId)
    return task
  }

  // ── the seam that matters: the real @TaskAction ─────────────────────────────────────────────────

  @Test
  fun `a push into an app this build does not produce delivers NOTHING and fails`() {
    val app = FakeApp(sessionId = "s1", packageName = "com.example.app.compose").also { server = it }
    val task = newTask(
      app.port,
      expected = setOf("com.example.other.demo.debug"),
      appId = "com.example.other.demo.debug",
    )
    try {
      task.push()
      fail("push() must refuse: the endpoint identifies as an app this build does not produce")
    } catch (e: GradleException) {
      assertTrue("names the marker family: ${e.message}", e.message!!.startsWith("hotReload: wrong-app — "))
      assertTrue("names WHO answered: ${e.message}", e.message!!.contains("com.example.app.compose"))
      assertTrue(
        "names who was EXPECTED: ${e.message}",
        e.message!!.contains("com.example.other.demo.debug"),
      )
    }
    // The whole point: the foreign app must not receive the classes.
    assertEquals("no reload frame may reach a foreign app", emptyList<String>(), app.reloadPayloads.toList())
    assertEquals("the refusal costs exactly the one heartbeat that proved it", 1, app.heartbeats.size)
  }

  @Test
  fun `a push into an app this build DOES produce is delivered`() {
    val app = FakeApp(sessionId = "s1", packageName = "com.example.app.compose").also { server = it }
    newTask(app.port, expected = setOf("com.example.app.compose"), appId = "com.example.app.compose")
      .push()
    assertEquals("the correct app must still be delivered to", 1, app.reloadPayloads.size)
    assertTrue(app.reloadPayloads[0].contains("com/example/ProbeKt"))
  }

  // ── the version gate, through the real @TaskAction ──────────────────────────────────────────────

  @Test
  fun `a push into an app another HotSwan built delivers NOTHING and fails`() {
    val app = FakeApp(sessionId = "s1", packageName = EXAMPLE_APP, hotswanVersion = "2.1.0").also { server = it }
    val m = refusalOf { newTask(app.port, expected = setOf(EXAMPLE_APP), appId = EXAMPLE_APP).push() }
    assertTrue(m, m.startsWith("hotReload: version-mismatch: REFUSED"))
    assertTrue(m, m.contains("`$EXAMPLE_APP`") && m.contains("built with HotSwan 2.1.0"))
    assertTrue(m, m.contains("compiles with HotSwan $PUSHER_VERSION"))
    assertEquals("nothing may reach an app another HotSwan built", emptyList<String>(), app.reloadPayloads.toList())
    assertEquals("the refusal costs exactly the one heartbeat that proved it", 1, app.heartbeats.size)
  }

  @Test
  fun `a push into a named app from before the version report delivers NOTHING and fails`() {
    // What a runtime without the version report answers: its package, no version.
    val app = FakeApp(sessionId = "s1", packageName = EXAMPLE_APP, hotswanVersion = null).also { server = it }
    val m = refusalOf { newTask(app.port, expected = setOf(EXAMPLE_APP), appId = EXAMPLE_APP).push() }
    assertTrue(m, m.contains("built with a HotSwan older than this one"))
    assertEquals(emptyList<String>(), app.reloadPayloads.toList())
  }

  @Test
  fun `a push into an unnamed app from before the version report delivers NOTHING and fails`() {
    // Older still: neither the wrong-app gate nor recovery can say anything about it.
    val app = FakeApp(sessionId = "s1", packageName = null, hotswanVersion = null).also { server = it }
    val m = refusalOf { newTask(app.port, expected = setOf(EXAMPLE_APP), appId = EXAMPLE_APP).push() }
    assertTrue(m, m.startsWith("hotReload: version-mismatch: REFUSED") && m.contains("The app at 127.0.0.1:${app.port}"))
    assertEquals(emptyList<String>(), app.reloadPayloads.toList())
  }

  @Test
  fun `switched off, the version gate delivers to an app another HotSwan built`() {
    val key = "hotswan.versionGuard"
    val saved = System.getProperty(key)
    try {
      System.setProperty(key, "false")
      val app = FakeApp(sessionId = "s1", packageName = EXAMPLE_APP, hotswanVersion = "2.1.0").also { server = it }
      newTask(app.port, expected = setOf(EXAMPLE_APP), appId = EXAMPLE_APP).push()
      assertEquals(1, app.reloadPayloads.size)
    } finally {
      if (saved == null) System.clearProperty(key) else System.setProperty(key, saved)
    }
  }

  /** The message of the [GradleException] [block] must throw. */
  private fun refusalOf(block: () -> Unit): String {
    try {
      block()
    } catch (e: GradleException) {
      return e.message!!
    }
    fail("push() must refuse")
    error("unreachable")
  }

  @Test
  fun `a build with SEVERAL application modules accepts any of them`() {
    // A build can ship two application modules that both apply this plugin, with every library
    // subproject shared by both. A library task cannot know which one the user is running, so
    // membership, not equality, is the only rule that does not refuse a legitimate reload.
    val app = FakeApp(sessionId = "s1", packageName = "com.example.catalog").also { server = it }
    newTask(
      app.port,
      expected = setOf("com.example.other.demo.debug", "com.example.catalog"),
    ).push()
    assertEquals("either app of a multi-app build is a legitimate destination", 1, app.reloadPayloads.size)
  }

  @Test
  fun `a runtime that reports no package name is delivered to, not refused`() {
    // A runtime of this HotSwan that names no app (the desktop shell has no package concept): an
    // unprovable identity may never become a refusal. A runtime that omits `packageName` because it
    // is older than this plugin omits the version too, and the version gate refuses it (below).
    val app = FakeApp(sessionId = "s1", packageName = null).also { server = it }
    newTask(app.port, expected = setOf("com.example.app.compose"), appId = "com.example.app.compose")
      .push()
    assertEquals("an unprovable identity delivers", 1, app.reloadPayloads.size)
  }

  /**
   * A foreign app answering with an empty expectation still delivers, and says so.
   *
   * An empty expectation may never become a refusal. A build with no Android application module has
   * nothing to authorise against (the JVM-desktop leg is exactly this shape, and so is a stand-alone
   * library build), and refusing there would withhold real edits to buy nothing. That is the asymmetry
   * [mismatchedAppIdentity]'s design rests on.
   *
   * But an empty set has two causes: "no application module exists" is expected; "an application
   * module exists and the wiring never reached this task" is a bug. The peer named itself, which only
   * an Android runtime new enough to report `packageName` does, so the pusher should have been able to
   * check and could not. It still delivers, but prints a notice so the state is not invisible.
   */
  @Test
  fun `an empty expectation still delivers, and SAYS the push went unchecked`() {
    val app = FakeApp(sessionId = "s1", packageName = "com.some.other.app").also { server = it }
    val out = capturingGradleLog { newTask(app.port, expected = emptySet()).push() }
    assertEquals("an empty expectation leaves the gate inert", 1, app.reloadPayloads.size)
    assertTrue(
      "the ∅-with-a-named-peer state must be visible, or a wiring bug stays invisible:\n$out",
      out.contains("hotReload: unauthorised — delivered to `com.some.other.app`"),
    )
    assertTrue("it must name the endpoint it went to: $out", out.contains("127.0.0.1:${app.port}"))
  }

  /**
   * The other half of the same rule, and the one that keeps the notice from becoming noise: a peer
   * that does not name itself (the desktop shell, which has no package concept at all) must deliver
   * silently. Warning there would fire on every desktop reload, a legitimate empty-set case, and a
   * warning that fires when nothing is wrong teaches users to ignore it. (A runtime too old to name
   * itself is refused by the version gate.)
   */
  @Test
  fun `an empty expectation facing an UNNAMED peer delivers with no notice`() {
    val app = FakeApp(sessionId = "s1", packageName = null).also { server = it }
    val out = capturingGradleLog { newTask(app.port, expected = emptySet()).push() }
    assertEquals("still delivered", 1, app.reloadPayloads.size)
    assertFalse("nothing is provable here, so nothing may be claimed:\n$out", out.contains("unauthorised"))
  }

  /**
   * And the notice must never fire when the gate did its job; otherwise every ordinary reload in
   * every correctly-wired build gains a line that says the push was unchecked when it was checked.
   */
  @Test
  fun `a populated expectation delivers with no unauthorised notice`() {
    val app = FakeApp(sessionId = "s1", packageName = "com.example.app.compose").also { server = it }
    val out = capturingGradleLog {
      newTask(app.port, expected = setOf("com.example.app.compose"), appId = "com.example.app.compose")
        .push()
    }
    assertEquals(1, app.reloadPayloads.size)
    assertFalse("the gate ran and passed — saying otherwise is a lie:\n$out", out.contains("unauthorised"))
  }

  /**
   * `logger.quiet` from a `ProjectBuilder` project. `System.setOut` does not work (Gradle's logging
   * holds the stream it captured at startup), so the only route that observes it is the slf4j
   * context Gradle installs. Same helper, same reasoning, as `AppliedCountConsumerTest`'s.
   */
  private fun capturingGradleLog(block: () -> Unit): String {
    val ctx = org.slf4j.LoggerFactory.getILoggerFactory()
      as org.gradle.internal.logging.slf4j.OutputEventListenerBackedLoggerContext
    val previous = ctx.outputEventListener
    val sink = StringBuilder()
    ctx.setOutputEventListener { event -> sink.append(event.toString()).append('\n') }
    try {
      block()
    } finally {
      ctx.outputEventListener = previous
    }
    return sink.toString()
  }

  // ── the pure rule, every branch ─────────────────────────────────────────────────────────────────

  @Test
  fun `mismatchedAppIdentity refuses ONLY a proven disagreement`() {
    val otherApp = "com.example.other.demo.debug"
    val exampleApp = "com.example.app.compose"

    // Refuse: both sides named, and they differ.
    assertEquals(exampleApp, mismatchedAppIdentity(setOf(otherApp), exampleApp))
    assertEquals(exampleApp, mismatchedAppIdentity(setOf(otherApp, "com.example.catalog"), exampleApp))

    // Deliver: matched, exactly or as a set member.
    assertNull(mismatchedAppIdentity(setOf(otherApp), otherApp))
    assertNull(mismatchedAppIdentity(setOf(otherApp, exampleApp), exampleApp))

    // Deliver: nothing to disagree with.
    assertNull("no application module in the build", mismatchedAppIdentity(emptySet(), exampleApp))
    assertNull("expectation is blank noise only", mismatchedAppIdentity(setOf("", "   "), exampleApp))
    assertNull("runtime older than the pusher", mismatchedAppIdentity(setOf(otherApp), null))
    assertNull("runtime reported an empty id", mismatchedAppIdentity(setOf(otherApp), ""))
    assertNull("runtime reported blank", mismatchedAppIdentity(setOf(otherApp), "   "))

    // Exact equality, never a prefix/suffix relation: flavoured ids often differ only by suffix from
    // the base id, and treating that as a match would re-open the bug for every flavoured build.
    assertEquals(
      "com.example.other",
      mismatchedAppIdentity(setOf(otherApp), "com.example.other"),
    )
  }

  // ── recovery, without a device ──────────────────────────────────────────────────────────────────

  @Test
  fun `recovery accepts only a port whose occupant IDENTIFIES as the candidate`() {
    val otherApp = "com.example.other.demo.debug"
    // 8601 is answered by another app (the rejected port); the candidate's own port file says 8602 and
    // 8602 really is the candidate. This is mechanism 1, resolved by evidence.
    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf(otherApp),
      readTimeoutMs = 1_000,
      discoverPort = { if (it == otherApp) 8602 else null },
      probe = { _, port, _ -> if (port == 8602) AppIdentity("s", otherApp) else AppIdentity("s", "com.other") },
    )
    assertNotNull(recovered)
    assertEquals(8602, recovered!!.first)
    assertEquals(otherApp, recovered.second.packageName)
  }

  @Test
  fun `a STALE port file cannot be recovered through — it is rejected, not believed`() {
    val otherApp = "com.example.other.demo.debug"
    // Mechanism 2: the candidate is dead, its port file still names 8601, and 8601 is now another app.
    // Re-discovery returns the same stale 8601, whose occupant is not the candidate, so there is no
    // recovery and the caller refuses. A port-selection fix alone would have delivered here.
    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf(otherApp),
      readTimeoutMs = 1_000,
      discoverPort = { 8601 },
      probe = { _, _, _ -> AppIdentity("s", "com.example.app.compose") },
    )
    assertNull("a stale port file must never be recovered through", recovered)
  }

  @Test
  fun `recovery never re-probes the port already proven wrong`() {
    val probed = mutableListOf<Int>()
    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf("a", "b"),
      readTimeoutMs = 1_000,
      discoverPort = { if (it == "a") 8601 else 8603 },
      probe = { _, port, _ ->
        probed += port
        AppIdentity("s", if (port == 8603) "b" else "wrong")
      },
    )
    assertEquals("the known-wrong port is skipped", listOf(8603), probed)
    assertEquals(8603, recovered!!.first)
  }

  @Test
  fun `recovery gives up rather than guessing when nothing identifies`() {
    assertNull(
      recoverEndpointByIdentity(
        host = "127.0.0.1",
        rejectedPort = 8601,
        candidates = listOf("a", "b"),
        readTimeoutMs = 1_000,
        discoverPort = { 8602 },
        probe = { _, _, _ -> AppIdentity("s", "com.someone.else") },
      ),
    )
    assertNull(
      "no port file for any candidate ⇒ no fallback guess",
      recoverEndpointByIdentity(
        host = "127.0.0.1",
        rejectedPort = 8601,
        candidates = listOf("a"),
        readTimeoutMs = 1_000,
        discoverPort = { null },
        probe = { _, _, _ -> AppIdentity("s", "a") },
      ),
    )
  }

  /**
   * Each recovery candidate's endpoint is prepared before it is probed.
   *
   * A discovered port is a port on the device; the heartbeat opens `127.0.0.1:<port>` on the host,
   * which reaches it only through `adb forward`. `push()` forwards the port it resolved, not a candidate
   * it is about to probe, so without this every candidate probe on a clean device would fail to connect
   * and recovery would silently degrade into a pure refusal.
   *
   * Pinned on order, not on occurrence: preparing an endpoint after probing it is exactly as useless
   * as not preparing it.
   */
  @Test
  fun `recovery prepares each candidate endpoint BEFORE probing it`() {
    val events = mutableListOf<String>()
    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf("a", "b"),
      readTimeoutMs = 1_000,
      discoverPort = { if (it == "a") 8602 else 8603 },
      probe = { _, port, _ ->
        events += "probe:$port"
        AppIdentity("s", if (port == 8603) "b" else "wrong")
      },
      prepareEndpoint = { events += "prepare:$it" },
    )
    assertEquals(
      "each candidate port must be made reachable before it is asked who it is",
      listOf("prepare:8602", "probe:8602", "prepare:8603", "probe:8603"),
      events,
    )
    assertEquals(8603, recovered!!.first)
    // ...and the port already proven wrong is never prepared either: an `adb forward` costs a process
    // spawn, and the whole point of `tried` is that it is not paid twice.
    events.clear()
    recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf("a"),
      readTimeoutMs = 1_000,
      discoverPort = { 8601 },
      probe = { _, port, _ ->
        events += "probe:$port"
        AppIdentity("s", "a")
      },
      prepareEndpoint = { events += "prepare:$it" },
    )
    assertEquals(emptyList<String>(), events)
  }

  // ── the wire field ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `packageName is parsed out of a heartbeat, and its absence is not an error`() {
    assertEquals(
      "com.example.app.compose",
      parseHeartbeatPackageName("""{"timestamp":1,"sessionId":"s","packageName":"com.example.app.compose"}"""),
    )
    // Order-independent, and the two fields never confuse each other.
    val both = """{"packageName":"p.kg","sessionId":"sess-1"}"""
    assertEquals("p.kg", parseHeartbeatPackageName(both))
    assertEquals("sess-1", parseHeartbeatSessionId(both))
    // A runtime older than this plugin: absent, or present-but-default-empty.
    assertNull(parseHeartbeatPackageName("""{"timestamp":1,"sessionId":"s"}"""))
    assertNull(parseHeartbeatPackageName("""{"sessionId":"s","packageName":""}"""))
    assertNull(parseHeartbeatPackageName("not json at all"))
  }

  @Test
  fun `probeAppIdentity reports both fields over a real socket, and degrades to nulls`() {
    val app = FakeApp(sessionId = "sess-9", packageName = "com.example.app.compose").also { server = it }
    val id = probeAppIdentity("127.0.0.1", app.port, 2_000)
    assertEquals("sess-9", id.sessionId)
    assertEquals("com.example.app.compose", id.packageName)

    val legacy = FakeApp(sessionId = "sess-9", packageName = null, hotswanVersion = null)
    try {
      val old = probeAppIdentity("127.0.0.1", legacy.port, 2_000)
      assertEquals("the identity probe keeps working against an older runtime", "sess-9", old.sessionId)
      assertNull("…which simply reports no identity", old.packageName)
    } finally {
      legacy.close()
    }

    // Unreachable gives both null, never an exception: a failed probe must not fail the build.
    val dead = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).let { s -> s.localPort.also { s.close() } }
    val none = probeAppIdentity("127.0.0.1", dead, 500)
    assertNull(none.sessionId)
    assertNull(none.packageName)
    assertFalse("nothing listening is not a silent app", none.unresponsive)
  }

  @Test
  fun `an app that accepts the heartbeat and never answers is reported unresponsive, not merely unproven`() {
    SilentApp().use { silent ->
      val id = probeAppIdentity("127.0.0.1", silent.port, 300)
      assertTrue(id.unresponsive)
      assertNull(id.sessionId)
      assertNull(id.packageName)
    }
    // A runtime too old to report anything still answered: that is not silence.
    val legacy = FakeApp(sessionId = "", packageName = null, hotswanVersion = null).also { server = it }
    assertFalse(probeAppIdentity("127.0.0.1", legacy.port, 2_000).unresponsive)
  }

  @Test
  fun `a push into an app that never answers its heartbeat sends nothing and says why`() {
    SilentApp().use { silent ->
      val task = newTask(silent.port, expected = setOf("com.example.app.compose"), appId = "com.example.app.compose")
      task.readTimeoutMs.set(400)
      val started = System.nanoTime()
      try {
        task.push()
        fail("push() must refuse: the app never answered")
      } catch (e: GradleException) {
        assertTrue("in the family the IDE reads a reason from: ${e.message}", e.message!!.startsWith("hotReload: failed to talk"))
        assertTrue("names the cause: ${e.message}", e.message!!.contains("did not answer this push's identity heartbeat"))
        assertTrue("says nothing was sent: ${e.message}", e.message!!.contains("nothing was pushed"))
      }
      // The push must not open a second connection and write the payload into the silence.
      assertEquals("only the heartbeat's connection was ever opened", 1, silent.accepted.size)
      assertTrue("it fails at the heartbeat's wait, not a blocked push", System.nanoTime() - started < 5_000_000_000L)
    }
  }

  // ── the app-to-library channel ──────────────────────────────────────────────────────────────────

  @Test
  fun `the identity channel collects every application module's id, deduped, blanks dropped`() {
    val root = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val (app, catalog, weird, library) = listOf("app", "app-catalog", "weird", "feature")
      .map { ProjectBuilder.builder().withParent(root).withName(it).build() }
    val task = library.tasks.register("hotReloadDebug", HotReloadTask::class.java).get()
    wireExpectedApplicationIds(library, task)
    val ids = { task.expectedApplicationIds.get() }

    fun record(project: org.gradle.api.Project, variant: String, id: String?) =
      wireApplicationIdentity(project, variant, "hotReload$variant", root.provider { id })
    record(app, "demoDebug", "com.example.other.demo.debug")
    record(catalog, "debug", "com.example.catalog")
    record(app, "demoDebug", "SHOULD-BE-IGNORED-duplicate-key")
    record(app, "demoRelease", "com.example.other.demo")
    record(weird, "debug", "")
    record(weird, "blank", null)
    // The ids exist only as files the writers produce, so every writer must be a dependency of the push.
    assertEquals(
      setOf(
        ":app:hotswanWriteDemoDebugApplicationId",
        ":app:hotswanWriteDemoReleaseApplicationId",
        ":app-catalog:hotswanWriteDebugApplicationId",
        ":weird:hotswanWriteDebugApplicationId",
        ":weird:hotswanWriteBlankApplicationId",
      ),
      task.taskDependencies.getDependencies(task).map { it.path }.filter { "ApplicationId" in it }.toSet(),
    )

    listOf(app, catalog, weird).forEach(::runIdWriters)
    assertEquals(
      setOf(
        "com.example.other.demo.debug",
        "com.example.catalog",
        "com.example.other.demo",
      ),
      ids(),
    )
  }

  // ── the recovery's own `adb` must name the device ──────────────────────────────────────────────

  /**
   * Recovery spawns `adb shell run-as <candidate> cat files/hotswan_v2_port` once per application
   * module. `discoverDevicePort` declares `serial: String = ""`, i.e. a bare `adb`, which with a phone
   * attached beside an emulator exits 1 with `adb: more than one device/emulator`
   * ([isAdbAmbiguousDeviceError]). `parseDiscoveredPort` then reads "no port", recovery finds no
   * candidate, and the push would refuse by wrong-app for what is really an unqualified adb: a
   * plausible-looking refusal caused by the measurement, not by the app.
   *
   * Pinned two ways:
   *  - the parameter has no default, so a caller is forced to say which device it means;
   *  - every production `discoverDevicePort(` call passes a serial.
   *
   * Source-policy scan for the same reason [HotReloadMarkerContractTest] uses one: `push()` cannot be
   * driven through a real `adb` spawn in a unit-test JVM.
   */
  @Test
  fun `recovery cannot fall back to a serial-blind adb`() {
    val code = hotReloadTaskCode()

    val declAt = code.indexOf("internal fun recoverEndpointByIdentity(")
    assertTrue("recoverEndpointByIdentity was not found — did it get renamed?", declAt > 0)
    val params = code.substring(declAt, code.indexOf("): Pair<Int, AppIdentity>?", declAt))
    assertTrue("the recovery must still take an injected discoverPort", params.contains("discoverPort"))
    assertFalse(
      "`discoverPort` must have NO default: `::discoverDevicePort` binds that function's " +
        "`serial = \"\"`, i.e. a bare `adb`, which exits 1 with `more than one device/emulator` " +
        "whenever two devices are attached. Make the caller bind the serial it already has.\n" +
        params,
      Regex("discoverPort[^,)]*=\\s*::").containsMatchIn(params),
    )

    // ...and the production call must bind both device-facing hooks. `prepareEndpoint` defaults to a
    // no-op (correct for the in-JVM tests, which probe a host `ServerSocket`); leaving it unbound in
    // production would make recovery dead on a device with no leftover `adb forward`.
    val callAt = code.lastIndexOf("recoverEndpointByIdentity(")
    assertTrue("the production recovery call site was not found (only the declaration)", callAt > declAt + 200)
    val callArgs = code.substring(callAt, minOf(code.length, callAt + 600))
    assertTrue("the production call must bind discoverPort with the serial:\n$callArgs", callArgs.contains("discoverPort = "))
    assertTrue(
      "the production call must bind prepareEndpoint to the `adb forward` — a candidate port that " +
        "is not forwarded cannot be probed from the host, so every candidate reports no identity " +
        "and recovery can only ever return null:\n$callArgs",
      callArgs.contains("prepareEndpoint = ") && callArgs.contains("forwardPortIfNeeded("),
    )

    var at = code.indexOf("discoverDevicePort(")
    var calls = 0
    while (at >= 0) {
      val open = at + "discoverDevicePort(".length
      val args = code.substring(open, code.indexOf(')', open))
      calls++
      assertTrue(
        "every production `discoverDevicePort(` call must name the device — a bare `adb` is " +
          "silently wrong with two devices attached. Offending call: " +
          "discoverDevicePort($args)",
        args.contains(","),
      )
      at = code.indexOf("discoverDevicePort(", open)
    }
    // Guards the guard: a rename would otherwise make this test vacuously green.
    assertTrue("expected discoverDevicePort to have call sites, found $calls", calls >= 2)
  }

  /**
   * `HotReloadTask.kt`'s statements, comments stripped, because comments in the source and the KDoc
   * above quote `::discoverDevicePort` and would otherwise trip the scan. Same shape as
   * `HotReloadMarkerContractTest`'s scanner (whose companion is private); fails when the file is not
   * found, since a skipped policy check is indistinguishable from a passing one.
   */
  /**
   * The sibling-app case. A build that applies this plugin to two application modules must not let
   * one module's task push into the other app: an application module's gate compares against the one
   * id this task targets, not every id the build installs.
   */
  @Test
  fun `an application module authorises its own id only, a library task keeps the build-wide set`() {
    val buildWide = listOf("com.example.other.demo.debug", "com.example.catalog")

    assertEquals(
      "an application module's task knows exactly which app it means — a sibling from the same " +
        "build must not be able to satisfy its gate",
      listOf("com.example.catalog"),
      authorisedApplicationIds("com.example.catalog", buildWide),
    )
    // ...and the narrowed set is what makes the push refusable: the running app is the sibling.
    assertNotNull(
      mismatchedAppIdentity(
        authorisedApplicationIds("com.example.catalog", buildWide),
        "com.example.other.demo.debug",
      ),
    )
    assertNull(
      "…while the same peer against the build-wide set is the defect: it is IN the set, so the " +
        "gate saw no disagreement and delivered",
      mismatchedAppIdentity(buildWide, "com.example.other.demo.debug"),
    )

    assertEquals(
      "a library task in a multi-app build has no id of its own and MUST keep the build-wide set — " +
        "refusing there would break the case the registry exists for",
      buildWide,
      authorisedApplicationIds(null, buildWide),
    )
    assertEquals("a blank id is the same absence as a null one", buildWide, authorisedApplicationIds("  ", buildWide))
    assertEquals(
      "the single-app build is unchanged: the task's own id IS the registry's only entry",
      listOf("com.example.app.compose"),
      authorisedApplicationIds("com.example.app.compose", listOf("com.example.app.compose")),
    )
    assertEquals("nothing to authorise against stays nothing", emptyList<String>(), authorisedApplicationIds(null, listOf("", " ")))
  }

  /**
   * Source pin. The predicate above passes against a `push()` that still reads the build-wide set
   * directly. Both the gate and recovery must ask the same narrowed question: a sibling the gate would
   * refuse must not be something recovery accepts.
   */
  @Test
  fun `push must authorise and recover against the task's own applicationId, not the whole build`() {
    val code = hotReloadTaskCode()
    val pushAt = code.indexOf("internal fun push()")
    assertTrue("push() was not found", pushAt > 0)
    val body = code.substring(pushAt)

    assertTrue(
      "push() must narrow the build-wide registry through authorisedApplicationIds:\n",
      body.contains("authorisedApplicationIds(applicationId.orNull"),
    )
    val rawReads = Regex("expectedApplicationIds\\.get\\(\\)").findAll(body).count()
    assertEquals(
      "push() must read the build-wide registry EXACTLY once — inside authorisedApplicationIds(). " +
        "Every other use (the gate, the recovery candidates) has to go through the narrowed set, " +
        "or a sibling application module from the same build satisfies it again.",
      1,
      rawReads,
    )
  }

  /**
   * The unnamed-peer case. Two HotSwan apps on one phone: one with a runtime older than the plugin
   * (so it names nobody) holds device port 8601, and ours has restarted onto 8602. A trigger that asks
   * [mismatchedAppIdentity] for a proven disagreement can never fire for an unnamed peer, so recovery
   * must also run when the peer names nobody.
   */
  @Test
  fun `a peer that names nobody opens recovery, a peer that names itself correctly does not`() {
    val ours = listOf("com.example.app.compose")

    assertTrue(
      "an unnamed peer is UNKNOWN, not right — the device can still settle it via the app's own " +
        "port file, so recovery must at least be allowed to look",
      shouldRecoverEndpoint(discoveryActive = true, expectedAppIds = ours, reportedPackage = null),
    )
    assertTrue(
      "a blank name is the same absence as a null one",
      shouldRecoverEndpoint(discoveryActive = true, expectedAppIds = ours, reportedPackage = "  "),
    )
    assertTrue(
      "a provably foreign peer must keep opening recovery",
      shouldRecoverEndpoint(true, ours, "com.example.app.kmp.debug"),
    )
    assertFalse(
      "the common case: a peer that identifies as one of this build's apps is proven right, " +
        "so the ordinary single-app push must not pay for recovery at all",
      shouldRecoverEndpoint(true, ours, "com.example.app.compose"),
    )
    assertFalse(
      "a build that produces no application id (library-only, desktop) has nothing to compare and " +
        "no candidate to ask — widening the trigger must not invent work for it",
      shouldRecoverEndpoint(true, listOf("", "   "), null),
    )
    assertFalse(
      "off the discovery legs (-PhotswanDevicePort, desktop, iOS) there is no port file to consult",
      shouldRecoverEndpoint(discoveryActive = false, expectedAppIds = ours, reportedPackage = null),
    )
  }

  /**
   * The widened trigger is only worth anything if it actually re-points the push. Drives the
   * real [recoverEndpointByIdentity] with that shape: the resolved port is held by a
   * squatter that answers but names nobody, and our app's own port file names a different port.
   */
  @Test
  fun `recovery re-points away from a squatter that answers but names nobody`() {
    val ours = "com.example.app.compose"
    val probed = mutableListOf<Int>()

    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf(ours),
      readTimeoutMs = 1_000,
      discoverPort = { candidate -> if (candidate == ours) 8602 else null },
      probe = { _, port, _ ->
        probed += port
        if (port == 8602) AppIdentity(sessionId = "s2", packageName = ours) else AppIdentity(null, null)
      },
    )

    assertEquals("recovery must land on the port our app itself named", 8602, recovered?.first)
    assertEquals(ours, recovered?.second?.packageName)
    assertEquals(
      "the squatter's port must never be re-probed — `tried` seeds with it, which is what keeps " +
        "the widened trigger cheap for the legitimate old-runtime user",
      listOf(8602),
      probed,
    )
  }

  /**
   * And when the app's own port file names the port we already probed (the legitimate skew, one
   * old-runtime app, right endpoint), recovery must cost one `run-as cat` and no second heartbeat,
   * then return null so the push proceeds unchanged.
   */
  @Test
  fun `an unnamed peer on its own declared port costs no extra probe and refuses nothing`() {
    val ours = "com.example.app.compose"
    var probes = 0

    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf(ours),
      readTimeoutMs = 1_000,
      discoverPort = { 8601 },
      probe = { _, _, _ ->
        probes++
        AppIdentity(null, null)
      },
    )

    assertNull("nothing identified, so the caller must proceed as before, not refuse", recovered)
    assertEquals("the already-probed port must not be heartbeat a second time", 0, probes)
  }

  /**
   * The recovery probe must dial the host end of the forward. `prepareEndpoint` forwards device 8602
   * to host 8641, so a heartbeat to `127.0.0.1:8602` reaches nothing; every connect must go through
   * [hostPortFor].
   */
  @Test
  fun `recovery heartbeats the host end of the forward, not the device port`() {
    val ours = "com.example.app.compose"
    val forwarded = mutableListOf<Int>()
    val dialled = mutableListOf<Int>()

    val recovered = recoverEndpointByIdentity(
      host = "127.0.0.1",
      rejectedPort = 8601,
      candidates = listOf(ours),
      readTimeoutMs = 1_000,
      discoverPort = { 8602 },
      probe = { _, port, _ ->
        dialled += port
        // Only the host end of the forward is reachable from this machine; the device port is not.
        if (port == androidLocalForwardPort(8602)) AppIdentity("s", ours) else AppIdentity(null, null)
      },
      prepareEndpoint = { forwarded += it },
      hostPortOf = { androidLocalForwardPort(it) },
    )

    assertEquals("the DEVICE port must be forwarded", listOf(8602), forwarded)
    assertEquals(
      "the heartbeat must go to the HOST end (${androidLocalForwardPort(8602)}), not the device " +
        "port — dialling the device port is what made recovery structurally unable to succeed",
      listOf(androidLocalForwardPort(8602)),
      dialled,
    )
    assertEquals(
      "and the DEVICE port is what comes back, because every caller re-derives the host end from " +
        "it through hostPortFor — returning the host port would double-map it",
      8602,
      recovered?.first,
    )
  }

  /** Source pin for the same: the in-JVM tests above pass with a default `hostPortOf`. */
  @Test
  fun `the production recovery call must map the candidate port to the host end`() {
    val code = hotReloadTaskCode()
    val callAt = code.lastIndexOf("recoverEndpointByIdentity(")
    assertTrue("the production recovery call site was not found", callAt > 0)
    val callArgs = code.substring(callAt, minOf(code.length, callAt + 900))

    assertTrue(
      "the production call must bind hostPortOf — its default is identity, which is correct for " +
        "the in-JVM tests (they probe a real host ServerSocket) and wrong on a device, where the " +
        "candidate port is a DEVICE port and only its 8640+ forward is openable from here:\n$callArgs",
      callArgs.contains("hostPortOf = "),
    )
    assertTrue(
      "and it must map through hostPortFor, the one place that decides a host endpoint:\n$callArgs",
      Regex("hostPortOf\\s*=\\s*\\{[^}]*hostPortFor\\(").containsMatchIn(callArgs),
    )
  }

  /**
   * Source pin. The behaviour tests above all pass against a trigger "simplified" to
   * `mismatchedAppIdentity(...) != null` at the call site, because they exercise the predicate rather
   * than the caller. Pin the wiring, the way [`recovery cannot fall back to a serial-blind adb`] does.
   */
  @Test
  fun `the production recovery trigger must go through shouldRecoverEndpoint`() {
    val code = hotReloadTaskCode()

    val callAt = code.lastIndexOf("recoverEndpointByIdentity(")
    assertTrue("the production recovery call site was not found", callAt > 0)
    val triggerAt = code.lastIndexOf("val recovered = if (", callAt)
    assertTrue("the recovery trigger was not found above its call site", triggerAt in 1 until callAt)
    val trigger = code.substring(triggerAt, callAt)

    assertTrue(
      "the trigger must ask [shouldRecoverEndpoint], which treats an unnamed peer as UNKNOWN:\n$trigger",
      trigger.contains("shouldRecoverEndpoint("),
    )
    assertFalse(
      "the trigger must NOT gate recovery on a proven mismatch. `mismatchedAppIdentity` returns " +
        "null for a peer that names nobody, so gating on it here reopens the hole: a " +
        "squatting app with an older runtime silently absorbs the push and the build still says " +
        "`applied` with exit 0.\n$trigger",
      trigger.contains("mismatchedAppIdentity("),
    )
  }

  private fun hotReloadTaskCode(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, rel).takeIf { it.isFile } ?: File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertNotNull("HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}", source)
    return buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }

  private companion object {
    /** What [newTask] pushes as; a [FakeApp] reports it unless told otherwise. */
    const val PUSHER_VERSION = "test"
    const val EXAMPLE_APP = "com.example.app.compose"
  }
}
