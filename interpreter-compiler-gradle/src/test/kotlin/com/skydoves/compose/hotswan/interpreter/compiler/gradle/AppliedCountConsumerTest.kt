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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
 * The pusher must consume `Ok.appliedCount`.
 *
 * `reloadedCount` counts every class the push carried; `appliedCount` counts only the classes the
 * `ClassTable` actually installed. The gap is a class already resolvable on ART, refused on purpose
 * because registering it would mint a parallel `<clinit>`-populated identity that `instanceof`
 * rejects. Carried-but-not-installed must be reported to the user, and a refused class's fingerprint
 * must not be promoted as delivered, or the next build classifies it unchanged and the edit is lost.
 *
 * These run the actual `@TaskAction` ([HotReloadTask.push]) against a loopback server that speaks the
 * wire protocol, and assert on what the pusher printed and what it recorded as delivered. A
 * pure-function test of the marker text alone would pass with the call site deleted.
 */
class AppliedCountConsumerTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeReloadServer? = null

  @After fun tearDown() {
    server?.close()
  }

  /**
   * Answers a heartbeat probe, then an `InterpreterReloadRequest` with a caller-chosen `Ok` body, so
   * a test can put the device into the "carried N, installed 0" state an ART-resident refusal produces.
   */
  private class FakeReloadServer(
    val sessionId: String,
    val okBody: (String) -> String,
    /**
     * Body for a confirm ask, or `null` to answer nothing (an older runtime). The confirm frames are
     * matched by constant so a renumbering cannot leave this stub answering the wrong byte.
     */
    val confirmBody: ((String) -> String)? = null,
    /**
     * `0` (the default) = any free ephemeral port, which is all the desktop shape needs. The Android
     * leg-tag test binds explicitly inside the reserved `ANDROID_LOCAL_FORWARD_BASE`+ band, because
     * that is the only band `hostPortFor(useAdb = true, …)` can ever dial (the offset is clamped to
     * [HOTSWAN_PORT_SCAN_RANGE]).
     */
    bindPort: Int = 0,
  ) : AutoCloseable {
    val socket = ServerSocket(bindPort, 50, InetAddress.getLoopbackAddress())
    val payloads = CopyOnWriteArrayList<String>()
    val asks = CopyOnWriteArrayList<String>()
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val client = socket.accept()
          client.use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            val body = ByteArray(size).also { b -> input.readFully(b) }
            when (type) {
              FRAME_TYPE_HEARTBEAT -> it.getOutputStream().write(
                frame(FRAME_TYPE_HEARTBEAT, """{"kind":"heartbeat","sessionId":"$sessionId"}"""),
              )
              0x11.toByte() -> {
                payloads += String(body, Charsets.UTF_8)
                it.getOutputStream().write(frame(0x12, okBody(sessionId)))
              }
              FRAME_TYPE_RELOAD_CONFIRM_REQUEST -> confirmBody?.let { build ->
                asks += String(body, Charsets.UTF_8)
                it.getOutputStream().write(frame(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, build(String(body, Charsets.UTF_8))))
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

  private fun classBytes(name: String, source: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource(source, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun stage(
    session: String,
    pendingNames: Map<String, ByteArray>,
  ): Triple<File, File, File> {
    val classDir = tmp.newFolder("interp", "debug")
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val committedFile = File(tmp.newFolder("emitted-fingerprint"), "debug.txt")
    committedFile.writeText(EmittedClassFingerprint.withSession(EmittedClassFingerprint.serialize(emptyMap()), session))
    File(mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(
        committedFile.absolutePath,
        pendingNames.mapValues { EmittedClassFingerprint.hash(it.value) },
      ),
    )
    for ((name, bytes) in pendingNames) {
      File(classDir, "$name.class").also {
        it.parentFile.mkdirs()
        it.writeBytes(bytes)
      }
    }
    return Triple(classDir, mirror, committedFile)
  }

  private fun newTask(classDir: File, mirror: File, port: Int): HotReloadTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.appOwnFingerprintDir.set(mirror)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("test")
    task.readTimeoutMs.set(5_000)
    return task
  }

  /**
   * Captures what the task actually logged, so the marker assertions run against the real
   * `@TaskAction` rather than a re-implementation of it.
   *
   * `System.setOut` does not work here: Gradle's logging holds the stream it captured at startup, so a
   * later swap sees nothing. The only route that observes a `logger.quiet` from a `ProjectBuilder`
   * project is the slf4j context Gradle installs, whose output-event listener is settable. This is
   * internal API, used deliberately: a test that cannot see the output cannot prove the call site exists.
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

  private fun ok(reloadedCount: Int, appliedCount: Int, refused: List<String>, session: String): String =
    """{"kind":"ok","reloadedCount":$reloadedCount,"skippedRClasses":[],"message":"",""" +
      """"appliedCount":$appliedCount,"structuralKeyCount":0,"bodyChangedKeyCount":1,""" +
      """"rememberReinitCount":0,"refusedClasses":[${refused.joinToString(",") { "\"$it\"" }}],""" +
      """"processSessionId":"$session"}"""

  // ── the signal ────────────────────────────────────────────────────────────────────────────

  @Test fun `carried 2, installed 0 does not print only the green applied line`() {
    val session = "sess-b2"
    val a = classBytes("a/HomeKt", "Home.kt")
    val b = classBytes("a/DetailKt", "Detail.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a, "a/DetailKt" to b))
    server = FakeReloadServer(session, okBody = { ok(2, 0, listOf("a/HomeKt", "a/DetailKt"), it) })

    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue("the green applied line is still printed: $out", out.contains("hotReload: applied — reloadedCount=2"))
    // ...and the refusal rides the existing amber channel beside it.
    assertTrue("the user must learn NOTHING took: $out", out.contains("hotReload: partial — "))
    assertTrue(out.contains("REFUSED to install all 2 class(es)"))
    assertTrue("the refused classes must be NAMED: $out", out.contains("a/HomeKt"))
    assertTrue("and the remedy stated: $out", out.contains("Rebuild + reinstall"))
  }

  @Test fun `NO FALSE ALARM — a partial install (2 of 3) prints nothing extra`() {
    // This is the ordinary shape, not a failure: a first push after an install legitimately carries
    // DEX-resident `data class`/`enum` siblings next to the edited file. Amber here would be a false
    // alarm on a healthy reload.
    val session = "sess-mixed"
    val a = classBytes("a/HomeKt", "Home.kt")
    val b = classBytes("a/DetailKt", "Detail.kt")
    val c = classBytes("a/State", "State.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a, "a/DetailKt" to b, "a/State" to c))
    server = FakeReloadServer(session, okBody = { ok(3, 2, listOf("a/State"), it) })

    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue(out.contains("hotReload: applied — reloadedCount=3"))
    assertFalse("a partial install is normal and must stay silent: $out", out.contains("hotReload: partial — "))
  }

  @Test fun `AN OLDER RUNTIME — appliedCount -1 reports nothing extra`() {
    // `-1` means "did not report", deliberately distinct from `0`. Treating an old runtime as a
    // failed reload is the mirror-image false alarm.
    val session = "sess-old"
    val a = classBytes("a/HomeKt", "Home.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a))
    server = FakeReloadServer(session, okBody = {
      """{"kind":"ok","reloadedCount":1,"skippedRClasses":[],"structuralKeyCount":0,""" +
        """"bodyChangedKeyCount":1,"rememberReinitCount":0,"processSessionId":"$it"}"""
    })

    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue(out.contains("hotReload: applied — reloadedCount=1"))
    assertFalse("an old runtime must not be painted as a failure: $out", out.contains("hotReload: partial — "))
  }

  // ── the leg tag, at the real call site ────────────────────────────────────────────────────

  /**
   * `HotReloadTask` serves both legs, so the applied line must say which one it is, and the proof has
   * to come from a real `push()`, not from the pure marker function.
   *
   * With Android and Desktop reloading in one Gradle invocation, untagged lines would let the IDE
   * credit a desktop success to the connected device. A pure-function test of
   * [HotReloadMarkers.applied] would pass with the call site still emitting the untagged overload, so
   * these two drive the `@TaskAction`.
   *
   * This one is the desktop leg: [HotReloadTask.useAdbForwarding] `false` (in-process server on
   * loopback, no device), which is how `InterpreterCompilerGradlePlugin` configures the JVM leg.
   */
  @Test fun `THE LEG TAG — a desktop push says leg=desktop on the line the IDE parses`() {
    val session = "sess-leg-desktop"
    val a = classBytes("a/HomeKt", "Home.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a))
    server = FakeReloadServer(session, okBody = { ok(1, 1, emptyList(), it) })

    // `newTask` sets `useAdbForwarding = false`: the desktop shape.
    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue("the leg must be named: $out", out.contains("hotReload: applied — reloadedCount=1 leg=desktop"))
    assertFalse("and must not claim the android leg: $out", out.contains("leg=android"))
  }

  /**
   * The Android leg: [HotReloadTask.useAdbForwarding] `true`, the only shape in which host port and
   * device port differ. The daemon-scoped forward memo is pre-armed (the state of every push after
   * the first in a session) so this spawns no real `adb`, exactly as [RenderConfirmationTest] does.
   */
  @Test fun `THE LEG TAG — an android push says leg=android on the line the IDE parses`() {
    val session = "sess-leg-android"
    val a = classBytes("a/HomeKt", "Home.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a))
    // Bind the fake app inside the reserved android forward band and derive the device port that maps
    // onto it, so `hostPortFor(useAdb = true, isLoopback = true, devicePort)` is exactly where it listens.
    server = (0 until HOTSWAN_PORT_SCAN_RANGE).firstNotNullOfOrNull { offset ->
      runCatching {
        FakeReloadServer(session, okBody = { ok(1, 1, emptyList(), it) }, bindPort = ANDROID_LOCAL_FORWARD_BASE + offset)
      }.getOrNull()
    } ?: error("no free port in the reserved android forward band $ANDROID_LOCAL_FORWARD_BASE+")
    val devicePort = HOTSWAN_PORT_SCAN_START + (server!!.port - ANDROID_LOCAL_FORWARD_BASE)
    assertEquals(
      "the harness must model the real android mapping",
      server!!.port,
      hostPortFor(useAdb = true, isLoopback = true, devicePort = devicePort),
    )

    val task = newTask(classDir, mirror, devicePort)
    task.useAdbForwarding.set(true)
    task.sessionCache.get().markForwarded(System.getenv("ANDROID_SERIAL").orEmpty(), devicePort)
    val out = capturingGradleLog { task.push() }

    assertTrue("the leg must be named: $out", out.contains("hotReload: applied — reloadedCount=1 leg=android"))
    assertFalse("and must not claim the desktop leg: $out", out.contains("leg=desktop"))
  }

  // ── the ledger ────────────────────────────────────────────────────────────────────────────

  @Test fun `a refused class is NOT recorded as delivered`() {
    val session = "sess-ledger"
    val home = classBytes("a/HomeKt", "Home.kt")
    val state = classBytes("a/State", "State.kt")
    val (classDir, mirror, committedFile) = stage(session, mapOf("a/HomeKt" to home, "a/State" to state))
    // The device took the edited facade and refused the DEX-resident state holder.
    server = FakeReloadServer(session, okBody = { ok(2, 1, listOf("a/State"), it) })

    newTask(classDir, mirror, server!!.port).push()

    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue("the class that really was installed must be recorded", promoted.containsKey("a/HomeKt"))
    assertFalse(
      "a class the DEVICE refused must not be recorded as delivered — the next build would " +
        "classify it unchanged and never re-send it, losing the edit silently",
      promoted.containsKey("a/State"),
    )
  }

  @Test fun `a fully-installed push still promotes everything it sent`() {
    val session = "sess-clean"
    val home = classBytes("a/HomeKt", "Home.kt")
    val detail = classBytes("a/DetailKt", "Detail.kt")
    val (classDir, mirror, committedFile) = stage(session, mapOf("a/HomeKt" to home, "a/DetailKt" to detail))
    server = FakeReloadServer(session, okBody = { ok(2, 2, emptyList(), it) })

    newTask(classDir, mirror, server!!.port).push()

    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue(promoted.containsKey("a/HomeKt"))
    assertTrue("nothing was refused, so nothing may be withheld from the ledger", promoted.containsKey("a/DetailKt"))
  }

  // ── the confirmation's attribution, at the call site ──────────────────────────────────────

  private fun okWithGeneration(gen: Long, session: String): String =
    """{"kind":"ok","reloadedCount":2,"skippedRClasses":[],"message":"","appliedCount":2,""" +
      """"structuralKeyCount":0,"bodyChangedKeyCount":1,"rememberReinitCount":0,""" +
      """"refusedClasses":[],"reloadGeneration":$gen,"processSessionId":"$session"}"""

  private fun confirmAbout(gen: Long): String =
    """{"generation":$gen,"settled":true,"recomposerIdle":true,"settleMs":120,"caughtCount":0,""" +
      """"firstErrorClass":"","firstErrorMessage":"","invalidationError":""}"""

  @Test fun `THE MISATTRIBUTION — a confirmation about a DIFFERENT push is not reported as this one`() {
    // The device answers about the newest settle whose generation is `>=` the ask, so on back-to-back
    // saves (including literal-only saves, which take a generation from the same counter) an older
    // push can be handed a newer one's clean verdict. Worst shape: this push threw, the next one was
    // fine, and this line reads `rendered`.
    val session = "sess-gen"
    val a = classBytes("a/HomeKt", "Home.kt")
    val b = classBytes("a/DetailKt", "Detail.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a, "a/DetailKt" to b))
    server = FakeReloadServer(
      session,
      okBody = { okWithGeneration(4, it) },
      // The device answers about generation 9, a later push's settle.
      confirmBody = { confirmAbout(9) },
    )

    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue("the pusher must have asked at all: ${server!!.asks}", server!!.asks.isNotEmpty())
    assertTrue("the ask must name OUR generation: ${server!!.asks}", server!!.asks[0].contains("\"generation\":4"))
    assertFalse(
      "a verdict about another push may not be printed as this one's: $out",
      out.contains("hotReload: rendered — "),
    )
    assertTrue(
      "it must degrade to the headless unproven shape: $out",
      out.contains("hotReload: render-unconfirmed — "),
    )
  }

  @Test fun `a confirmation about THIS push is still reported`() {
    val session = "sess-gen-ok"
    val a = classBytes("a/HomeKt", "Home.kt")
    val b = classBytes("a/DetailKt", "Detail.kt")
    val (classDir, mirror, _) = stage(session, mapOf("a/HomeKt" to a, "a/DetailKt" to b))
    server = FakeReloadServer(
      session,
      okBody = { okWithGeneration(4, it) },
      confirmBody = { confirmAbout(4) },
    )

    val out = capturingGradleLog { newTask(classDir, mirror, server!!.port).push() }

    assertTrue("the matching verdict must survive the guard: $out", out.contains("hotReload: rendered — "))
    assertFalse(out.contains("hotReload: render-unconfirmed — "))
  }

  // ── the marker's own shape ────────────────────────────────────────────────────────────────

  @Test fun `the marker rides the EXISTING partial channel, so no IDE change is needed`() {
    val line = HotReloadMarkers.nothingInstalled(4, listOf("a/A", "a/B"))
    assertTrue("must reuse `partial`, which the IDE already renders amber: $line", line.startsWith("hotReload: partial — "))
    // It must not register as the applied marker, or a multi-leg reload's class count changes
    // meaning (the same guard the device-verdict line carries).
    assertEquals(null, Regex("hotReload: applied[^\\n]*?reloadedCount=(\\d+)").find(line))
  }

  @Test fun `a long refusal list is capped rather than shipping a wall of text`() {
    // Probes are chosen so they can fail: `a/Class40` would be last (no trailing comma) even with the
    // cap removed, and `a/Class1` without the comma would also match `a/Class10`.
    val many = (1..40).map { "a/Class$it" }
    val line = HotReloadMarkers.nothingInstalled(40, many)
    assertTrue("must state how many it dropped: $line", line.contains("(+32 more)"))
    assertFalse("a name past the cap must not appear at all: $line", line.contains("a/Class9"))
    assertTrue("…while the first is named: $line", line.contains("a/Class1,"))
  }

  @Test fun `a device that named no classes still produces a usable line`() {
    val line = HotReloadMarkers.nothingInstalled(3, emptyList())
    assertTrue(line.startsWith("hotReload: partial — "))
    assertFalse("no dangling 'Refused:' with nothing after it: $line", line.contains("Refused:"))
  }
}
