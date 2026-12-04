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
 * Pins the IDE-side iOS LITERAL_PATCH (`0x0F`) frame encoder [encodeIosLiteralFrame] to the exact big-endian
 * wire grammar the KN `LiteralPatchReloadCodec.decodeRequest` reads: `[0x0F][size:4][string buildId][string
 * pluginVersion][count:4]{[string key][string type][string value]}*`, no leading total-length int. A mirror
 * decoder here re-reads the frame and asserts the header + every `{key,type,value}` entry.
 */
class EncodeIosLiteralFrameTest {

  private fun readString(din: DataInputStream): String {
    val len = din.readInt()
    val b = ByteArray(len); din.readFully(b); return String(b, Charsets.UTF_8)
  }

  @Test
  fun encodesFrameHeaderAndEntries() {
    val patches = linkedMapOf(
      "ScheduleScreen.kt:8231" to "0xE58755B1",
      "ScheduleScreen.kt:4102" to "24",
    )
    val types = mapOf(
      "ScheduleScreen.kt:8231" to "long",
      "ScheduleScreen.kt:4102" to "int",
    )
    val frame = encodeIosLiteralFrame(patches, types)

    val din = DataInputStream(ByteArrayInputStream(frame))
    assertEquals("type byte must be 0x0F", 0x0F, din.readByte().toInt())
    val size = din.readInt()
    assertEquals("declared size must equal the remaining bytes", frame.size - 5, size)
    assertEquals("literal-patch", readString(din)) // buildId
    assertEquals("", readString(din)) // pluginVersion
    assertEquals(2, din.readInt()) // count
    // entry 1
    assertEquals("ScheduleScreen.kt:8231", readString(din))
    assertEquals("long", readString(din))
    assertEquals("0xE58755B1", readString(din))
    // entry 2
    assertEquals("ScheduleScreen.kt:4102", readString(din))
    assertEquals("int", readString(din))
    assertEquals("24", readString(din))
    assertEquals("frame fully consumed", 0, din.available())
  }

  @Test
  fun missingTypeDefaultsToString() {
    val frame = encodeIosLiteralFrame(linkedMapOf("k" to "v"), emptyMap())
    val din = DataInputStream(ByteArrayInputStream(frame))
    din.readByte(); din.readInt(); readString(din); readString(din) // type, size, buildId, pluginVersion
    assertEquals(1, din.readInt())
    assertEquals("k", readString(din))
    assertEquals("string", readString(din)) // defaulted
    assertEquals("v", readString(din))
  }

  @Test
  fun emptyPatchesEncodeZeroCount() {
    val frame = encodeIosLiteralFrame(emptyMap(), emptyMap())
    val din = DataInputStream(ByteArrayInputStream(frame))
    assertEquals(0x0F, din.readByte().toInt())
    din.readInt(); readString(din); readString(din)
    assertEquals(0, din.readInt())
    assertTrue(frame.isNotEmpty())
  }
}
