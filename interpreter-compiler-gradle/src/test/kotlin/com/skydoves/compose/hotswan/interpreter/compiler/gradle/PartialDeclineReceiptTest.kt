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
 * A partial decline must be visible in the reload receipt.
 *
 * The device reports `Ok.appliedCount` (classes it installed) and `Ok.refusedClasses` (the ones it did
 * not). The receipt's `acceptedClasses` and `declinedClasses` must be derived from those, so host-side
 * tooling that reads the receipt sees the shortfall. `reloadedCount` is not a safe source: some
 * runtimes report it as "classes carried" rather than "classes installed".
 *
 * Driven through the real `@TaskAction` against a loopback server that speaks the wire protocol, and
 * asserted on the receipt written to disk, so a wrong counter in the assignment cannot pass.
 */
class PartialDeclineReceiptTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeReloadServer? = null

  @After fun tearDown() {
    server?.close()
  }

  /** Answers a heartbeat probe, then an `InterpreterReloadRequest` with a caller-chosen `Ok` body. */
  private class FakeReloadServer(
    val sessionId: String,
    val okBody: (String) -> String,
  ) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val client = socket.accept()
          client.use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            ByteArray(size).also { b -> input.readFully(b) }
            when (type) {
              FRAME_TYPE_HEARTBEAT -> it.getOutputStream().write(
                frame(FRAME_TYPE_HEARTBEAT, """{"kind":"heartbeat","sessionId":"$sessionId"}"""),
              )
              HotReloadTask.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST -> it.getOutputStream().write(
                frame(HotReloadTask.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, okBody(sessionId)),
              )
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

  private fun stage(session: String, pendingNames: Map<String, ByteArray>): Pair<File, File> {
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
    return classDir to mirror
  }

  /**
   * The task and the root directory its receipt lands under. The recorder resolves
   * `build/hotswan/reload-receipt.json` against `project.rootProject`, which for a `ProjectBuilder`
   * project is the directory handed in here, so the test can read the document the IDE would.
   */
  private fun newTask(classDir: File, mirror: File, port: Int): Pair<HotReloadTask, File> {
    val projectDir = tmp.newFolder()
    val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.appOwnFingerprintDir.set(mirror)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("test")
    task.readTimeoutMs.set(5_000)
    return task to projectDir
  }

  /** The single leg of the receipt this invocation wrote, as `field → raw JSON value`. */
  private fun legOf(rootDir: File): Map<String, String> {
    val file = File(rootDir, ReloadReceiptWriterContract.RELATIVE_PATH)
    check(file.isFile) { "no receipt was written to ${file.absolutePath} — the assertions would be vacuous" }
    val text = file.readText()
    val body = Regex("""\{[^{}]*"outcome"[^{}]*}""").find(text)?.value
      ?: error("the receipt has no leg object — the assertions would be vacuous:\n$text")
    return Regex(""""([A-Za-z]+)"\s*:\s*("(?:[^"\\]|\\.)*"|[^,\n}]+)""").findAll(body)
      .associate { it.groupValues[1] to it.groupValues[2].trim().trim('"') }
  }

  private fun ok(reloadedCount: Int, appliedCount: Int, refused: List<String>, message: String, session: String): String =
    """{"kind":"ok","reloadedCount":$reloadedCount,"skippedRClasses":[],"message":"$message",""" +
      """"appliedCount":$appliedCount,"structuralKeyCount":0,"bodyChangedKeyCount":1,""" +
      """"rememberReinitCount":0,"refusedClasses":[${refused.joinToString(",") { "\"$it\"" }}],""" +
      """"processSessionId":"$session"}"""

  // ── partial declines ──────────────────────────────────────────────────────────────────────

  /**
   * Two of three classes installed, the third named in `Ok.refusedClasses`: the refusal must be
   * counted in `declinedClasses`, not only named in the ledger.
   */
  @Test fun `a refused class is COUNTED in the receipt, not only named in the ledger`() {
    val session = "sess-partial-decline"
    val (classDir, mirror) = stage(
      session,
      mapOf(
        "a/HomeKt" to classBytes("a/HomeKt", "Home.kt"),
        "a/DetailKt" to classBytes("a/DetailKt", "Detail.kt"),
        "a/State" to classBytes("a/State", "State.kt"),
      ),
    )
    // What `refusalNote` puts on the wire whenever `refusedClasses` is non-empty.
    val note = "1 class(es) could not be swapped (already resident in the install-time DEX ...): a/State"
    server = FakeReloadServer(session, okBody = { ok(2, 2, listOf("a/State"), note, it) })

    val (task, rootDir) = newTask(classDir, mirror, server!!.port)
    task.push()

    val leg = legOf(rootDir)
    assertEquals("what the push carried", "3", leg["pushedClasses"])
    assertEquals("what the device INSTALLED — Ok.appliedCount, never a carried count", "2", leg["acceptedClasses"])
    assertEquals("…and the shortfall must be COUNTED, not only named", "1", leg["declinedClasses"])
    assertEquals("PARTIAL — the applicable edit did apply", "PARTIAL", leg["outcome"])
  }

  /**
   * A runtime whose `reloadedCount` means "carried" reports `reloadedCount > appliedCount` with no
   * `refusedClasses` list. Deriving both counts from `appliedCount` keeps the receipt correct under
   * either convention.
   */
  @Test fun `a runtime whose reloadedCount still means CARRIED does not inflate acceptedClasses`() {
    val session = "sess-carried-convention"
    val (classDir, mirror) = stage(
      session,
      mapOf(
        "a/HomeKt" to classBytes("a/HomeKt", "Home.kt"),
        "a/DetailKt" to classBytes("a/DetailKt", "Detail.kt"),
        "a/State" to classBytes("a/State", "State.kt"),
      ),
    )
    server = FakeReloadServer(session, okBody = { ok(3, 2, emptyList(), "", it) })

    val (task, rootDir) = newTask(classDir, mirror, server!!.port)
    task.push()

    val leg = legOf(rootDir)
    assertEquals("the INSTALL count, not the carried count", "2", leg["acceptedClasses"])
    assertEquals("the gap the two counters describe is a decline", "1", leg["declinedClasses"])
  }

  // ── no false declines ─────────────────────────────────────────────────────────────────────

  /** A clean push declined nothing, so nothing may be reported as declined. */
  @Test fun `NO FALSE ALARM — a fully installed push still reports zero declines`() {
    val session = "sess-clean-receipt"
    val (classDir, mirror) = stage(
      session,
      mapOf("a/HomeKt" to classBytes("a/HomeKt", "Home.kt"), "a/DetailKt" to classBytes("a/DetailKt", "Detail.kt")),
    )
    server = FakeReloadServer(session, okBody = { ok(2, 2, emptyList(), "", it) })

    val (task, rootDir) = newTask(classDir, mirror, server!!.port)
    task.push()

    val leg = legOf(rootDir)
    assertEquals("APPLIED", leg["outcome"])
    assertEquals("2", leg["acceptedClasses"])
    assertEquals("nothing was refused, so nothing may be counted as declined", "0", leg["declinedClasses"])
  }

  /**
   * `appliedCount = -1` means "did not report", never "reported zero". A runtime without the counter
   * keeps `reloadedCount`; reading it as a total decline would report every reload as a stale edit.
   */
  @Test fun `AN OLDER RUNTIME — appliedCount -1 keeps reloadedCount and declines nothing`() {
    val session = "sess-old-receipt"
    val (classDir, mirror) = stage(session, mapOf("a/HomeKt" to classBytes("a/HomeKt", "Home.kt")))
    server = FakeReloadServer(session, okBody = {
      """{"kind":"ok","reloadedCount":1,"skippedRClasses":[],"structuralKeyCount":0,""" +
        """"bodyChangedKeyCount":1,"rememberReinitCount":0,"processSessionId":"$it"}"""
    })

    val (task, rootDir) = newTask(classDir, mirror, server!!.port)
    task.push()

    val leg = legOf(rootDir)
    assertEquals("APPLIED", leg["outcome"])
    assertEquals("an unreported install count degrades to the one the runtime did send", "1", leg["acceptedClasses"])
    assertEquals("and never to a fabricated decline", "0", leg["declinedClasses"])
  }
}
