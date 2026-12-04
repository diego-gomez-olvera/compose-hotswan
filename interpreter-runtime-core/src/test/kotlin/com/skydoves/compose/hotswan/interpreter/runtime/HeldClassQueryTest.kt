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
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest

/**
 * The device half of "what do you already hold?".
 *
 * The pusher's already-delivered filters are gated on a delivery record that only a successful push
 * writes, so a session's first push carries the whole module. On an app whose Java heap cannot take
 * that frame the runtime refuses it, the record is never written, and the next push is
 * byte-identical, so the app could never reload. The device can answer instead: most of those
 * classes ship byte-identical inside its own APK (`assets/hotswan-v2/classes/`).
 *
 * What must be true, and is tested here:
 *  - Content, never names. A class the process holds under the same name but different bytes is
 *    not held: that difference is the user's edit.
 *  - "Holds" means what it would resolve, i.e. the last reload installed for that class, or the APK
 *    baseline when no reload has touched it. Anything less loses an undo: a user reverting an edit
 *    pushes the baseline bytes at a process that is running the edited ones.
 *  - Every uncertainty answers "not held". The reply is a skip list, so an unwired probe, an
 *    unreadable baseline or a throwing lookup can only ever produce a bigger push.
 */
class HeldClassQueryTest {

  private object ImmediateMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  /** A `FooKt` facade carrying one static `int`: shadow-eligible, so the table always takes it. */
  private fun facadeBytes(name: String, value: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, value).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A sealed subclass: matches no shadow carve-out, so a DEX-resident one is refused. */
  private fun sealedSubclassBytes(name: String, parent: String, field: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, parent, null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, field, "I", null, null).visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
    mv.visitCode()
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A [ClassTable] whose APK baseline is [baseline], exactly as `HotSwanRoot` wires it on a device. */
  private fun tableWithBaseline(baseline: Map<String, ByteArray>) = ClassTable().apply {
    setBaselineBytesProbe { name -> baseline[name] }
  }

  /** A facade whose static is set by a `<clinit>`, i.e. a top-level `val` that is not a constant. */
  private fun facadeWithClinitBytes(name: String, value: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, null).visitEnd()
    val mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
    mv.visitCode()
    mv.visitLdcInsn(value)
    mv.visitFieldInsn(Opcodes.PUTSTATIC, name, "X", "I")
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * [name] runs from the install-time DEX with no baseline bytes (a user class kept verbatim), and the
   * APK's digest index recorded [installed] for it (`null`: an APK built before the index existed).
   */
  private fun dexResidentTable(name: String, installed: ByteArray?) = ClassTable().apply {
    setArtClassProbe { true }
    setBaselineBytesProbe { null }
    if (installed != null) setInstallDigestProbe { if (it == name) sha256Hex(installed) else null }
  }

  // ── the pure decision ───────────────────────────────────────────────────────────────────────

  @Test
  fun `only the offers whose digest matches what this process holds come back`() {
    val mine = mapOf("a/Held" to "aa".repeat(32), "a/Different" to "bb".repeat(32))
    val held = HotSwanV2Server.heldClassNames(
      linkedMapOf(
        "a/Held" to "aa".repeat(32),
        // Same name, different bytes: this is the edit, and it must ship.
        "a/Different" to "cc".repeat(32),
        // A class this process has never seen at all (a brand-new file, or a refused ride-along).
        "a/Unknown" to "dd".repeat(32),
      ),
    ) { mine[it] }
    assertEquals(listOf("a/Held"), held)
  }

  @Test
  fun `every uncertainty answers not-held, because the reply is a skip list`() {
    // A lookup that throws (an unreadable asset, a probe wired to something that died) must not
    // fail the query; it must simply leave that class in the push.
    val thrown = HotSwanV2Server.heldClassNames(mapOf("a/B" to "aa".repeat(32))) { error("boom") }
    assertEquals(emptyList<String>(), thrown)
    // A lookup that knows nothing.
    assertEquals(emptyList<String>(), HotSwanV2Server.heldClassNames(mapOf("a/B" to "aa".repeat(32))) { null })
    // A blank offer cannot match anything, even a blank answer; otherwise a host bug that emitted
    // empty digests would silently withhold the whole push.
    assertEquals(emptyList<String>(), HotSwanV2Server.heldClassNames(mapOf("a/B" to "")) { "" })
    assertEquals(emptyList<String>(), HotSwanV2Server.heldClassNames(emptyMap()) { "aa".repeat(32) })
  }

  @Test
  fun `the answer preserves the order it was asked in`() {
    val q = linkedMapOf("a/C" to "11".repeat(32), "a/A" to "22".repeat(32), "a/B" to "33".repeat(32))
    assertEquals(listOf("a/C", "a/A", "a/B"), HotSwanV2Server.heldClassNames(q) { q[it] })
  }

  // ── what the table actually holds ───────────────────────────────────────────────────────────

  @Test
  fun `a class only in the APK baseline is held at the baseline digest`() {
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val table = tableWithBaseline(mapOf("com/app/ColorKt" to baseline))
    assertEquals(sha256Hex(baseline), table.heldClassDigest("com/app/ColorKt"))
    // …and the digest is the same string the host writes into its delivery record
    // (`EmittedClassFingerprint.hash`): SHA-256, lowercase hex, untruncated. A drift here does not
    // fail loudly (it makes the device answer "I hold nothing"), so it is pinned.
    assertEquals(64, table.heldClassDigest("com/app/ColorKt")!!.length)
    assertTrue(table.heldClassDigest("com/app/ColorKt")!!.all { it in "0123456789abcdef" })
  }

  @Test
  fun `a class in neither the baseline nor the table is not held`() {
    assertNull(tableWithBaseline(emptyMap()).heldClassDigest("com/app/Nope"))
    // No probe wired at all (desktop before an explicit install, or a bare fixture): the required
    // degradation is "I hold nothing", never a throw.
    assertNull(ClassTable().heldClassDigest("com/app/Nope"))
  }

  @Test
  fun `an unreadable baseline is not held, and does not throw`() {
    val table = ClassTable().apply { setBaselineBytesProbe { error("asset read failed") } }
    assertNull(table.heldClassDigest("com/app/ColorKt"))
  }

  @Test
  fun `after a reload the process reports the bytes it INSTALLED, not the APK's`() {
    // This is the revert case, from the device's side. Baseline says X=1; a reload installs X=2.
    // Reporting the baseline digest here is what would let the pusher skip the user's undo.
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val edited = facadeBytes("com/app/ColorKt", 2)
    val table = tableWithBaseline(mapOf("com/app/ColorKt" to baseline))
    assertTrue(table.swapAndCollectComposableKeyDelta(edited).installed)
    assertEquals(sha256Hex(edited), table.heldClassDigest("com/app/ColorKt"))
    assertNotEquals(sha256Hex(baseline), table.heldClassDigest("com/app/ColorKt"))
  }

  @Test
  fun `the undo is pushed - baseline bytes offered to a process running the edit are NOT held`() {
    // The end-to-end statement of the case above, in the pusher's own terms.
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val edited = facadeBytes("com/app/ColorKt", 2)
    val table = tableWithBaseline(mapOf("com/app/ColorKt" to baseline))
    table.swapAndCollectComposableKeyDelta(edited)
    val answer = HotSwanV2Server.heldClassNames(mapOf("com/app/ColorKt" to sha256Hex(baseline))) {
      table.heldClassDigest(it)
    }
    assertEquals(
      "reverting an edit must still push: the app is running the EDITED bytes",
      emptyList<String>(),
      answer,
    )
    // …and the very next push, once the undo has been applied, is skippable again.
    table.swapAndCollectComposableKeyDelta(baseline)
    assertEquals(
      listOf("com/app/ColorKt"),
      HotSwanV2Server.heldClassNames(mapOf("com/app/ColorKt" to sha256Hex(baseline))) { table.heldClassDigest(it) },
    )
  }

  @Test
  fun `revertToBaseline stops the process claiming the reload's bytes`() {
    // The withheld-lambda rollback puts a class back to the installed build. A stale claim
    // would make the pusher skip the very re-send that repairs it.
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val edited = facadeBytes("com/app/ColorKt", 2)
    val table = tableWithBaseline(mapOf("com/app/ColorKt" to baseline))
    table.swapAndCollectComposableKeyDelta(edited)
    assertEquals(sha256Hex(edited), table.heldClassDigest("com/app/ColorKt"))
    assertTrue(table.revertToBaseline("com/app/ColorKt"))
    assertEquals(sha256Hex(baseline), table.heldClassDigest("com/app/ColorKt"))
  }

  @Test
  fun `unregister stops the process claiming anything a reload installed`() {
    val baseline = facadeBytes("com/app/GoneKt", 1)
    val edited = facadeBytes("com/app/GoneKt", 2)
    val table = tableWithBaseline(mapOf("com/app/GoneKt" to baseline))
    table.swapAndCollectComposableKeyDelta(edited)
    table.unregister("com/app/GoneKt")
    assertEquals(sha256Hex(baseline), table.heldClassDigest("com/app/GoneKt"))
    // With no baseline either, an unregistered class is held by nothing.
    val bare = ClassTable()
    bare.swapAndCollectComposableKeyDelta(edited)
    assertEquals(sha256Hex(edited), bare.heldClassDigest("com/app/GoneKt"))
    bare.unregister("com/app/GoneKt")
    assertNull(bare.heldClassDigest("com/app/GoneKt"))
  }

  @Test
  fun `a class the ART guard REFUSED is never claimed as held`() {
    // A refused ride-along: DEX-resident, no shadow carve-out, deliberately not registered.
    // Recording its digest would make the pusher stop sending a class the process does not hold,
    // and the `nothing-installed` signal that reports the refusal would stop firing with it.
    val table = ClassTable().apply { setArtClassProbe { true } }
    val bytes = sealedSubclassBytes("com/app/UiState\$Idle", "com/app/UiState", "seq")
    assertFalse(table.swapAndCollectComposableKeyDelta(bytes).installed)
    assertNull(table.heldClassDigest("com/app/UiState\$Idle"))
  }

  // ── the install-time digest of a DEX-resident class ─────────────────────────────────────────

  @Test
  fun `a DEX-resident class with no baseline bytes is held at the digest the APK recorded`() {
    val bytes = facadeBytes("com/app/TokensKt", 1)
    val table = dexResidentTable("com/app/TokensKt", bytes)
    assertEquals(sha256Hex(bytes), table.heldOrInstalledDigest("com/app/TokensKt"))
    // heldClassDigest keeps its meaning (bytes this process can show); only the wider answer moves.
    assertNull(table.heldClassDigest("com/app/TokensKt"))
    // An APK with no index claims nothing.
    assertNull(dexResidentTable("com/app/TokensKt", null).heldOrInstalledDigest("com/app/TokensKt"))
    // A probe that throws is "not held", never a failed query.
    val broken = ClassTable().apply { setInstallDigestProbe { error("index unreadable") } }
    assertNull(broken.heldOrInstalledDigest("com/app/TokensKt"))
  }

  @Test
  fun `the install-time digest never outranks what the process actually holds`() {
    // Baseline bytes win over the index...
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val withBaseline = tableWithBaseline(mapOf("com/app/ColorKt" to baseline)).apply {
      setInstallDigestProbe { "ab".repeat(32) }
    }
    assertEquals(sha256Hex(baseline), withBaseline.heldOrInstalledDigest("com/app/ColorKt"))
    // ...and so does a reload this process installed, so the user's undo still ships.
    val original = facadeBytes("com/app/TokensKt", 1)
    val edited = facadeBytes("com/app/TokensKt", 2)
    val table = dexResidentTable("com/app/TokensKt", original)
    assertTrue(table.swapAndCollectComposableKeyDelta(edited).installed)
    assertEquals(sha256Hex(edited), table.heldOrInstalledDigest("com/app/TokensKt"))
    assertEquals(
      "undoing the edit must push: the app runs the EDITED bytes, not the APK's",
      emptyList<String>(),
      HotSwanV2Server.heldClassNames(mapOf("com/app/TokensKt" to sha256Hex(original))) { table.heldOrInstalledDigest(it) },
    )
    // Unregistered, the class is the DEX's again.
    table.unregister("com/app/TokensKt")
    assertEquals(sha256Hex(original), table.heldOrInstalledDigest("com/app/TokensKt"))
  }

  @Test
  fun `a byte-identical ride-along of an unedited DEX-resident class is not shadow-registered`() {
    val bytes = facadeWithClinitBytes("com/app/TokensKt", 1)
    // Without the APK's record the push cannot be told from an edit: registered and claimed as a
    // static-init change, which makes the first push after an app start recompose the tree.
    val blind = dexResidentTable("com/app/TokensKt", null).swapAndCollectComposableKeyDelta(bytes)
    assertTrue(blind.installed)
    assertEquals(setOf("com/app/TokensKt"), blind.staticInitChangedClasses)
    // With it, the push is proven to be what the app already runs.
    val known = dexResidentTable("com/app/TokensKt", bytes)
    val delta = known.swapAndCollectComposableKeyDelta(bytes)
    assertFalse(delta.installed)
    assertTrue(delta.staticInitChangedClasses.isEmpty())
    assertNull(known.findInterpretedClass("com/app/TokensKt"))
  }

  @Test
  fun `an edited DEX-resident class still lands, and its install digest cannot make the overlay authoritative`() {
    val original = facadeWithClinitBytes("com/app/TokensKt", 1)
    val edited = facadeWithClinitBytes("com/app/TokensKt", 2)
    val table = dexResidentTable("com/app/TokensKt", original)
    assertTrue("an edit must land", table.swapAndCollectComposableKeyDelta(edited).installed)
    val registered = table.findInterpretedClass("com/app/TokensKt")!!
    // Differing class bytes are not proof the <clinit> changed. Taking the overlay on them would mint
    // a second instance of whatever the initializer builds (the multiple-DataStores crash).
    assertFalse(registered.staticInitReloaded)
    assertTrue(registered.clinitDeferredUntilArtMiss)
  }

  // ── over the wire ───────────────────────────────────────────────────────────────────────────

  @Test
  fun `the server answers from the APK's record for an unedited DEX-resident class, and not for an edited one`() {
    val original = facadeBytes("com/app/TokensKt", 1)
    val edited = facadeBytes("com/app/TokensKt", 2)
    withServer(dexResidentTable("com/app/TokensKt", original)) { port, _ ->
      Socket().use { socket ->
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
        socket.soTimeout = 10_000
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        fun held(digest: String): List<String> {
          out.write(Protocol.encodeHeldClassQuery(Messages.HeldClassQuery(mapOf("com/app/TokensKt" to digest))))
          out.flush()
          val (type, body) = readReply(input)
          assertEquals(Protocol.FRAME_TYPE_HELD_CLASS_REPLY, type)
          return Protocol.decodeHeldClassReplyFromPayload(body.toByteArray(Charsets.UTF_8)).held
        }
        assertEquals(listOf("com/app/TokensKt"), held(sha256Hex(original)))
        assertEquals(emptyList<String>(), held(sha256Hex(edited)))
      }
    }
  }

  @Test
  fun `the server answers a held-class query, and the connection stays aligned behind it`() {
    val baseline = facadeBytes("com/app/ColorKt", 1)
    val other = facadeBytes("com/app/ShapeKt", 5)
    val table = tableWithBaseline(mapOf("com/app/ColorKt" to baseline, "com/app/ShapeKt" to other))
    withServer(table) { port, sessionId ->
      val query = Messages.HeldClassQuery(
        linkedMapOf(
          "com/app/ColorKt" to sha256Hex(baseline),
          // Same name, different bytes: the edit.
          "com/app/ShapeKt" to sha256Hex(facadeBytes("com/app/ShapeKt", 6)),
          "com/app/BrandNew" to "ee".repeat(32),
        ),
      )
      Socket().use { socket ->
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
        socket.soTimeout = 10_000
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        out.write(Protocol.encodeHeldClassQuery(query))
        out.flush()
        val (type, body) = readReply(input)
        assertEquals(Protocol.FRAME_TYPE_HELD_CLASS_REPLY, type)
        val reply = Protocol.decodeHeldClassReplyFromPayload(body.toByteArray(Charsets.UTF_8))
        assertEquals(listOf("com/app/ColorKt"), reply.held)
        // The pusher requires this to equal what its identity probe saw before it thins anything:
        // an answer about a process that has since restarted would skip classes the new one lacks.
        assertEquals(sessionId, reply.sessionId)

        // The query must consume exactly its own frame: a second frame behind it has to parse.
        out.write(Protocol.encodeHeartbeat(Messages.Heartbeat()))
        out.flush()
        val (hbType, hbBody) = readReply(input)
        assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, hbType)
        assertEquals(
          sessionId,
          Protocol.decodeHeartbeat(
            byteArrayOf(Protocol.FRAME_TYPE_HEARTBEAT, 0, 0, 0, hbBody.toByteArray(Charsets.UTF_8).size.toByte()) +
              hbBody.toByteArray(Charsets.UTF_8),
          ).sessionId,
        )
      }
    }
  }

  @Test
  fun `a query the app has nothing to say about is answered with an empty held list`() {
    withServer(ClassTable()) { port, _ ->
      Socket().use { socket ->
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
        socket.soTimeout = 10_000
        socket.getOutputStream().apply {
          write(Protocol.encodeHeldClassQuery(Messages.HeldClassQuery(mapOf("a/B" to "aa".repeat(32)))))
          flush()
        }
        val (type, body) = readReply(DataInputStream(socket.getInputStream()))
        assertEquals(Protocol.FRAME_TYPE_HELD_CLASS_REPLY, type)
        assertEquals(
          emptyList<String>(),
          Protocol.decodeHeldClassReplyFromPayload(body.toByteArray(Charsets.UTF_8)).held,
        )
      }
    }
  }

  private fun withServer(table: ClassTable, block: (port: Int, sessionId: String) -> Unit) {
    var lastFailure: Throwable? = null
    repeat(8) {
      val candidate = ServerSocket().use {
        it.reuseAddress = true
        it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        it.localPort
      }
      val server = HotSwanV2Server(
        InterpreterDispatcher(table, StubArtBridge()),
        javaClass.classLoader!!,
        basePort = candidate,
        portScanRange = 1,
        mainThread = ImmediateMainThread,
      )
      server.start()
      try {
        if (!server.isBound) {
          lastFailure = AssertionError("port $candidate was taken between reserve and bind")
          return@repeat
        }
        block(server.boundPort, server.sessionId)
        return
      } finally {
        server.stop()
      }
    }
    throw AssertionError("could not start a server on a free loopback port", lastFailure)
  }

  private fun readReply(input: DataInputStream): Pair<Byte, String> {
    val type = input.readByte()
    val size = input.readInt()
    require(size in 0..(4 * 1024 * 1024)) { "reply size $size out of range" }
    return type to String(ByteArray(size).also { input.readFully(it) }, Charsets.UTF_8)
  }
}
