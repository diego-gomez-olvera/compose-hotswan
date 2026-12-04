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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/**
 * The LITERAL_PATCH (`0x0F`) frame layout.
 *
 * The device reads `[type:1][size:4][payload]` with no outer length prefix. An extra
 * `writeInt(frame.size)` in front makes the device take the high byte of that int as the frame type
 * (`0x00`) and the next four bytes as the length, a value inside the server's accepted range, so no
 * validation trips: the server blocks in `readFully` for the full idle timeout and closes the
 * connection without replying.
 *
 * Every client builds the frame with the one pure [buildLiteralPatchFrame], and the decisive
 * assertion below is not "the header looks right" but decoding the bytes the way
 * `HotSwanV2Server.readFrame` decodes them, the only check an outer length prefix cannot survive.
 */
class LiteralPatchFrameTest {

  /**
   * `HotSwanV2Server.readFrame`, transcribed: `[type:1][size:4][payload]`, no outer prefix. Reading
   * the real bytes through the real algorithm is what makes this test non-vacuous: a header-shape
   * assertion alone passes on a frame with 4 junk bytes glued in front.
   */
  private fun readFrameAsTheDeviceDoes(bytes: ByteArray): Pair<Byte, String> {
    val input = DataInputStream(ByteArrayInputStream(bytes))
    val type = input.readByte()
    val size = input.readInt()
    require(size in 0..(256 * 1024 * 1024)) { "payload size $size out of range" }
    val payload = ByteArray(size).also { input.readFully(it) }
    assertEquals("the frame must end exactly at the payload — no trailing bytes", 0, input.available())
    return type to String(payload, Charsets.UTF_8)
  }

  @Test
  fun `the device decodes the frame we build, with nothing in front of it`() {
    val frame = buildLiteralPatchFrame(
      patches = mapOf("Theme.kt:42" to "4278190080"),
      types = mapOf("Theme.kt:42" to "Long"),
      affectedGroupKeys = listOf(7, 9),
    )
    val (type, json) = readFrameAsTheDeviceDoes(frame)
    assertEquals("frame type must be LITERAL_PATCH", LITERAL_PATCH_FRAME_TYPE, type)
    assertEquals(
      """{"patches":{"Theme.kt:42":"4278190080"},"types":{"Theme.kt:42":"Long"},"affectedGroupKeys":[7,9]}""",
      json,
    )
    // The key property: the payload begins at offset 5, so no length prefix can have been written
    // ahead of the type byte.
    assertEquals("the payload must start at offset 5", '{'.code.toByte(), frame[5])
    assertEquals("total length = 5 + payload", 5 + json.toByteArray(Charsets.UTF_8).size, frame.size)
  }

  @Test
  fun `an outer length prefix is exactly what this test refuses`() {
    // A frame with an outer length prefix. It must not decode: the device would read type 0x00 and a
    // length taken from the wrong four bytes.
    val correct = buildLiteralPatchFrame(mapOf("k" to "1"), mapOf("k" to "Long"), emptyList())
    val misframed = byteArrayOf(
      (correct.size ushr 24).toByte(), (correct.size ushr 16).toByte(),
      (correct.size ushr 8).toByte(), correct.size.toByte(),
    ) + correct
    val (type, _) = runCatching { readFrameAsTheDeviceDoes(misframed) }.getOrElse { 0x7F.toByte() to "" }
    assertTrue(
      "a prefixed frame must not decode as LITERAL_PATCH",
      type != LITERAL_PATCH_FRAME_TYPE,
    )
  }

  @Test
  fun `the big-endian size survives a payload larger than one byte`() {
    // A misparsed length can still look plausible at small sizes; a multi-byte length is where an
    // endianness or width slip shows up.
    val big = (1..400).associate { "com/example/Theme.kt:$it" to "4278190080" }
    val frame = buildLiteralPatchFrame(big, big.mapValues { "Long" }, emptyList())
    val (type, json) = readFrameAsTheDeviceDoes(frame)
    assertEquals(LITERAL_PATCH_FRAME_TYPE, type)
    assertTrue("payload spans more than one length byte", json.toByteArray(Charsets.UTF_8).size > 0xFF)
    assertTrue(json.contains("com/example/Theme.kt:400"))
  }

  @Test
  fun `JSON metacharacters in a key cannot break the frame`() {
    val frame = buildLiteralPatchFrame(
      patches = mapOf("""a"b\c""" + "\n" to "1"),
      types = mapOf("""a"b\c""" + "\n" to "Long"),
      affectedGroupKeys = emptyList(),
    )
    val (_, json) = readFrameAsTheDeviceDoes(frame)
    assertTrue("quote escaped: $json", json.contains("""a\"b\\c\n"""))
    // Balanced ⇒ a decoder can consume it; an unescaped quote would have truncated the object.
    assertEquals(json.count { it == '{' }, json.count { it == '}' })
  }

  @Test
  fun `an empty patch set still produces a well-formed frame`() {
    val (type, json) = readFrameAsTheDeviceDoes(buildLiteralPatchFrame(emptyMap(), emptyMap(), emptyList()))
    assertEquals(LITERAL_PATCH_FRAME_TYPE, type)
    assertEquals("""{"patches":{},"types":{},"affectedGroupKeys":[]}""", json)
  }

  @Test
  fun `the wrong-app refusal reaches the IDE's failure reason verbatim`() {
    // The wrong-app refusal is a GradleException. Unless the reason resolver knows the marker, the one
    // fact that makes it actionable (which app answered) is buried in the Gradle failure body.
    val stdout = """
      hotReload: markers=1
      hotReload: wrong-app — REFUSED to deliver: 127.0.0.1:8601 is answered by `com.example.other`, which this build does not produce (it builds com.example.app.demo.debug). Nothing was sent, so no app was modified.
      FAILURE: Build failed with an exception.
    """.trimIndent()
    val reason = resolveGradleFailureReason(stdout, exit = 1)
    assertTrue("the refusal must be the reason: $reason", reason.startsWith("hotReload: wrong-app — "))
    assertTrue("names who answered", reason.contains("com.example.other"))
    // …and nothing else changes: a failure with no HotSwan marker keeps its usual reason.
    assertTrue(
      resolveGradleFailureReason("* What went wrong:\nExecution failed for task ':app:x'.", exit = 1)
        .isNotEmpty(),
    )
  }

  @Test
  fun `the version refusal is the IDE's failure reason, not the Gradle failure body around it`() {
    // As Gradle prints the task's GradleException: one `> ` line inside "What went wrong".
    val stdout = """
      hotReload: markers=1
      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':app:hotReloadDebug'.
      > hotReload: version-mismatch: REFUSED to deliver. `com.example.app` (at 127.0.0.1:8640) was built with HotSwan 2.1.0, and this build compiles with HotSwan 2.2.0. Run the app once, then save again.

      * Try:
    """.trimIndent()
    val reason = resolveGradleFailureReason(stdout, exit = 1)
    assertTrue("the refusal must be the reason: $reason", reason.startsWith("hotReload: version-mismatch: REFUSED"))
    assertTrue("with both versions and the remedy: $reason", reason.contains("HotSwan 2.1.0") && reason.contains("Run the app once"))
  }
}
