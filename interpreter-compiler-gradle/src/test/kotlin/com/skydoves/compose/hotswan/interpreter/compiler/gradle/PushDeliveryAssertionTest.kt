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
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Drives the real `@TaskAction` ([HotReloadTask.push]), the entry point Gradle invokes, against a
 * loopback server that speaks the wire protocol. [DeliveryLedgerTest] pins the pure rules; this test
 * asserts on the two things the user can be harmed by:
 *
 *  1. **what left the machine**: the `interpClasses` keys the server received, and
 *  2. **what the pusher then recorded as delivered**: the promoted committed fingerprint, which every
 *     later build's already-delivered filters trust.
 *
 * A `.class` the encode loop cannot parse must be withheld from both. If it stayed inside the promoted
 * body, its committed record would advance and every later build would classify it "already
 * delivered", losing the edit until its bytes changed again.
 */
class PushDeliveryAssertionTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeReloadServer? = null

  @After fun tearDown() {
    server?.close()
    System.clearProperty("hotswan.only")
  }

  // ── the fake device ─────────────────────────────────────────────────────────────────────────────

  /**
   * Answers exactly what `HotReloadTask` speaks: a HEARTBEAT (`0x03`) probe with a `sessionId`, then
   * an `InterpreterReloadRequest` (`0x11`) answered `ok` (`0x12`). Records every reload payload so a
   * test can assert on what actually left the machine.
   */
  private class FakeReloadServer(val sessionId: String) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val payloads = CopyOnWriteArrayList<String>()
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          Socket().let { }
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

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  private fun classBytes(name: String, source: String?): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (source != null) cw.visitSource(source, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun write(dir: File, internalName: String, bytes: ByteArray): File =
    File(dir, "$internalName.class").also {
      it.parentFile.mkdirs()
      it.writeBytes(bytes)
    }

  /**
   * Builds the on-disk shape `push()` reads: a class dir plus this module's own mirror carrying the
   * `.emitted-fingerprint.pending` sidecar that names the committed file. [committedNames] seeds the
   * committed record (stamped with [session] so the app-own filter may drop what the app holds), and
   * the pending body claims every name in [pendingNames].
   */
  private fun stage(
    session: String,
    committed: Map<String, ByteArray>,
    pendingNames: Map<String, ByteArray>,
  ): Triple<File, File, File> {
    val classDir = tmp.newFolder("interp", "debug")
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val committedFile = File(tmp.newFolder("emitted-fingerprint"), "debug.txt")
    committedFile.writeText(
      EmittedClassFingerprint.withSession(
        EmittedClassFingerprint.serialize(committed.mapValues { EmittedClassFingerprint.hash(it.value) }),
        session,
      ),
    )
    File(mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(
        committedFile.absolutePath,
        pendingNames.mapValues { EmittedClassFingerprint.hash(it.value) },
      ),
    )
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

  /** The `interpClasses` keys the server actually received, in wire order. */
  private fun deliveredNames(payload: String): List<String> =
    Regex("\"interpClasses\":\\{(.*)\\},\"removedClasses\"").find(payload)?.groupValues?.get(1)
      ?.let { body -> Regex("\"([A-Za-z0-9/\$_]+)\":\"").findAll(body).map { it.groupValues[1] }.toList() }
      ?: emptyList()

  // ── the tests ───────────────────────────────────────────────────────────────────────────────────

  @Test fun `an UNPARSEABLE class is withheld from the payload AND from the promoted record`() {
    val session = "sess-dp7"
    val good = classBytes("a/GoodKt", "Good.kt")
    // The corrupt file's bytes are not what the fingerprint claims: the pending body claims a name for
    // it exactly as a real build would (the extractor fingerprints the bytes it emitted).
    val corruptClaimed = classBytes("a/BrokenKt", "Broken.kt")
    val (classDir, mirror, committedFile) = stage(
      session = session,
      committed = emptyMap(),
      pendingNames = mapOf("a/GoodKt" to good, "a/BrokenKt" to corruptClaimed),
    )
    write(classDir, "a/GoodKt", good)
    write(classDir, "a/BrokenKt", "this is not a class file".toByteArray())

    server = FakeReloadServer(session)
    newTask(classDir, mirror, server!!.port).push()

    assertEquals(1, server!!.payloads.size)
    assertEquals(
      "only the parseable class may leave the machine",
      listOf("a/GoodKt"),
      deliveredNames(server!!.payloads[0]),
    )
    // The unparseable class must not be recorded as delivered, or the next build's changedSince()
    // reports it unchanged and the edit is lost.
    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue("the delivered class must be recorded", promoted.containsKey("a/GoodKt"))
    assertFalse(
      "a class that was never sent must NOT be recorded as delivered",
      promoted.containsKey("a/BrokenKt"),
    )
  }

  @Test fun `a -Dhotswan-only refusal keeps the withheld class out of the promoted record`() {
    val session = "sess-only"
    val home = classBytes("a/HomeKt", "Home.kt")
    val other = classBytes("a/OtherKt", "Other.kt")
    val (classDir, mirror, committedFile) = stage(
      session = session,
      committed = emptyMap(),
      pendingNames = mapOf("a/HomeKt" to home, "a/OtherKt" to other),
    )
    write(classDir, "a/HomeKt", home)
    write(classDir, "a/OtherKt", other)
    System.setProperty("hotswan.only", "OtherKt")

    server = FakeReloadServer(session)
    newTask(classDir, mirror, server!!.port).push()

    assertEquals(listOf("a/OtherKt"), deliveredNames(server!!.payloads[0]))
    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue(promoted.containsKey("a/OtherKt"))
    assertFalse("the filtered-out class was never sent", promoted.containsKey("a/HomeKt"))
  }

  @Test fun `a WARM push thins the already-delivered class and still records it - no refusal`() {
    // A warm push at the call site: the app already holds `a/OldKt` (committed hash matches, and the
    // record is stamped with the session the app reports), so the app-own filter drops it. That is a
    // success: the promoted record must keep it, and nothing may be withheld.
    val session = "sess-warm"
    val old = classBytes("a/OldKt", "Old.kt")
    val edited = classBytes("a/EditedKt", "Edited.kt")
    val (classDir, mirror, committedFile) = stage(
      session = session,
      committed = mapOf("a/OldKt" to old),
      pendingNames = mapOf("a/OldKt" to old, "a/EditedKt" to edited),
    )
    write(classDir, "a/OldKt", old)
    write(classDir, "a/EditedKt", edited)

    server = FakeReloadServer(session)
    newTask(classDir, mirror, server!!.port).push()

    assertEquals(
      "only the changed class ships; the already-delivered one is thinned",
      listOf("a/EditedKt"),
      deliveredNames(server!!.payloads[0]),
    )
    val promoted = EmittedClassFingerprint.parse(committedFile.readText())
    assertTrue("a legitimately thinned class stays recorded as delivered", promoted.containsKey("a/OldKt"))
    assertTrue(promoted.containsKey("a/EditedKt"))
  }

  @Test fun `the payload the server receives is exactly the classes the pusher named as delivered`() {
    val session = "sess-parity"
    val a = classBytes("a/AKt", "A.kt")
    val b = classBytes("a/BKt\$inner\$1", null)
    val staged = stage(session, emptyMap(), mapOf("a/AKt" to a, "a/BKt\$inner\$1" to b))
    val classDir = staged.first
    val mirror = staged.second
    write(classDir, "a/AKt", a)
    write(classDir, "a/BKt\$inner\$1", b)

    server = FakeReloadServer(session)
    newTask(classDir, mirror, server!!.port).push()

    val delivered = deliveredNames(server!!.payloads[0])
    assertEquals(setOf("a/AKt", "a/BKt\$inner\$1"), delivered.toSet())
    // …and the ledger the pusher builds from the same list names exactly one real source file (the
    // orphaned inner class carries no SourceFile and has no outer in the push).
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("a/AKt", "A.kt"), ClassOrigin("a/BKt\$inner\$1", null)),
      withheld = emptyList(),
      alreadyLiveClassCount = 0,
    )
    assertEquals(listOf("A.kt"), ledger.deliveredFiles)
    assertEquals(1, ledger.unattributedDeliveredClassCount)
  }

  @Test fun `every class in a clean push is recorded, and the payload carries a decodable class`() {
    val session = "sess-clean"
    val a = classBytes("a/AKt", "A.kt")
    val (classDir, mirror, committedFile) = stage(session, emptyMap(), mapOf("a/AKt" to a))
    write(classDir, "a/AKt", a)

    server = FakeReloadServer(session)
    newTask(classDir, mirror, server!!.port).push()

    val payload = server!!.payloads[0]
    val b64 = Regex("\"a/AKt\":\"([^\"]*)\"").find(payload)!!.groupValues[1]
    assertEquals(
      "the bytes on the wire must be the bytes on disk",
      a.toList(),
      Base64.getDecoder().decode(b64).toList(),
    )
    assertTrue(EmittedClassFingerprint.parse(committedFile.readText()).containsKey("a/AKt"))
  }
}
