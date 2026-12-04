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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * **The pusher streams the reload frame instead of materialising it.**
 *
 * Materialising a large push (a `String` out of `buildReloadRequestJson`, its `toByteArray`, and the
 * `buildFrame` copy) keeps several copies of it live alongside the Base64 map they came from. A Gradle
 * daemon usually has the heap for that, but it is the same memory problem the device side avoids, and
 * it gets the same answer: [HotReloadTask.writeReloadRequestFrame] writes the frame to the socket one
 * fragment at a time.
 *
 * Streaming a length-prefixed frame moves a risk though: the size is now computed rather than measured,
 * and a size that disagrees with the bytes desynchronises the device's frame loop silently. So every
 * test here compares the streamed frame against the one built from `buildReloadRequestJson`.
 */
class StreamedPushFrameTest {

  private val classes = linkedMapOf(
    "com/app/MainKt" to "AAECAwQ=",
    "com/app/Main\$Inner" to "BQYHCAk=",
  )

  private fun streamedFrame(interpClasses: Map<String, String>, keys: List<Int> = listOf(1, -2)): ByteArray =
    ByteArrayOutputStream().also { out ->
      HotReloadTask.writeReloadRequestFrame(
        out = out,
        payloadSize = HotReloadTask.reloadRequestPayloadSize("b-1", "2.3.21", interpClasses, keys),
        buildId = "b-1",
        compilerPluginVersion = "2.3.21",
        interpClasses = interpClasses,
        changedGroupKeys = keys,
      )
    }.toByteArray()

  private fun referenceJson(interpClasses: Map<String, String>, keys: List<Int> = listOf(1, -2)): ByteArray =
    HotReloadTask.buildReloadRequestJson("b-1", "2.3.21", interpClasses, keys).toByteArray(Charsets.UTF_8)

  @Test
  fun `the streamed frame is byte-identical to the frame the copying path built`() {
    val json = referenceJson(classes)
    val expected = ByteArray(5 + json.size).also {
      it[0] = HotReloadTask.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST
      it[1] = (json.size ushr 24).toByte()
      it[2] = (json.size ushr 16).toByte()
      it[3] = (json.size ushr 8).toByte()
      it[4] = json.size.toByte()
      json.copyInto(it, 5)
    }
    assertArrayEquals(expected, streamedFrame(classes))
  }

  @Test
  fun `the wire JSON is spelled exactly as the device parses it`() {
    // The identity test above compares two consumers of one emitter, so it is blind to the emitter
    // itself being wrong: a dropped separator changes both sides equally and stays green. This
    // states the grammar independently: it is the sentence the device's JSON parser receives.
    assertEquals(
      """{"buildId":"b-1","compilerPluginVersion":"2.3.21",""" +
        """"interpClasses":{"com/app/MainKt":"AAECAwQ=","com/app/Main${'$'}Inner":"BQYHCAk="},""" +
        """"removedClasses":[],"changedGroupKeys":[1,-2],"routedToArt":[]}""",
      String(streamedFrame(classes).copyOfRange(5, streamedFrame(classes).size), Charsets.UTF_8),
    )
  }

  @Test
  fun `the declared size is the payload's real UTF-8 length, not its character count`() {
    // A Kotlin file may be named in any script, so a JVM internal name is not necessarily ASCII.
    // `length` would under-declare this frame and leave three bytes of it parsed as the next frame's
    // header: a silent desync, which is strictly worse than running out of memory.
    val unicode = linkedMapOf("com/app/한글Kt" to "AAECAwQ=")
    val json = referenceJson(unicode)
    assertEquals(json.size.toLong(), HotReloadTask.reloadRequestPayloadSize("b-1", "2.3.21", unicode, listOf(1, -2)))
    assertArrayEquals(json, streamedFrame(unicode).copyOfRange(5, streamedFrame(unicode).size))
  }

  @Test
  fun `an empty class map still produces the frame the old path produced`() {
    assertArrayEquals(referenceJson(emptyMap()), streamedFrame(emptyMap()).copyOfRange(5, streamedFrame(emptyMap()).size))
  }

  @Test
  fun `a buildId needing JSON escapes is escaped exactly once, in both paths`() {
    val out = ByteArrayOutputStream()
    val id = "b\"1\\2\n3"
    HotReloadTask.writeReloadRequestFrame(
      out = out,
      payloadSize = HotReloadTask.reloadRequestPayloadSize(id, "v", classes, emptyList()),
      buildId = id,
      compilerPluginVersion = "v",
      interpClasses = classes,
      changedGroupKeys = emptyList(),
    )
    val expected = HotReloadTask.buildReloadRequestJson(id, "v", classes, emptyList()).toByteArray(Charsets.UTF_8)
    assertArrayEquals(expected, out.toByteArray().copyOfRange(5, out.size()))
  }

  @Test
  fun `the push size is reported in the unit the device reports its heap ceiling in`() {
    // The number the `hotReload → …` line carries, for a large real push, to the tenth.
    assertEquals("47.2 MB", HotReloadTask.formatPushSize(49_481_936L))
    assertEquals("0.0 MB", HotReloadTask.formatPushSize(0L))
  }
}
