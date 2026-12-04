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

import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * **The uninstall: its wire, its verdict, and what it retires from the host's records.** A positive reply
 * lets a revert skip the full reload, so every half of "the app now runs this source" is pinned here: the
 * request bytes both sides agree on, a reply that is not a proof, and a registry that still names a key.
 */
class IosUninstallWireTest {

  @get:Rule val tmp = TemporaryFolder()

  @Before fun cold() = resetHotReloadDaemonStateForTesting()

  @After fun clean() {
    resetHotReloadDaemonStateForTesting()
    System.clearProperty("hotswan.test.iosUninstall")
  }

  private val home = "demo.Home()"
  private val detail = "demo.Detail()"
  private val other = "other.Module()"
  private fun nameOf(key: Int): String? = listOf(home, detail).firstOrNull { declKeyToFunKey(it) == key }

  @Test fun `the frame ids are the lockstep literals`() {
    assertEquals(0x23.toByte(), Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST)
    assertEquals(0x24.toByte(), Protocol.FRAME_TYPE_IOS_UNINSTALL_RESPONSE)
  }

  @Test fun `the request bytes are the golden vector the device's decoder is pinned to`() {
    // The same vector as `IosUninstallHandlerTest.theRequestBytesAreTheGoldenVector` in hotswan-ios.
    assertArrayEquals(
      byteArrayOf(0x23, 0, 0, 0, 19, 0, 5, 0x30, 0x78, 0x61, 0x40, 0x42, 0, 0, 0, 2, 0, 0, 0, 1, -1, -1, -1, -2),
      encodeIosUninstallRequest("0xa@B", intArrayOf(1, -2)),
    )
  }

  @Test fun `only a well-formed positive reply is a Done`() {
    val done = parseIosUninstallReply("""{"ok":true,"imageId":"0xa@B","uninstalled":[3],"discarded":[],"live":[9]}""")
    assertEquals(IosUninstallOutcome.Done("0xa@B", listOf(3), emptyList(), listOf(9)), done)
    assertEquals(
      IosUninstallOutcome.Refused("superseded image: nothing was touched"),
      parseIosUninstallReply("""{"ok":false,"reason":"superseded image: nothing was touched"}"""),
    )
    for (notAProof in listOf(
      """{"ok":true,"uninstalled":[3],"discarded":[]}""", // no live registry: nothing can be verified
      """{"ok":true,"live":[]}""", // no list of what went
      """{"uninstalled":[],"live":[]}""", // no verdict
      """{"ok":true,"uninstalled":["x"],"live":[]}""",
      "not json",
    )) {
      assertTrue(notAProof, parseIosUninstallReply(notAProof) is IosUninstallOutcome.NoAnswer)
    }
  }

  @Test fun `a reply settles the revert only when no requested and no unaccounted nameable key is still live`() {
    val requested = setOf(declKeyToFunKey(home))
    fun reason(live: List<Int>, accounted: Set<String> = emptySet()) = iosUninstallUnsettledReason(
      IosUninstallOutcome.Done(null, emptyList(), emptyList(), live),
      requested,
      ::nameOf,
    ) { it in accounted }
    assertNull("an empty registry settles it", reason(emptyList()))
    assertNull("another module's key is not this task's revert", reason(listOf(declKeyToFunKey(other))))
    assertNull("a key proven live at this source is accounted for", reason(listOf(declKeyToFunKey(detail)), setOf(detail)))
    assertNotNull("a requested key still live", reason(listOf(declKeyToFunKey(home))))
    assertNotNull("an unaccounted key this task can name", reason(listOf(declKeyToFunKey(detail))))
  }

  @Test fun `the settle asks a second time for keys only the complete registry named`() {
    val asked = ArrayList<List<Int>>()
    val settled = iosSettleRevertByUninstall(
      port = 1,
      expectedImageId = "0xa@B",
      unaccounted = listOf(home),
      nameOfFunKey = ::nameOf,
      accounted = { false },
      uninstall = { _, _, keys, _ ->
        asked += keys.toList()
        if (keys.contains(declKeyToFunKey(home))) {
          // The stats list was truncated, so `detail` was never named; the registry names it now.
          IosUninstallOutcome.Done(null, listOf(declKeyToFunKey(home)), emptyList(), listOf(declKeyToFunKey(detail)))
        } else {
          IosUninstallOutcome.Done(null, listOf(declKeyToFunKey(detail)), listOf(declKeyToFunKey(detail)), emptyList())
        }
      },
      note = {},
    )
    assertNotNull(settled)
    assertEquals(listOf(listOf(declKeyToFunKey(home)), listOf(declKeyToFunKey(detail))), asked)
    assertEquals(setOf(home, detail), settled!!.retired)
    assertEquals(listOf(home, detail), settled.uninstalled)
    assertEquals(listOf(detail), settled.discarded)
  }

  @Test fun `a refusal, silence, and a key that will not leave all keep the full reload`() {
    val notes = ArrayList<String>()
    fun settle(outcome: IosUninstallOutcome) = iosSettleRevertByUninstall(1, null, listOf(home), ::nameOf, { false }, { _, _, _, _ -> outcome }) { notes += it }
    assertNull(settle(IosUninstallOutcome.Refused("wrong image")))
    assertNull(settle(IosUninstallOutcome.NoAnswer("the app answered frame type 0x1c")))
    assertNull(settle(IosUninstallOutcome.Done(null, emptyList(), emptyList(), listOf(declKeyToFunKey(home)))))
    assertEquals("each one says why the revert takes the full reload", 3, notes.count { "full reload" in it })
  }

  @Test fun `the OFF arm never asks`() {
    System.setProperty("hotswan.test.iosUninstall", "false")
    var called = false
    val settled = iosSettleRevertByUninstall(1, null, listOf(home), ::nameOf, { false }, { _, _, _, _ ->
      called = true
      IosUninstallOutcome.Done(null, emptyList(), emptyList(), emptyList())
    }) {}
    assertNull(settled)
    assertTrue("the kill switch must not even reach the wire", !called)
  }

  @Test fun `a settled uninstall retires exactly its keys, from both halves of the record`() {
    val docs = "/tmp/uninstall-docs"
    val session = IosSessionInstalls("0xa@B", 1L, 0L, mapOf(home to "fp-home", detail to "fp-detail"))
    keepIosInstalledBlocks(docs, "0xa@B", setOf(home, detail), session = session)
    forgetIosUninstalledBlocks(docs, setOf(home))
    assertEquals(setOf(detail), readIosInstalledBlocks(docs, "0xa@B"))
    assertEquals(
      "left in the session half, `home` would later read as live at a body the device no longer runs",
      mapOf(detail to "fp-detail"),
      readIosSessionInstalls(docs)!!.fingerprints,
    )
  }

  @Test fun `literal keys ride an optional trailer, and a frame without them is the golden vector byte for byte`() {
    // The same vector `IosUninstallHandlerTest.literalKeysRideAnOptionalTrailerPinnedToTheHostsBytes` pins in hotswan-ios.
    assertArrayEquals(
      byteArrayOf(
        0x23, 0, 0, 0, 30, 0, 5, 0x30, 0x78, 0x61, 0x40, 0x42, 0, 0, 0, 1, 0, 0, 0, 1,
        0, 0, 0, 1, 0, 0, 0, 7, 0x46, 0x2E, 0x6B, 0x74, 0x3A, 0x31, 0x32,
      ),
      encodeIosUninstallRequest("0xa@B", intArrayOf(1), listOf("F.kt:12")),
    )
    assertArrayEquals(
      encodeIosUninstallRequest("0xa@B", intArrayOf(1, -2)),
      encodeIosUninstallRequest("0xa@B", intArrayOf(1, -2), emptyList()),
    )
  }

  @Test fun `a drop of literals alone is the frame with no image and no blocks, the vector the IDE pins`() {
    // `IosLiteralDropTest` (the IDE plugin) writes this frame itself after a structural reload; the two must agree.
    assertArrayEquals(
      byteArrayOf(
        0x23, 0, 0, 0, 21, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 1, 0, 0, 0, 7, 0x46, 0x2E, 0x6B, 0x74, 0x3A, 0x31, 0x32,
      ),
      encodeIosUninstallRequest(null, IntArray(0), listOf("F.kt:12")),
    )
  }

  @Test fun `a settle that asked for a drop refuses a reply that did not drop`() {
    val base = """{"ok":true,"imageId":"0xa@B","uninstalled":[3],"discarded":[],"live":[]"""
    assertEquals(2, (parseIosUninstallReply("$base,\"literalsDropped\":2}") as IosUninstallOutcome.Done).literalsDropped)
    assertNull((parseIosUninstallReply("$base}") as IosUninstallOutcome.Done).literalsDropped)
    val notes = ArrayList<String>()
    val asked = ArrayList<List<String>>()
    fun settle(dropped: Int?) = iosSettleRevertByUninstall(
      1,
      null,
      listOf(home),
      ::nameOf,
      { false },
      { _, _, _, literals ->
        asked += literals
        IosUninstallOutcome.Done(null, listOf(declKeyToFunKey(home)), emptyList(), emptyList(), dropped)
      },
      literalKeys = listOf("Home.kt:40"),
    ) { notes += it }
    assertNotNull("a device that dropped them settles the revert", settle(dropped = 1))
    assertEquals(listOf("Home.kt:40"), asked.last())
    assertNull("put back without dropping keeps the full reload", settle(dropped = null))
    assertTrue(notes.last(), notes.last().contains("could not drop the literal patches"))
  }

  @Test fun `a file's literal keys come from the manifest that names it, and no other`() {
    val dir = tmp.newFolder("literal-keys")
    fun manifest(name: String, source: String, vararg keys: String) = File(dir, name).writeText(
      "# HotSwan v2 literal key manifest\nversion: 1\nsource: $source\nsourceHash: x\ncount: ${keys.size}\n" +
        keys.joinToString("") { "$it\n" },
    )
    manifest("Home.kt-1.keys", "/src/Home.kt", "Home.kt:40", "Home.kt:52")
    manifest("Other.kt-2.keys", "/src/Other.kt", "Other.kt:7")
    assertEquals(listOf("Home.kt:40", "Home.kt:52"), iosLiteralKeysOfSources(listOf(dir), listOf("/src/Home.kt")))
    assertEquals(emptyList<String>(), iosLiteralKeysOfSources(listOf(dir, File(dir, "absent")), listOf("/src/None.kt")))
  }
}
