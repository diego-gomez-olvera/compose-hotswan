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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * After a structural reload lands, the IDE has the app drop the literal patches it sent for the saved files. An instant
 * reload carries a file's changed declarations only; a declaration the save left on its installed body reads any patch
 * still in the overlay, so a literal the save put back would keep the patched value while the reload reported success.
 * The frame is the uninstall `0x23` with no block keys and the keys as its literal trailer, which the KN runtime
 * decodes and answers.
 */
class IosLiteralDropTest {

  @Test fun `the frame is the uninstall frame with no blocks and the keys as its trailer, pinned by golden bytes`() {
    // The same vector `IosUninstallWireTest` pins for the Gradle task's encoder with no image and no blocks.
    assertArrayEquals(
      byteArrayOf(
        0x23, 0, 0, 0, 21, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 1, 0, 0, 0, 7, 0x46, 0x2E, 0x6B, 0x74, 0x3A, 0x31, 0x32,
      ),
      encodeIosLiteralDropRequest(listOf("F.kt:12")),
    )
    assertArrayEquals("no keys, no trailer", byteArrayOf(0x23, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0), encodeIosLiteralDropRequest(emptyList()))
  }

  @Test fun `the reply names what was dropped, a refusal, or nothing readable`() {
    val base = """{"ok":true,"imageId":"0xa@B","uninstalled":[],"discarded":[],"live":[]"""
    assertEquals(IosLiteralDrop.Done(2), parseIosLiteralDropReply("$base,\"literalsDropped\":2}"))
    assertEquals("an app that cannot drop says nothing about literals", IosLiteralDrop.Done(null), parseIosLiteralDropReply("$base}"))
    assertEquals(
      IosLiteralDrop.Refused("wrong image"),
      parseIosLiteralDropReply("""{"ok":false,"reason":"wrong image"}"""),
    )
    assertTrue(parseIosLiteralDropReply("not json") is IosLiteralDrop.NoAnswer)
  }

  @Test(timeout = 10_000)
  fun `the drop goes out as those bytes and reads the app's answer`() {
    val keys = listOf("ScheduleScreen.kt:14146", "ScheduleScreen.kt:14300")
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
      var received: ByteArray? = null
      val app = thread {
        server.accept().use { socket ->
          val input = DataInputStream(socket.getInputStream())
          val type = input.readByte()
          val size = input.readInt()
          val payload = ByteArray(size).also { input.readFully(it) }
          received = byteArrayOf(type) + java.nio.ByteBuffer.allocate(4).putInt(size).array() + payload
          val json = """{"ok":true,"imageId":"i","uninstalled":[],"discarded":[],"live":[],"literalsDropped":1}""".toByteArray()
          socket.getOutputStream().apply {
            write(byteArrayOf(0x24) + java.nio.ByteBuffer.allocate(4).putInt(json.size).array() + json)
            flush()
          }
        }
      }
      assertEquals(IosLiteralDrop.Done(1), sendIosLiteralDrop(server.localPort, keys))
      app.join(5_000)
      assertArrayEquals(encodeIosLiteralDropRequest(keys), received)
    }
  }

  @Test(timeout = 10_000)
  fun `an older app's other frame, and silence, are no answer`() {
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
      val app = thread {
        server.accept().use { socket ->
          val input = DataInputStream(socket.getInputStream())
          input.readByte()
          input.readFully(ByteArray(input.readInt()))
          socket.getOutputStream().apply { write(byteArrayOf(0x1C, 0, 0, 0, 0)); flush() }
        }
      }
      val older = sendIosLiteralDrop(server.localPort, listOf("F.kt:1"))
      app.join(5_000)
      assertTrue("got $older", older is IosLiteralDrop.NoAnswer && older.why.contains("0x1c"))
    }
    val silent = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    assertTrue(sendIosLiteralDrop(silent, listOf("F.kt:1")) is IosLiteralDrop.NoAnswer)
  }

  @Test fun `each outcome's line says what the screen now shows`() {
    assertTrue(iosLiteralDropLine("ABCDEF1234", 2, IosLiteralDrop.Done(1)).contains("1 literal patch(es) this IDE had sent dropped on ABCDEF12"))
    assertTrue(iosLiteralDropLine("ABCDEF1234", 2, IosLiteralDrop.Done(0)).contains("no literal patch"))
    assertTrue(iosLiteralDropLine("ABCDEF1234", 2, IosLiteralDrop.Done(null)).contains("cannot drop"))
    assertTrue(iosLiteralDropLine("ABCDEF1234", 2, IosLiteralDrop.Refused("wrong image")).contains("refused"))
    assertTrue(iosLiteralDropLine("ABCDEF1234", 2, IosLiteralDrop.NoAnswer("no reload connection")).contains("were not dropped"))
  }

  @Test fun `the switch reads its property`() {
    assertTrue(iosLiteralPatchDropEnabled())
    System.setProperty("hotswan.iosLiteralPatchDrop", "false")
    try {
      assertFalse(iosLiteralPatchDropEnabled())
    } finally {
      System.clearProperty("hotswan.iosLiteralPatchDrop")
    }
  }
}
