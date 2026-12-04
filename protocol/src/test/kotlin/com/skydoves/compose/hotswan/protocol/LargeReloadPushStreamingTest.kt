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
package com.skydoves.compose.hotswan.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream

/**
 * A large reload push must decode without materializing the frame.
 *
 * A session's first push can be the whole module (tens of MB of JSON), because the host's delivered-class
 * filters only apply after a confirmed push. Decoding it from a buffered frame materializes it four times
 * over: the `ByteArray` off the socket, its `String`, the `Map<String, String>` of Base64 the JSON parse
 * produces, and the decoded `Map<String, ByteArray>`. On an app already using much of its Java heap, that
 * throws `OutOfMemoryError`.
 * [Protocol.readInterpreterReloadRequest] avoids three of those copies by decoding the JSON straight off
 * the socket and turning each class's Base64 into bytes as its map entry is read.
 *
 * [`a push too big to materialise still decodes`][pushTooBigToMaterialiseStillDecodes] runs both paths in
 * a child JVM whose heap is deliberately smaller than two copies of the frame. The buffering path is still
 * production code ([Protocol.decodeInterpreterReloadRequestFromPayload]), so that test is its own mutation
 * check: it fails as soon as the streaming path starts buffering the frame, and it is only green because
 * the two paths genuinely differ.
 */
class LargeReloadPushStreamingTest {

  private companion object {
    /**
     * The child JVM's heap ceiling. Chosen against [PROBE_PAYLOAD_APPROX_BYTES] so the verdict is
     * arithmetic, not luck: two copies of the frame (104 MB) cannot fit, the decoded classes
     * (~39 MB) comfortably can.
     */
    const val PROBE_HEAP = "-Xmx96m"

    /** ~52 MB: the size of a whole-module first push on a large app, rounded up for margin. */
    const val PROBE_PAYLOAD_APPROX_BYTES = 52L * 1024 * 1024
  }

  // ── correctness: the streaming decode is the same decode ────────────────────────────────────

  @Test
  fun `the streamed decode agrees with the payload decode, field for field`() {
    val request = Messages.InterpreterReloadRequest(
      buildId = "build-1",
      compilerPluginVersion = "1.9.0",
      interpClasses = mapOf(
        "com/app/AKt" to base64Of(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())),
        "com/app/B\$Inner" to base64Of(ByteArray(300) { (it * 7).toByte() }),
      ),
      removedClasses = setOf("com/app/Gone"),
      changedGroupKeys = listOf(11, -22, 333),
      routedToArt = setOf("com/app/Art"),
    )
    val payload = payloadOf(request)

    val viaPayload = Protocol.decodeInterpreterReloadRequestFromPayload(payload)
    val viaStream = Protocol.readInterpreterReloadRequest(ByteArrayInputStream(payload), payload.size)

    assertEquals(viaPayload.buildId, viaStream.buildId)
    assertEquals(viaPayload.compilerPluginVersion, viaStream.compilerPluginVersion)
    assertEquals(viaPayload.removedClasses, viaStream.removedClasses)
    assertEquals(viaPayload.changedGroupKeys, viaStream.changedGroupKeys)
    assertEquals(viaPayload.routedToArt, viaStream.routedToArt)
    assertEquals(viaPayload.interpClasses.keys, viaStream.interpClasses.keys)
    for ((name, base64) in viaPayload.interpClasses) {
      assertArrayEquals(
        "class $name",
        java.util.Base64.getDecoder().decode(base64),
        viaStream.interpClasses[name],
      )
    }
  }

  @Test
  fun `the hand-rolled host JSON decodes exactly like the serialized one`() {
    // `HotReloadTask.buildReloadRequestJson` does not go through kotlinx: it appends the object by
    // hand, in its own field order. The device must read both encoders identically or the pusher
    // and the app disagree about what was sent.
    val classBytes = ByteArray(64) { it.toByte() }
    val hostJson = """
      {"buildId":"b-9","compilerPluginVersion":"2.3.21","interpClasses":{"com/app/Kt":"${base64Of(classBytes)}"},
      "removedClasses":[],"changedGroupKeys":[7,8],"routedToArt":[]}
    """.trimIndent().replace("\n", "").toByteArray(Charsets.UTF_8)

    val decoded = Protocol.readInterpreterReloadRequest(ByteArrayInputStream(hostJson), hostJson.size)

    assertEquals("b-9", decoded.buildId)
    assertEquals("2.3.21", decoded.compilerPluginVersion)
    assertEquals(listOf(7, 8), decoded.changedGroupKeys)
    assertArrayEquals(classBytes, decoded.interpClasses["com/app/Kt"])
  }

  @Test
  fun `an unknown field from a newer pusher is skipped, not fatal`() {
    val json = """{"buildId":"b","compilerPluginVersion":"c","somethingNewer":{"a":[1,2]},"interpClasses":{}}"""
      .toByteArray(Charsets.UTF_8)
    val decoded = Protocol.readInterpreterReloadRequest(ByteArrayInputStream(json), json.size)
    assertEquals("b", decoded.buildId)
    assertTrue(decoded.interpClasses.isEmpty())
  }

  // ── framing: the decoder may not eat the next frame ─────────────────────────────────────────

  @Test
  fun `the decode consumes its payload exactly, leaving the next frame intact`() {
    val first = payloadOf(
      Messages.InterpreterReloadRequest(
        buildId = "one",
        compilerPluginVersion = "v",
        interpClasses = mapOf("com/A" to base64Of(ByteArray(128) { 1 })),
      ),
    )
    val second = Protocol.encodeHeartbeat(Messages.Heartbeat(timestamp = 42L))

    val wire = ByteArrayInputStream(first + second)
    val decoded = Protocol.readInterpreterReloadRequest(wire, first.size)
    assertEquals("one", decoded.buildId)

    // The heartbeat frame behind it must still parse, i.e. the JSON decoder did not read ahead
    // past the length prefix it was given.
    val input = DataInputStream(wire)
    assertEquals(Protocol.FRAME_TYPE_HEARTBEAT, input.readByte())
    val size = input.readInt()
    assertEquals(second.size - 5, size)
  }

  @Test
  fun `a malformed payload throws but still consumes the whole frame`() {
    // Deliberately far larger than the JSON reader's own buffer: it gives up on byte 2 having read
    // only the first chunk, so a quarter-megabyte of this frame is still on the wire when the
    // exception is thrown. Whoever handles that failure must find the next frame at the next byte,
    // otherwise one bad push desynchronizes every later frame on the same connection.
    val junk = ByteArray(256 * 1024) { 'x'.code.toByte() }.also { it[0] = '{'.code.toByte() }
    val wire = ByteArrayInputStream(junk + byteArrayOf(0x5A))
    var threw = false
    try {
      Protocol.readInterpreterReloadRequest(wire, junk.size)
    } catch (_: Exception) {
      threw = true
    }
    assertTrue("a malformed payload must be reported", threw)
    assertEquals("the frame must still have been consumed in full", 0x5A, wire.read())
    assertEquals(-1, wire.read())
  }

  @Test
  fun `a payload with junk after a valid request is still consumed to its last byte`() {
    val valid = """{"buildId":"b","compilerPluginVersion":"c","interpClasses":{}}"""
      .toByteArray(Charsets.UTF_8)
    val body = valid + ByteArray(128 * 1024) { 'z'.code.toByte() }
    val wire = ByteArrayInputStream(body + byteArrayOf(0x7F))
    runCatching { Protocol.readInterpreterReloadRequest(wire, body.size) }
    assertEquals(0x7F, wire.read())
    assertEquals(-1, wire.read())
  }

  // ── peak memory ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun `a push too big to materialise still decodes`() {
    val cp = probeClasspath()
    val streaming = runProbe(cp, LargePushProbe.MODE_STREAM)
    val materialising = runProbe(cp, LargePushProbe.MODE_MATERIALISE)

    assertEquals(
      "the streaming decode must survive a push that does not fit twice in the heap.\n" +
        "child output:\n${streaming.second}",
      0,
      streaming.first,
    )
    assertTrue(
      "the streaming decode must report every class it read.\nchild output:\n${streaming.second}",
      streaming.second.contains("STREAM_OK classes=${LargePushProbe.CLASS_COUNT}"),
    )

    // The mutation check, and the reason the assertion above means anything: the buffering path is
    // still compiled into `:protocol`, and it runs out of memory on the very same frame.
    assertTrue(
      "the payload-materialising path was expected to run out of memory on a " +
        "${PROBE_PAYLOAD_APPROX_BYTES / (1024 * 1024)} MB frame under $PROBE_HEAP — if this now passes, " +
        "the probe no longer reproduces the defect and the test above proves nothing.\n" +
        "child output:\n${materialising.second}",
      materialising.second.contains("MATERIALISE_OOM"),
    )
  }

  // ── helpers ─────────────────────────────────────────────────────────────────────────────────

  private fun base64Of(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

  /** The frame body only: `encodeInterpreterReloadRequest` minus its 5-byte header. */
  private fun payloadOf(request: Messages.InterpreterReloadRequest): ByteArray =
    Protocol.encodeInterpreterReloadRequest(request).copyOfRange(5, Protocol.encodeInterpreterReloadRequest(request).size)

  /** Returns `exitCode to (stdout + stderr)`. */
  private fun runProbe(classpath: String, mode: String): Pair<Int, String> {
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(java, PROBE_HEAP, "-cp", classpath, LargePushProbe::class.java.name, mode)
      .redirectErrorStream(true)
      .start()
    val output = process.inputStream.bufferedReader().readText()
    return process.waitFor() to output
  }

  /**
   * Enough of this JVM's classpath for the child to run the probe: the module under test, the test
   * classes, and the two libraries the decode needs. Derived from where the classes were actually
   * loaded from, because a Gradle test worker's `java.class.path` is its own bootstrap jar.
   */
  private fun probeClasspath(): String = listOf(
    Protocol::class.java,
    LargePushProbe::class.java,
    kotlinx.serialization.json.Json::class.java,
    kotlinx.serialization.KSerializer::class.java,
    Unit::class.java,
  ).map { klass ->
    val location = klass.protectionDomain?.codeSource?.location
      ?: error("cannot locate ${klass.name} on this classpath — the probe cannot be forked")
    File(location.toURI()).absolutePath
  }.distinct().joinToString(File.pathSeparator)
}

/**
 * Runs one decode of a ~52 MB reload frame inside a heap that cannot hold two copies of it, and
 * prints a single verdict line. Forked by [LargeReloadPushStreamingTest]; a `main` rather than a
 * test because the whole point is the `-Xmx` it runs under.
 *
 * The frame is generated, never held: [SyntheticPushStream] emits the JSON byte by byte from a
 * counter, so the parent needs no fixture file and the child's only large allocation is whatever
 * the decode under test chooses to make.
 */
object LargePushProbe {

  const val MODE_STREAM = "stream"
  const val MODE_MATERIALISE = "materialise"

  /** 5 200 classes × 7 500 bytes ≈ 39 MB of class bytes ≈ 52 MB of Base64: a large app's whole-module push. */
  const val CLASS_COUNT = 5_200
  const val CLASS_BYTES = 7_500

  @JvmStatic
  fun main(args: Array<String>) {
    val mode = args.firstOrNull() ?: MODE_STREAM
    try {
      when (mode) {
        MODE_STREAM -> {
          val stream = SyntheticPushStream()
          val request = Protocol.readInterpreterReloadRequest(stream, stream.payloadSize)
          check(request.buildId == "probe-build") { "buildId=${request.buildId}" }
          val bytes = request.interpClasses.values.sumOf { it.size.toLong() }
          println("STREAM_OK classes=${request.interpClasses.size} bytes=$bytes")
        }
        MODE_MATERIALISE -> {
          // The buffering path: pull the whole frame into a ByteArray, then hand it to the payload
          // decoder, which turns it into a String before it parses anything.
          val stream = SyntheticPushStream()
          val payload = ByteArray(stream.payloadSize)
          var read = 0
          while (read < payload.size) {
            val n = stream.read(payload, read, payload.size - read)
            if (n < 0) break
            read += n
          }
          val request = Protocol.decodeInterpreterReloadRequestFromPayload(payload)
          println("MATERIALISE_OK classes=${request.interpClasses.size}")
        }
        else -> error("unknown mode $mode")
      }
    } catch (_: OutOfMemoryError) {
      // Printed, not rethrown: the parent asserts on the verdict line, and a stack trace of an OOM
      // is noise. Uppercase per mode so neither verdict can be mistaken for the other.
      println(if (mode == MODE_MATERIALISE) "MATERIALISE_OOM" else "STREAM_OOM")
    }
  }

  /**
   * The reload frame's body, generated on demand: a fixed prologue, [CLASS_COUNT] `"name":"base64"`
   * entries sharing one pre-computed Base64 value, then the trailing fields. Holds one class's
   * Base64 (10 000 chars) and nothing else.
   */
  private class SyntheticPushStream : InputStream() {
    private val classBase64 =
      java.util.Base64.getEncoder().encodeToString(ByteArray(CLASS_BYTES) { (it % 251).toByte() })
    private val head = """{"buildId":"probe-build","compilerPluginVersion":"probe","interpClasses":{"""
    private val tail = """},"removedClasses":[],"changedGroupKeys":[],"routedToArt":[]}"""

    private fun entry(i: Int): String = (if (i == 0) "" else ",") + "\"com/probe/C$i\":\"$classBase64\""

    /** Exact byte length of the generated JSON (every character is ASCII). */
    val payloadSize: Int =
      head.length + (0 until CLASS_COUNT).sumOf { entry(it).length } + tail.length

    private var chunk: String = head
    private var chunkIndex = 0
    private var nextEntry = 0
    private var done = false

    private fun advance(): Boolean {
      if (chunkIndex < chunk.length) return true
      when {
        nextEntry < CLASS_COUNT -> chunk = entry(nextEntry++)
        !done -> {
          chunk = tail
          done = true
        }
        else -> return false
      }
      chunkIndex = 0
      return chunk.isNotEmpty() || advance()
    }

    override fun read(): Int = if (!advance()) -1 else chunk[chunkIndex++].code

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len <= 0) return 0
      if (!advance()) return -1
      val n = minOf(len, chunk.length - chunkIndex)
      for (i in 0 until n) b[off + i] = chunk[chunkIndex + i].code.toByte()
      chunkIndex += n
      return n
    }
  }
}
