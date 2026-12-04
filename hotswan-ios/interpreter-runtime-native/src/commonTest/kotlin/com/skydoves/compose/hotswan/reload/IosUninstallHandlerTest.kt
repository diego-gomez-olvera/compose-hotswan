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
package com.skydoves.compose.hotswan.reload

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The uninstall frame pair, 0x23 / 0x24. A positive reply lets the host skip a full reload, so every way the
 * device could be the wrong one to ask (another image, a superseded one, no uninstall wired, a throw) must
 * answer `ok:false` and touch nothing.
 */
class IosUninstallHandlerTest {

  @BeforeTest
  fun setUp() = HotSwanImageIdentity.resetForTest()

  @AfterTest
  fun tearDown() = HotSwanImageIdentity.resetForTest()

  private val inline: (() -> Unit) -> Unit = { it() }

  private class Recorder(private val live: List<Int> = listOf(7)) {
    val asked = ArrayList<List<Int>>()
    val uninstaller: IosUninstaller = { keys ->
      asked += keys.toList()
      IosUninstallResult(uninstalled = keys.toList(), discarded = keys.take(1), live = live)
    }
  }

  private fun payload(reply: ByteArray): String {
    assertEquals(IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_RESPONSE, reply[0])
    return reply.decodeToString(5, reply.size)
  }

  @Test
  fun theFrameIdsAreTheLockstepLiterals() {
    // Hand-mirrored from `:protocol` Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST/_RESPONSE; the JVM side pins
    // the same two literals.
    assertEquals(0x23.toByte(), IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_REQUEST)
    assertEquals(0x24.toByte(), IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_RESPONSE)
    assertTrue(IosUninstallHandler.FRAME_TYPE_IOS_UNINSTALL_REQUEST in OpStreamReloadHandler.servedFrameTypes)
  }

  @Test
  fun theRequestBytesAreTheGoldenVector() {
    // The host's JVM encoder is pinned to these same bytes (`IosUninstallWireTest` in :interpreter-compiler-gradle).
    val frame = IosUninstallHandler.encodeRequest("0xa@B", intArrayOf(1, -2))
    assertContentEquals(
      byteArrayOf(
        0x23, 0, 0, 0, 19, // type, payload size
        0, 5, 0x30, 0x78, 0x61, 0x40, 0x42, // image "0xa@B"
        0, 0, 0, 2, // two keys
        0, 0, 0, 1, -1, -1, -1, -2,
      ),
      frame,
    )
    val decoded = assertNotNull(IosUninstallHandler.decode(frame))
    assertEquals("0xa@B", decoded.expectedImageId)
    assertContentEquals(intArrayOf(1, -2), decoded.keys)
  }

  @Test
  fun aBlankExpectationAndAnEmptyKeyListAreLegal() {
    val decoded = assertNotNull(IosUninstallHandler.decode(IosUninstallHandler.encodeRequest(null, IntArray(0))))
    assertNull(decoded.expectedImageId)
    assertEquals(0, decoded.keys.size)
  }

  @Test
  fun aMalformedFrameIsRefusedAndTouchesNothing() {
    val good = IosUninstallHandler.encodeRequest(null, intArrayOf(1, 2))
    val recorder = Recorder()
    for (bad in listOf(good.copyOf(good.size - 1), good.copyOf(good.size + 4), byteArrayOf(0x23, 0, 0))) {
      val reply = payload(IosUninstallHandler.handleFrame(bad, recorder.uninstaller, inline))
      assertContains(reply, "\"ok\":false")
    }
    assertEquals(emptyList(), recorder.asked, "a malformed request must never reach the registry")
  }

  @Test
  fun noUninstallWiredIsARefusalNotAnEmptySuccess() {
    val reply = payload(IosUninstallHandler.handleFrame(IosUninstallHandler.encodeRequest(null, intArrayOf(1)), null, inline))
    assertContains(reply, "\"ok\":false")
    assertContains(reply, "no uninstall wired")
  }

  @Test
  fun anotherImageAndASupersededOneRefuseAndTouchNothing() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    val recorder = Recorder()
    val wrong = payload(
      IosUninstallHandler.handleFrame(IosUninstallHandler.encodeRequest("0xbbb@Other.dylib", intArrayOf(1)), recorder.uninstaller, inline),
    )
    assertContains(wrong, "\"ok\":false")
    assertContains(wrong, "wrong image")

    HotSwanImageIdentity.installOwnerProbe { "0xccc@hotswanreload3" }
    val superseded = payload(
      IosUninstallHandler.handleFrame(IosUninstallHandler.encodeRequest(null, intArrayOf(1)), recorder.uninstaller, inline),
    )
    assertContains(superseded, "\"ok\":false")
    assertContains(superseded, "superseded image")
    assertEquals(emptyList(), recorder.asked, "neither refusal may reach the registry")
  }

  @Test
  fun theOkReplyNamesWhatWentAndEverythingThatIsLeft() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xaaa@Base.dylib" }
    var hopped = false
    val recorder = Recorder(live = listOf(7, 9))
    val reply = payload(
      IosUninstallHandler.handleFrame(
        IosUninstallHandler.encodeRequest("0xaaa@Base.dylib", intArrayOf(3, 4)),
        recorder.uninstaller,
        runOnComposeThread = { block ->
          hopped = true
          block()
        },
      ),
    )
    assertTrue(hopped, "the registry is touched only on the compose-thread hop")
    assertEquals(listOf(listOf(3, 4)), recorder.asked)
    assertEquals(
      "{\"ok\":true,\"imageId\":\"0xaaa@Base.dylib\",\"uninstalled\":[3,4],\"discarded\":[3],\"live\":[7,9]}",
      reply,
    )
  }

  @Test
  fun aThrowOnTheComposeThreadIsARefusal() {
    val reply = payload(
      IosUninstallHandler.handleFrame(IosUninstallHandler.encodeRequest(null, intArrayOf(1)), { error("boom") }, inline),
    )
    assertContains(reply, "\"ok\":false")
    assertContains(reply, "must not assume anything was removed")
  }

  @Test
  fun literalKeysRideAnOptionalTrailerPinnedToTheHostsBytes() {
    // The host's JVM encoder is pinned to these same bytes (`IosUninstallWireTest` in :interpreter-compiler-gradle).
    val frame = IosUninstallHandler.encodeRequest("0xa@B", intArrayOf(1), listOf("F.kt:12"))
    assertContentEquals(
      byteArrayOf(
        0x23, 0, 0, 0, 30, // type, payload size
        0, 5, 0x30, 0x78, 0x61, 0x40, 0x42, // image "0xa@B"
        0, 0, 0, 1, 0, 0, 0, 1, // one funKey
        0, 0, 0, 1, 0, 0, 0, 7, 0x46, 0x2E, 0x6B, 0x74, 0x3A, 0x31, 0x32, // one literal key, "F.kt:12"
      ),
      frame,
    )
    assertEquals(listOf("F.kt:12"), assertNotNull(IosUninstallHandler.decode(frame)).literalKeys)
    assertEquals(emptyList(), assertNotNull(IosUninstallHandler.decode(IosUninstallHandler.encodeRequest(null, intArrayOf(1)))).literalKeys)
    // A trailer that does not parse exactly to its end is a malformed frame, whatever the header says.
    val overlong = frame.copyOf().also { it[27] = 8 } // the key claims 8 bytes; 7 follow
    val miscounted = frame.copyOf().also { it[23] = 2 } // two keys claimed; one follows
    assertNull(IosUninstallHandler.decode(overlong))
    assertNull(IosUninstallHandler.decode(miscounted))
    // …and a well-framed empty trailer is not one either: the host sends a trailer only with keys.
    val bare = IosUninstallHandler.encodeRequest(null, intArrayOf(1))
    val emptyTrailer = (bare + byteArrayOf(0, 0, 0, 0)).also { it[4] = (it[4] + 4).toByte() }
    assertNull(IosUninstallHandler.decode(emptyTrailer))
  }

  @Test
  fun theDropRunsOnTheUninstallsHopAndTheReplySaysHowManyWent() {
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    HotSwanImageIdentity.installOwnerProbe { "0xaaa@Base.dylib" }
    val recorder = Recorder(live = emptyList())
    val dropped = ArrayList<List<String>>()
    val frame = IosUninstallHandler.encodeRequest("0xaaa@Base.dylib", intArrayOf(3), listOf("A.kt:1", "A.kt:9"))
    val reply = payload(
      IosUninstallHandler.handleFrame(frame, recorder.uninstaller, inline) { keys ->
        dropped += keys
        1
      },
    )
    assertEquals(listOf(listOf(3)), recorder.asked)
    assertEquals(listOf(listOf("A.kt:1", "A.kt:9")), dropped)
    assertContains(reply, "\"literalsDropped\":1")
    // An app that wired no drop says nothing about one, so the host keeps its full reload.
    val silent = payload(IosUninstallHandler.handleFrame(frame, recorder.uninstaller, inline))
    assertTrue("literalsDropped" !in silent, silent)
  }
}
