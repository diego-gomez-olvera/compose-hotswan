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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The pusher half of "what do you already hold?"
 *
 * The stale cross-module filter ([staleDeliveredClassFilesIn]), the app-own filter
 * ([staleDeliveredAppOwnWithSurvivorBytes]) and [thinAlreadyRefusedClassFiles] are all gated on
 * [recordDescribesRunningApp], which is false until a push has succeeded against this very process.
 * So a session's first push carries the whole module, and on an app whose Java heap cannot take that
 * frame the runtime refuses it, which never writes the record, which makes the next push
 * byte-identical: the app could never be reloaded. This fourth filter asks the app instead of the
 * record, so it needs no prior push, and drops every class whose bytes shipped inside the app's APK.
 *
 * The three properties every test here defends:
 *  1. Content, never names. A file whose bytes differ from what the app answered about must still
 *     ship: that difference is the edit.
 *  2. A skip list, so every failure means a bigger push. No answer, a wrong frame type (an older
 *     runtime), an oversized reply, a session that has moved on: all thin nothing.
 *  3. What is skipped is delivered, on the app's own word, so the delivery record advances and the
 *     session's later saves do not re-offer the same thousands of classes.
 */
class HeldClassQueryPushTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun classBytes(name: String, variant: Int = 0): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (variant != 0) {
      cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "v$variant", "I", null, null).visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun writeClass(dir: File, internalName: String, bytes: ByteArray): File {
    val f = File(dir, "$internalName.class")
    f.parentFile.mkdirs()
    f.writeBytes(bytes)
    return f
  }

  // ── step 1: the offer ───────────────────────────────────────────────────────────────────────

  @Test
  fun `the offer names each class and digests the bytes that would go on the wire`() {
    val root = tmp.newFolder("gather")
    val a = classBytes("com/app/A")
    val b = classBytes("com/app/B", variant = 2)
    val fa = writeClass(root, "com/app/A", a)
    val fb = writeClass(root, "com/app/B", b)
    val offer = heldQueryDigestsOf(listOf(fa, fb), emptyMap())
    assertEquals("com/app/A" to EmittedClassFingerprint.hash(a), offer[fa])
    assertEquals("com/app/B" to EmittedClassFingerprint.hash(b), offer[fb])
    // The same digest the delivery record is written in: one function, one meaning. A second hash
    // would drift silently, because a mismatch only ever produces a bigger push.
    assertEquals(64, offer[fa]!!.second.length)
  }

  @Test
  fun `an unreadable or unparseable candidate is never offered, so it can never be skipped`() {
    val root = tmp.newFolder("gather")
    val good = writeClass(root, "com/app/A", classBytes("com/app/A"))
    val junk = File(root, "com/app/Junk.class").apply {
      parentFile.mkdirs()
      writeBytes(byteArrayOf(1, 2, 3))
    }
    val missing = File(root, "com/app/Missing.class")
    val offer = heldQueryDigestsOf(listOf(good, junk, missing), emptyMap())
    assertEquals(setOf(good), offer.keys)
    // ...and the thinning therefore keeps them, so they reach the encode loop's own skip path.
    val thinning = thinDeviceHeldClassFiles(
      candidates = listOf(good, junk, missing),
      digestByFile = offer,
      offered = mapOf("com/app/A" to offer[good]!!.second),
      held = setOf("com/app/A", "com/app/Junk", "com/app/Missing"),
    )
    assertEquals(listOf(junk, missing), thinning.kept)
  }

  @Test
  fun `the single-read cache is reused instead of touching the disk again`() {
    val root = tmp.newFolder("gather")
    val bytes = classBytes("com/app/Cached")
    val f = File(root, "com/app/Cached.class") // deliberately never written to disk
    val offer = heldQueryDigestsOf(listOf(f), mapOf(f to (bytes to "com/app/Cached")))
    assertEquals("com/app/Cached" to EmittedClassFingerprint.hash(bytes), offer[f])
  }

  // ── step 2: the thinning ────────────────────────────────────────────────────────────────────

  @Test
  fun `a class the app holds byte-identically is dropped, and named as delivered`() {
    val root = tmp.newFolder("gather")
    val bytes = classBytes("com/app/Held")
    val f = writeClass(root, "com/app/Held", bytes)
    val offer = heldQueryDigestsOf(listOf(f), emptyMap())
    val thinning = thinDeviceHeldClassFiles(
      candidates = listOf(f),
      digestByFile = offer,
      offered = mapOf("com/app/Held" to EmittedClassFingerprint.hash(bytes)),
      held = setOf("com/app/Held"),
    )
    assertEquals(emptyList<File>(), thinning.kept)
    assertEquals(setOf(f.absolutePath), thinning.thinnedPaths)
    // The names are not decoration: they are handed to `promotePendingFingerprints` as delivered,
    // which is what stops every later save in the session re-offering the same thousands of classes.
    assertEquals(setOf("com/app/Held"), thinning.heldInternalNames)
  }

  @Test
  fun `the same name with different bytes is NOT dropped - that difference is the edit`() {
    val root = tmp.newFolder("gather")
    val edited = classBytes("com/app/Screen", variant = 9)
    val f = writeClass(root, "com/app/Screen", edited)
    val offer = heldQueryDigestsOf(listOf(f), emptyMap())
    // The app answered about the digest it was offered; here it did not name this class at all
    // (its own copy differs), which is exactly what an edited class looks like.
    assertEquals(
      listOf(f),
      thinDeviceHeldClassFiles(listOf(f), offer, mapOf("com/app/Screen" to offer[f]!!.second), emptySet()).kept,
    )
    // ...and the belt-and-braces half: even if the app did name it, a file whose own digest is not the
    // one that earned the answer must survive. Two push dirs can hold one internal name with
    // different bytes, the offer map is last-wins, and the app answers about one digest, so thinning
    // on the name alone would drop the copy it does not have.
    val stale = writeClass(tmp.newFolder("mirror"), "com/app/Screen", classBytes("com/app/Screen", variant = 1))
    val bothOffer = heldQueryDigestsOf(listOf(f, stale), emptyMap())
    assertNotEquals(bothOffer[f]!!.second, bothOffer[stale]!!.second)
    val thinning = thinDeviceHeldClassFiles(
      candidates = listOf(f, stale),
      digestByFile = bothOffer,
      // last-wins, exactly as the payload map is built
      offered = mapOf("com/app/Screen" to bothOffer[stale]!!.second),
      held = setOf("com/app/Screen"),
    )
    assertEquals("only the copy whose digest earned the answer may be dropped", listOf(f), thinning.kept)
    assertEquals(setOf(stale.absolutePath), thinning.thinnedPaths)
  }

  @Test
  fun `the undo still ships - baseline bytes offered to an app running the edit are kept`() {
    // The host-side statement of the revert case. The app is running the edited bytes, so it does
    // not name this class when offered the baseline ones, and the push carries them.
    val root = tmp.newFolder("gather")
    val baseline = classBytes("com/app/ColorKt")
    val f = writeClass(root, "com/app/ColorKt", baseline)
    val offer = heldQueryDigestsOf(listOf(f), emptyMap())
    val heldByAnAppRunningTheEdit = emptySet<String>()
    val thinning = thinDeviceHeldClassFiles(listOf(f), offer, mapOf("com/app/ColorKt" to offer[f]!!.second), heldByAnAppRunningTheEdit)
    assertEquals(listOf(f), thinning.kept)
    assertTrue(thinning.heldInternalNames.isEmpty())
  }

  @Test
  fun `an empty answer keeps every candidate - the degradation the whole design rests on`() {
    val root = tmp.newFolder("gather")
    val files = (1..5).map { writeClass(root, "com/app/C$it", classBytes("com/app/C$it")) }
    val thinning = thinDeviceHeldClassFiles(files, heldQueryDigestsOf(files, emptyMap()), emptyMap(), emptySet())
    assertEquals(files, thinning.kept)
    assertEquals(emptySet<String>(), thinning.thinnedPaths)
    assertEquals(emptySet<String>(), thinDeviceHeldClassFiles(emptyList(), emptyMap(), emptyMap(), setOf("a/B")).thinnedPaths)
    // The skip-nothing outcome must carry the candidates: an all-empty value would empty the gather
    // and turn every ordinary reload into `no-classes` over a real edit.
    val keptAll = HeldThinning.keepingAll(files)
    assertEquals(files, keptAll.kept)
    assertEquals(emptySet<String>(), keptAll.thinnedPaths)
    assertEquals(emptySet<String>(), keptAll.heldInternalNames)
  }

  // ── the query payload ───────────────────────────────────────────────────────────────────────

  @Test
  fun `the query frame is the shape the device decoder parses`() {
    val out = ByteArrayOutputStream()
    writeHeldClassQueryFrame(out, linkedMapOf("com/app/A" to "aa".repeat(32), "com/app/B\$1" to "bb".repeat(32)))
    val frame = out.toByteArray()
    assertEquals(FRAME_TYPE_HELD_CLASS_QUERY, frame[0])
    val declared = ((frame[1].toInt() and 0xFF) shl 24) or ((frame[2].toInt() and 0xFF) shl 16) or
      ((frame[3].toInt() and 0xFF) shl 8) or (frame[4].toInt() and 0xFF)
    // A size prefix that disagrees with the body desynchronises the device's frame loop instead of
    // failing loudly, the failure `writeReloadRequestFrame`'s KDoc warns about.
    assertEquals(frame.size - 5, declared)
    assertEquals(
      """{"digests":{"com/app/A":"${"aa".repeat(32)}","com/app/B${'$'}1":"${"bb".repeat(32)}"}}""",
      String(frame, 5, frame.size - 5, Charsets.UTF_8),
    )
  }

  @Test
  fun `a name that would need escaping is escaped, not appended raw`() {
    // JVM internal names need no escaping today. A payload this module writes by hand and another
    // module parses with kotlinx must not depend on that staying true: one stray quote would
    // desynchronise the frame loop rather than fail.
    val out = ByteArrayOutputStream()
    writeHeldClassQueryFrame(out, mapOf("com/app/We\"ird" to "aa".repeat(32)))
    val body = out.toByteArray().let { String(it, 5, it.size - 5, Charsets.UTF_8) }
    assertTrue("the quote must be escaped: $body", body.contains("""com/app/We\"ird"""))
  }

  // ── the probe, over a real socket ───────────────────────────────────────────────────────────

  /** Runs [respond] for one accepted connection; hands back exactly what the probe sent. */
  private fun withServer(respond: (java.net.Socket, ByteArray) -> Unit, body: (Int) -> Unit): ByteArray? {
    val received = ArrayBlockingQueue<ByteArray>(1)
    ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
      server.soTimeout = 10_000
      val t = Thread {
        runCatching {
          server.accept().use { client ->
            val input = DataInputStream(client.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            val payload = ByteArray(size).also { if (size > 0) input.readFully(it) }
            received.offer(byteArrayOf(type) + payload)
            respond(client, payload)
          }
        }
      }
      t.isDaemon = true
      t.start()
      body(server.localPort)
      t.join(10_000)
    }
    return received.poll(1, TimeUnit.SECONDS)
  }

  private fun replyFrame(type: Byte, json: String): ByteArray {
    val payload = json.toByteArray(Charsets.UTF_8)
    return byteArrayOf(
      type,
      (payload.size ushr 24).toByte(),
      (payload.size ushr 16).toByte(),
      (payload.size ushr 8).toByte(),
      payload.size.toByte(),
    ) + payload
  }

  @Test
  fun `a held-class reply is read back with its session and its skip list`() {
    var answer: HeldClassAnswer? = null
    val request = withServer(
      respond = { client, _ ->
        client.getOutputStream().apply {
          write(replyFrame(FRAME_TYPE_HELD_CLASS_REPLY, """{"sessionId":"sess-7","held":["com/app/A","com/app/B${'$'}1"]}"""))
          flush()
        }
      },
      body = { port -> answer = probeHeldClasses("127.0.0.1", port, 5_000, mapOf("com/app/A" to "aa".repeat(32))) },
    )
    assertEquals("sess-7", answer?.sessionId)
    assertEquals(setOf("com/app/A", "com/app/B\$1"), answer?.held)
    // The request really is a 0x21 frame carrying the offer: the byte the device branches on.
    assertEquals(FRAME_TYPE_HELD_CLASS_QUERY, request!![0])
    assertTrue(String(request, 1, request.size - 1, Charsets.UTF_8).contains("\"digests\""))
  }

  @Test
  fun `a runtime older than this frame answers Failed on 0x12 and is read as no answer`() {
    // The server's `else` branch replies with an INTERPRETER_RELOAD_RESPONSE and closes. Reading
    // that as anything but "no answer" would thin a push on a runtime that never looked at it.
    var answer: HeldClassAnswer? = HeldClassAnswer("unset", setOf("x"))
    withServer(
      respond = { client, _ ->
        client.getOutputStream().apply {
          write(replyFrame(0x12, """{"type":"failed","message":"unknown frame type 0x21 - protocol version mismatch?"}"""))
          flush()
        }
      },
      body = { port -> answer = probeHeldClasses("127.0.0.1", port, 5_000, mapOf("com/app/A" to "aa".repeat(32))) },
    )
    assertNull(answer)
  }

  @Test
  fun `every other failure shape is also read as no answer`() {
    // Closed without a byte.
    assertNull(
      probeHeldClassesAgainst(mapOf("com/app/A" to "aa".repeat(32))) { client, _ -> client.close() },
    )
    // A reply whose declared size is past the cap: reading it would be an unbounded allocation.
    assertNull(
      probeHeldClassesAgainst(mapOf("com/app/A" to "aa".repeat(32))) { client, _ ->
        client.getOutputStream().apply {
          write(byteArrayOf(FRAME_TYPE_HELD_CLASS_REPLY, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
          flush()
        }
      },
    )
    // A truncated body: the header promises more than arrives, so `readFully` throws, and the
    // probe must swallow it, never fail the build.
    assertNull(
      probeHeldClassesAgainst(mapOf("com/app/A" to "aa".repeat(32))) { client, _ ->
        client.getOutputStream().apply {
          write(byteArrayOf(FRAME_TYPE_HELD_CLASS_REPLY, 0, 0, 0, 64))
          write("{\"held\":[".toByteArray(Charsets.UTF_8))
          flush()
        }
      },
    )
    // An empty offer is not worth a connect at all.
    assertNull(probeHeldClasses("127.0.0.1", 1, 100, emptyMap()))
  }

  private fun probeHeldClassesAgainst(
    digests: Map<String, String>,
    respond: (java.net.Socket, ByteArray) -> Unit,
  ): HeldClassAnswer? {
    var answer: HeldClassAnswer? = HeldClassAnswer("unset", setOf("x"))
    withServer(respond = respond, body = { port -> answer = probeHeldClasses("127.0.0.1", port, 2_000, digests) })
    return answer
  }

  // ── the accounting the user reads ───────────────────────────────────────────────────────────

  @Test
  fun `what the app says it holds is counted as already live, not as a fourth mystery number`() {
    val accounting = pushAccountingOf(
      staleCrossModulePaths = listOf("/x/Stale.class"),
      appOwn = AppOwnFilterResult(setOf("/x/OwnA.class", "/x/OwnB.class"), emptyMap()),
      refusal = RefusalThinning(emptyList(), setOf("/x/R.class")),
      deviceHeld = HeldThinning(emptyList(), setOf("/x/HeldA.class", "/x/HeldB.class", "/x/HeldC.class"), emptySet()),
    )
    // 1 (stale cross-module) + 2 (app-own) + 3 (app-held): the same claim ("the app holds these
    // bytes"), reached by a different proof, so it belongs in the same bucket. The refusal count is the
    // opposite claim and stays separate: folding them would trade one false report for the other colour.
    assertEquals(6, accounting.alreadyLive)
    assertEquals(1, accounting.alreadyRefused)
    assertEquals(7, accounting.accountedFor)
    val line = HotReloadMarkers.noClassesAlreadyDelivered(accounting)
    assertTrue("must state the already-held count: $line", line.contains("all 6 class(es)"))
    assertTrue("must state the refused count separately: $line", line.contains("1 class(es) are unchanged"))
  }

  @Test
  fun `omitting the app-held term leaves the arithmetic exactly as it was`() {
    // Callers that pass three arguments get an inert default, or numbers would silently change on
    // paths that never ask the app anything.
    val before = pushAccountingOf(
      staleCrossModulePaths = listOf("/x/Stale.class"),
      appOwn = AppOwnFilterResult(setOf("/x/Own.class"), emptyMap()),
      refusal = RefusalThinning(emptyList(), setOf("/x/R.class")),
    )
    assertEquals(2, before.alreadyLive)
    assertEquals(1, before.alreadyRefused)
  }

  @Test
  fun `the delivering line reports the skipped classes as already live`() {
    // `reloadedCount` keeps its meaning (classes this push carried and the device registered) and is
    // small on purpose. The count that explains why lives on the `delivering` line, at `quiet`, where
    // the IDE and the user both see it.
    val ledger = buildDeliveryLedger(
      delivered = listOf(ClassOrigin("com/app/ScreenKt", "IntroDialog.kt")),
      withheld = emptyList(),
      accounting = PushAccounting(alreadyLive = 3954, alreadyRefused = 0),
    )
    val line = HotReloadMarkers.delivering(ledger)
    assertTrue("names what is actually being sent: $line", line.contains("1 class(es)"))
    assertTrue("…and what is not, and why: $line", line.contains("3954 class(es) already live in this app, not re-sent"))
  }

  // ── the guard on the guard ──────────────────────────────────────────────────────────────────

  @Test
  fun `the push really wires the answer into both the thinning and the delivery record`() {
    // Everything above tests pure functions, and all of it stays green if `push()` stops calling
    // them or throws the result away. Same technique as `InterpreterReloadResponseWireCompatTest`'s
    // source-policy test.
    val src = taskSource()
    assertTrue(
      "push() must run the held-class thinning over what the refusal filter kept",
      Regex("""thinDeviceHeldClassFiles\(\s*refusalThinning\.kept""").containsMatchIn(src),
    )
    assertTrue(
      "the thinned result must become the gather",
      src.contains("val allClassFilesThinned = deviceHeld.kept"),
    )
    assertTrue(
      "the count must reach the accounting the user reads",
      Regex("""pushAccountingOf\([^)]*deviceHeld\)""").containsMatchIn(src),
    )
    assertTrue(
      "what the app proved it holds must be promoted as DELIVERED, or every later save re-offers it",
      src.contains("interpClasses.keys + deviceHeld.heldInternalNames"),
    )
    assertTrue(
      "the answer must be discarded when it describes a different app process",
      src.contains("answer.sessionId != deviceSessionId"),
    )
  }

  private fun taskSource(): String {
    var dir: File? = File(System.getProperty("user.dir"))
    while (dir != null) {
      val f = File(
        dir,
        "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt",
      )
      if (f.isFile) return f.readText()
      val here = File(
        dir,
        "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt",
      )
      if (here.isFile) return here.readText()
      dir = dir.parentFile
    }
    throw AssertionError("could not locate HotReloadTask.kt from ${System.getProperty("user.dir")}")
  }
}
