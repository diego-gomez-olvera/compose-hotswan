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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.UIKit.UIViewController
// UIViewController containment is an ObjC *category* -> a KN top-level extension needing an import.
import platform.UIKit.childViewControllers
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * One adjudicator per process.
 *
 * Every container creation path must claim [hotSwanClaimContainerSlot], including the Swift-facing
 * [hotSwanReloadContainerViewController] factories an app uses when it roots itself in Swift. Otherwise an
 * app with both a Swift container and the auto-container runs both: the Swift container resolves the app's
 * entry to build its baseline, the entry re-enters `hotSwanHostInReloadContainer`, finds the latch free,
 * and nests a second container inside the first. That shows up as every verdict written twice, two
 * `dlopen`s of one delivery, two Compose worlds composing, and two servers churning one port.
 *
 * Pinned here:
 *  1. the latch protocol itself: a peek must not consume what a claim does;
 *  2. `hotSwanHostInReloadContainer` declines when a container already hosts, without burning the slot and
 *     without writing a `no-container` verdict;
 *  3. the loser still renders: losing a claim is HotSwan's internal bookkeeping and must never cost the
 *     app its UI.
 */
class HotSwanContainerSlotTest {

  private val fm = NSFileManager.defaultManager
  private val ackPath = assertNotNull(hotSwanContainerAckPath())
  private val markerPath = assertNotNull(hotSwanContainerMarkerPath())

  @BeforeTest
  fun setUp() = clearFiles()

  @AfterTest
  fun tearDown() {
    clearFiles()
    // The latch is per-process and this binary is one process: leave it as this test found it, or the next
    // test's container creation inherits a decision it never made.
    hotSwanReleaseContainerSlotForTest()
  }

  private fun clearFiles() {
    fm.removeItemAtPath(ackPath, null)
    fm.removeItemAtPath("$ackPath.tmp", null)
    fm.removeItemAtPath(markerPath, null)
  }

  private fun verdictToken(): String? =
    NSString.stringWithContentsOfFile(ackPath, encoding = NSUTF8StringEncoding, error = null)
      ?.split(Regex("\\s+"))?.firstOrNull()

  // ── 1. the protocol: peek vs claim ───────────────────────────────────────────────────────────────

  @Test
  fun peekingAtTheSlotDoesNotTakeIt() {
    // Why a second primitive exists: `hotSwanHostInReloadContainer` does not build the container (the
    // factory it calls does), so it must ask "is one hosting?" without consuming the slot that factory is
    // about to claim. Answering with a claim would make the auto-container take a slot the Swift container
    // never asked for.
    val key = "HOTSWAN_TEST_CONTAINER_LATCH_PEEK"
    hotSwanReleaseContainerSlotForTest(key)
    assertFalse(hotSwanContainerSlotTaken(key), "a released slot reads as free")
    assertFalse(hotSwanContainerSlotTaken(key), "and peeking again must not have taken it")
    assertTrue(hotSwanClaimContainerSlot(key), "so the claim that follows still succeeds")
    assertTrue(hotSwanContainerSlotTaken(key), "and now the peek reports it taken")
    assertFalse(hotSwanClaimContainerSlot(key), "a second claim is refused, as before")
    hotSwanReleaseContainerSlotForTest(key)
  }

  // ── 2. every creation path claims ────────────────────────────────────────────────────────────────

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun theSwiftFacingFactoriesClaimTheSlotAndOnlyTheFirstOneAdjudicates() {
    // Each factory is the door of a real consumer, and each must claim:
    //   - `(entryFacade)`: a Swift-rooted app's one-line integration;
    //   - `(entryFacade, baseline)`: an app whose entry takes arguments;
    //   - `(entryFacade, entryFunction, base)`: what the compiler's auto-container calls.
    hotSwanReleaseContainerSlotForTest()
    val marker = UIViewController(nibName = null, bundle = null)

    val first = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") as
      HotSwanReloadContainerViewController
    assertTrue(first.hosting, "the FIRST container created in a process is the adjudicator")
    assertTrue(hotSwanContainerSlotTaken(), "…and the factory is what took the slot")

    val second = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") { marker } as
      HotSwanReloadContainerViewController
    val third = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt", "Entry") { marker } as
      HotSwanReloadContainerViewController
    assertFalse(second.hosting, "a second container must not adjudicate — one `loaded` map, one ack")
    assertFalse(third.hosting, "…and neither must the auto-container's factory")
  }

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun aSwiftRootedAppDoesNotAlsoGetTheAutoContainer() {
    // A Swift-rooted app's shape in one function: the Swift factory creates the container, that container
    // resolves the app's entry to build its baseline, and the entry (rewritten by the compiler pass) calls
    // `hotSwanHostInReloadContainer`, which must not nest a second container with a second poll timer.
    hotSwanReleaseContainerSlotForTest()
    hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt")

    val entry = UIViewController(nibName = null, bundle = null)
    val hosted = hotSwanHostInReloadContainer(entry, "Main_iosKt", "MainViewController")

    assertSame(entry, hosted, "the entry must come back UNWRAPPED — the Swift container already hosts it")
    assertNull(
      verdictToken(),
      "and declining must not write `no-container`: a container IS hosting, and that verdict would be a " +
        "host-visible false negative",
    )
  }

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun anAutoOnlyAppStillGetsAWorkingContainer() {
    // Anti-vacuity: keeping the claim out of `hotSwanHostInReloadContainer` must not leave a plugin-only
    // consumer (no Swift line at all) with a container that has declined its own slot and polls nothing.
    hotSwanReleaseContainerSlotForTest()
    val entry = UIViewController(nibName = null, bundle = null)

    val hosted = hotSwanHostInReloadContainer(entry, "NoSuchFacade_ZZZKt", "MainViewController")

    assertTrue(hosted is HotSwanReloadContainerViewController, "the entry must be wrapped")
    assertTrue(
      hosted.hosting,
      "and that container must be THE adjudicator — otherwise warm restart is silently off",
    )
  }

  // ── 3. the loser renders ─────────────────────────────────────────────────────────────────────────

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun aContainerThatLosesTheSlotStillRendersItsContent() {
    // The user-visible half of the contract. A second container is HotSwan's problem, not the user's: it
    // must host and render normally, and only decline the process-global job.
    hotSwanReleaseContainerSlotForTest()
    val marker = UIViewController(nibName = null, bundle = null)
    hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") // wins the slot

    val loser = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") { marker } as
      HotSwanReloadContainerViewController
    assertFalse(loser.hosting, "precondition: this one lost the claim")
    clearFiles()
    loser.view // force viewDidLoad

    assertTrue(
      loser.childViewControllers.contains(marker),
      "the LOSER must still host its baseline — losing a claim must never blank the app's UI",
    )
    assertFalse(
      fm.fileExistsAtPath(markerPath),
      "…while publishing no presence marker: the winner's marker is the one that means anything",
    )
    assertNull(verdictToken(), "and writing no verdict — two writers of one ack is the corrupting part")
  }

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun aLosingContainerNeitherClearsTheWinnersVerdictNorAdjudicates() {
    // The concrete corruption. `viewDidLoad` clears the verdict file beside the presence marker, so a
    // second container coming up after the first has acked would erase a real verdict, which the host reads
    // as unproven, waits out its ack timeout on, and records as an unconsumed delivery.
    hotSwanReleaseContainerSlotForTest()
    val marker = UIViewController(nibName = null, bundle = null)
    hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt")
    val loser = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") { marker } as
      HotSwanReloadContainerViewController

    assertTrue(hotSwanWriteDeliveryVerdict(HotSwanDeliveryVerdict.CONSUMED, ackPath, "0xwinner@App", 1L))
    loser.view // force viewDidLoad

    assertEquals("consumed", verdictToken(), "the winner's verdict must survive the loser's launch")

    // …and the loser's poll is inert on every route, not just the timer it was never given.
    val opened = mutableListOf<String>()
    loser.loadDelivery = { base, _ -> opened += base }
    loser.poll()
    assertEquals(emptyList(), opened, "a non-hosting container must never dlopen a delivery")
  }
}
