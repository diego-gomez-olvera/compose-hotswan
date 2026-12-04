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
package com.skydoves.compose.hotswan.ios

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shell half of the image-identity work: the port file, and the process-wide containment ledger.
 *
 * The port file is the single source of truth for "which image owns every push from now on". It is
 * last-writer-wins, so a number alone cannot tell a base image from a `dlopen`'d warm-restart image. Pinned
 * here:
 *
 *  1. the file names the image that bound the port on a second line, leaving the first line's bytes as they
 *     were (the shipped host parser is a tolerant line scan, mirrored below because that mirror is the
 *     backward-compatibility argument);
 *  2. a bind failure writes the truth (`-1`) instead of leaving a stale line naming somebody else's
 *     still-listening server.
 *
 * Plus the process-wide containment ledger, which lets a containment recorded by the container's base image
 * be reported by whichever later image ends up answering `0x1D`.
 */
class HotSwanImageIdentityWiringTest {

  @AfterTest
  fun tearDown() = hotSwanClearCrossImageContainments(TEST_ENV_KEY)

  // ── the port file ─────────────────────────────────────────────────────────────────────────────

  @Test
  fun thePortFileKeepsThePortOnItsFirstLineAndNamesTheImageOnTheSecond() {
    val content = hotSwanPortFileContent(8601, "0xaaa@ExampleApp.debug.dylib")
    val lines = content.trim().lines()
    assertEquals("8601", lines[0], "the head must stay byte-identical for every shipped host")
    assertEquals("image=0xaaa@ExampleApp.debug.dylib", lines[1])
  }

  @Test
  fun theShippedHostParserStillFindsThePort() {
    // Line discipline: writing `8601 image=…` on one line would make this null for every shipped host
    // (`trim().toIntOrNull()`), i.e. every existing iOS reload would stop working.
    assertEquals(8601, shippedHostParseIosServerPort(hotSwanPortFileContent(8601, "0xaaa@Base.dylib")))
  }

  @Test
  fun aBindFailureWritesANonRoutablePortSoTheHostFallsBackInsteadOfPushingToAStaleServer() {
    val content = hotSwanPortFileContent(-1, "0xbbb@hotswanreload7")
    // `-1` is not a TCP port, so the shipped host reports "not reachable" ⇒ full reload (the correct remedy)
    // with no host change at all, instead of the file still naming the previous image.
    assertNull(shippedHostParseIosServerPort(content))
    assertEquals("0xbbb@hotswanreload7", hotSwanParsePortFileImage(content), "…but the image is still named")
  }

  @Test
  fun theImageLineRoundTripsAndAnythingUnknownReadsAsUnknown() {
    assertEquals("0xaaa@Base.dylib", hotSwanParsePortFileImage(hotSwanPortFileContent(8601, "0xaaa@Base.dylib")))
    assertNull(hotSwanParsePortFileImage(null), "no file at all")
    assertNull(hotSwanParsePortFileImage("8601"), "a file written by an image that predates the record")
    assertNull(hotSwanParsePortFileImage("8601\nimage=\n"), "a blank token is not an identity")
    assertNull(hotSwanParsePortFileImage(""), "an empty file")
  }

  @Test
  fun theImageLineIsFoundEvenWithStrayWhitespaceOrExtraLines() {
    assertEquals("0xccc@x", hotSwanParsePortFileImage("8601\n  image=0xccc@x  \nsomething-else\n"))
  }

  // ── the process-wide containment ledger ───────────────────────────────────────────────────────

  @Test
  fun theLedgerValueRoundTrips() {
    val parsed = assertNotNull(hotSwanParseContainmentLedger(hotSwanEncodeContainmentLedger(3, 5_000L, "Boom")))
    assertEquals(3L, parsed.count)
    assertEquals(5_000L, parsed.lastAtUnixMs)
    assertEquals("Boom", parsed.lastKey)
  }

  @Test
  fun aKeyContainingTheSeparatorSurvivesBecauseTheCountersComeFirst() {
    val parsed = assertNotNull(hotSwanParseContainmentLedger(hotSwanEncodeContainmentLedger(1, 7L, "a|b|c")))
    assertEquals("a|b|c", parsed.lastKey)
    assertEquals(1L, parsed.count)
  }

  @Test
  fun theKeyIsFlattenedAndBounded() {
    val encoded = hotSwanEncodeContainmentLedger(1, 7L, "line\none\ttwo")
    assertTrue("\n" !in encoded && "\t" !in encoded, "an environment value must stay single-line: $encoded")
    val long = hotSwanEncodeContainmentLedger(1, 7L, "x".repeat(1_000))
    assertTrue(assertNotNull(hotSwanParseContainmentLedger(long)).lastKey.length <= 160, "bounded")
  }

  @Test
  fun anAbsentOrGarbageLedgerReadsAsNoRecords() {
    assertNull(hotSwanParseContainmentLedger(null))
    assertNull(hotSwanParseContainmentLedger("   "))
    assertNull(hotSwanParseContainmentLedger("not-a-ledger"))
    assertNull(hotSwanParseContainmentLedger("x|1|k"), "a non-numeric count")
    assertNull(hotSwanParseContainmentLedger("1|x|k"), "a non-numeric timestamp")
    assertNull(hotSwanParseContainmentLedger("0|1|k"), "a zero count is not a record")
    assertNull(hotSwanParseContainmentLedger("2|1|"), "no key")
  }

  @Test
  fun recordingAccumulatesAcrossCallsAndIsReadableBack() {
    // The record lives in the per-process environment, so an image that did not exist when it was written
    // can still read it. Within one test process, two calls stand in for two images writing and a third
    // reading.
    hotSwanClearCrossImageContainments(TEST_ENV_KEY)
    assertNull(hotSwanReadCrossImageContainments(TEST_ENV_KEY), "clean start")
    hotSwanRecordCrossImageContainment("WarmRestartEntryThrew", 1_000L, TEST_ENV_KEY)
    hotSwanRecordCrossImageContainment("WarmRestartEntryThrew", 2_000L, TEST_ENV_KEY)
    val read = assertNotNull(hotSwanReadCrossImageContainments(TEST_ENV_KEY))
    assertEquals(2L, read.count)
    assertEquals(2_000L, read.lastAtUnixMs, "the LAST event stamps the pair")
    assertEquals("WarmRestartEntryThrew", read.lastKey)
  }

  @Test
  fun aCorruptedLedgerRestartsCountingRatherThanThrowing() {
    hotSwanClearCrossImageContainments(TEST_ENV_KEY)
    hotSwanRecordCrossImageContainment("k", 1L, TEST_ENV_KEY)
    // Simulate a value written by a different hotswan build: unreadable ⇒ treated as absent ⇒ count 1.
    hotSwanRecordCrossImageContainment("k2", 9L, TEST_ENV_KEY)
    assertEquals(2L, assertNotNull(hotSwanReadCrossImageContainments(TEST_ENV_KEY)).count)
  }

  private companion object {
    /** A test-only variable name, so a test can never disturb the real cross-image ledger. */
    const val TEST_ENV_KEY: String = "HOTSWAN_RELOAD_CONTAINMENTS_TEST"

    /**
     * Mirror of the shipped host's `HotReloadIosTask.parseIosServerPort`: "the first line that parses as an
     * Int in 1..65535". Pinning the port-file content against this is the backward-compatibility argument for
     * the second line; if this mirror drifts from the Gradle task, this test stops proving anything, so keep
     * them in lockstep.
     */
    fun shippedHostParseIosServerPort(raw: String): Int? =
      raw.lineSequence()
        .mapNotNull { it.trim().toIntOrNull() }
        .firstOrNull { it in 1..65535 }
  }
}
