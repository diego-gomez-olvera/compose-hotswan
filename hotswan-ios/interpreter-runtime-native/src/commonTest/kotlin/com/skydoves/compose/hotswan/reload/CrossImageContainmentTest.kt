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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Containments recorded by another image of the process must reach the `0x1D` answer.
 *
 * The warm-restart entry-throw containment is caught by `HotSwanReloadContainer` in the base image, but after
 * the first successful warm restart the port file (and therefore every health poll) belongs to a later image,
 * whose ledger is a different object entirely. Recorded only locally, `/api/reload-health` would answer
 * `containedCount:0` for something that happened, in exactly the situation the record exists for.
 *
 * Every assertion below fails without [IosReloadHealthRecorder.installCrossImageContainmentReader]: the
 * snapshot would have no way to see another image's record.
 */
class CrossImageContainmentTest {

  @BeforeTest
  fun setUp() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    IosReloadHealthRecorder.resetForTest()
    HotSwanImageIdentity.resetForTest()
  }

  @Test
  fun aContainmentFromAnotherImageIsCountedAndNamed() {
    IosReloadHealthRecorder.installCrossImageContainmentReader {
      CrossImageContainments(count = 1L, lastKey = "WarmRestartEntryThrew", lastAtUnixMs = 5_000L)
    }
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(1L, snapshot.containedCount, "this image recorded nothing; the process did")
    assertEquals("WarmRestartEntryThrew", snapshot.lastContainedKey)
    assertEquals(5_000L, snapshot.lastContainedAtUnixMs)
  }

  @Test
  fun localAndCrossImageCountsAddUpAndTheNewerEventNamesThePair() {
    IosReloadHealthRecorder.recordContainment(key = "IllegalStateException", atUnixMs = 9_000L)
    IosReloadHealthRecorder.installCrossImageContainmentReader {
      CrossImageContainments(count = 2L, lastKey = "WarmRestartEntryThrew", lastAtUnixMs = 5_000L)
    }
    val older = IosReloadHealthRecorder.snapshot()
    assertEquals(3L, older.containedCount, "the two ledgers are disjoint, so they add")
    assertEquals("IllegalStateException", older.lastContainedKey, "the LOCAL event is the more recent one")
    assertEquals(9_000L, older.lastContainedAtUnixMs)

    IosReloadHealthRecorder.installCrossImageContainmentReader {
      CrossImageContainments(count = 2L, lastKey = "WarmRestartEntryThrew", lastAtUnixMs = 12_000L)
    }
    val newer = IosReloadHealthRecorder.snapshot()
    assertEquals("WarmRestartEntryThrew", newer.lastContainedKey, "now the CROSS-IMAGE event is newer")
    assertEquals(12_000L, newer.lastContainedAtUnixMs)
  }

  @Test
  fun aThrowingOrEmptyReaderCannotDisturbAHealthPoll() {
    IosReloadHealthRecorder.recordContainment(key = "Boom", atUnixMs = 3L)
    IosReloadHealthRecorder.installCrossImageContainmentReader { error("unreadable environment") }
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(1L, snapshot.containedCount)
    assertEquals("Boom", snapshot.lastContainedKey)
    IosReloadHealthRecorder.installCrossImageContainmentReader { null }
    assertEquals(1L, IosReloadHealthRecorder.snapshot().containedCount)
  }

  @Test
  fun aFoldedInContainmentReachesTheHealthJson() {
    IosReloadHealthRecorder.installCrossImageContainmentReader {
      CrossImageContainments(count = 1L, lastKey = "WarmRestartEntryThrew", lastAtUnixMs = 5_000L)
    }
    val json = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertTrue("\"containedCount\":1" in json, "payload: $json")
    assertTrue("\"lastContainedKey\":\"WarmRestartEntryThrew\"" in json, "payload: $json")
  }

  @Test
  fun theHealthJsonNamesTheAnsweringImageOnlyWhenOneWasInstalled() {
    // Omit-until-real, exactly like the revert trio: a process with no installed identity (every unit
    // test) keeps the byte-identical clean payload the shipped host parsers were pinned against.
    assertEquals(
      "{\"containedCount\":0,\"reloadGeneration\":0}",
      IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot()),
    )
    HotSwanImageIdentity.install("0xaaa@Base.dylib")
    val named = IosReloadHealthHandler.buildHealthJson(IosReloadHealthRecorder.snapshot())
    assertTrue("\"imageId\":\"0xaaa@Base.dylib\"" in named, "payload: $named")
  }

  @Test
  fun resettingTheRecorderAlsoDropsTheReader() {
    IosReloadHealthRecorder.installCrossImageContainmentReader {
      CrossImageContainments(count = 4L, lastKey = "k", lastAtUnixMs = 1L)
    }
    IosReloadHealthRecorder.resetForTest()
    val snapshot = IosReloadHealthRecorder.snapshot()
    assertEquals(0L, snapshot.containedCount, "a leaked reader would poison every later test")
    assertNull(snapshot.lastContainedKey)
  }
}
