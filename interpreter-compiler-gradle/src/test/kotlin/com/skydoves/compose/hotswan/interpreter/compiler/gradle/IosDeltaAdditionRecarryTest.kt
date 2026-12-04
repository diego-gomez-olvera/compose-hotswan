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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An edit to a declaration a delta added must ride a delta.
 *
 * After S0 → S1 lands as a delta, edits to the added `NewBadge` must not be refused as "this delta would
 * change nothing". The session overlay vouches for the unchanged caller `SessionCard`, whose installed body still
 * binds the old carried copy, so a gate that skipped it would leave the delta's change set empty. These tests
 * replay that save through the real overlay, gate, candidate and route.
 */
class IosDeltaAdditionRecarryTest {

  private val image = "0xac74290@libinterpreter-runtime-ios:interpreter-runtime-compose-cache.dylib"
  private val stamp = 1_000L

  private val sessionCard = "com.example.app.screens.SessionCard(com.example.app.SessionCardView)"
  private val oldBadge = "com.example.app.screens.OldBadge()"
  private val oldTint = "com.example.app.screens.OldTint"
  private val newBadge = "com.example.app.screens.NewBadge()"
  private val newTint = "com.example.app.screens.NewTint"
  private val carriedAbsent = setOf("com.example.app.screens.NewBadge", "com.example.app.screens.NewTint")

  private fun decl(key: String, fp: String) = ReloadableDecl(key, fp, covered = key.endsWith(")"), sigFp = "sig:$key")

  /** The last FULL delivered S0: `SessionCard` calls the old badge. */
  private val fullBaseline = listOf(decl(sessionCard, "card-s0"), decl(oldBadge, "old-24"), decl(oldTint, "red"))

  /** What the first delta (S0 -> S1) recorded: the caller it installed, and the two additions it carried. */
  private val recordAfterFirstDelta = IosSessionInstalls(
    imageId = image,
    containerStamp = stamp,
    revertedCount = 0,
    fingerprints = mapOf(sessionCard to "card-s1"),
    carriedAdditions = mapOf(newBadge to "new-36", newTint to "green"),
  )

  /** The save under test: only the added badge's body moved (36 dp -> 40 dp); `SessionCard`'s source is S1's. */
  private val a5Save = listOf(decl(sessionCard, "card-s1"), decl(newBadge, "new-40"), decl(newTint, "green"))

  private fun live(record: IosSessionInstalls, current: List<ReloadableDecl>, recarry: Boolean) = iosSessionLiveDecls(
    record = record,
    current = current.associate { it.key to it.fp },
    liveImageId = image,
    liveContainerStamp = stamp,
    health = { IosReloadHealth(containedCount = 0, revertedCount = 0, imageId = image) },
    recarryChangedAdditions = recarry,
  )

  /** The whole host-side decision for [save], through the real deciders. Returns (route, was a delta built). */
  private fun route(save: List<ReloadableDecl>, recarry: Boolean): Pair<IosDeltaRoute, Boolean> {
    val eligible = setOf(sessionCard, newBadge, oldBadge)
    val sessionLive = live(recordAfterFirstDelta, save, recarry)
    val gate = fastReloadGate(
      current = save,
      baseline = fullBaseline.associate { it.key to it.fp },
      adapterEligible = eligible,
      baselineSignatures = fullBaseline.associate { it.key to "sig:${it.key}" },
      sessionLive = sessionLive,
    )
    assertFalse("the set change keeps the instant gate closed either way", gate.allowed)
    val candidate = iosDeltaCandidateFor(
      gate = gate,
      adapterEligible = eligible,
      fingerprints = save.associate { it.key to it.fp },
      alreadyLive = sessionLive,
    )
    var built = false
    val route = iosDeltaRouteFor(
      candidate = candidate,
      carried = listOf(sessionCard),
      delta = File("recarry-delta.dylib"),
      containerPresent = true,
      warmRestartedImage = null,
      build = {
        built = true
        null
      },
      carriedAbsent = carriedAbsent,
    )
    return route to built
  }

  @Test
  fun `the knob defaults ON, and false is its OFF arm`() {
    // The recarry is on by default; `false` is the A/B arm that turns it off.
    val prior = System.getProperty("hotswan.test.iosDeltaAdditionRecarry")
    try {
      System.clearProperty("hotswan.test.iosDeltaAdditionRecarry")
      assertTrue(iosDeltaAdditionRecarryEnabled())
      System.setProperty("hotswan.test.iosDeltaAdditionRecarry", "false")
      assertFalse(iosDeltaAdditionRecarryEnabled())
    } finally {
      if (prior == null) {
        System.clearProperty("hotswan.test.iosDeltaAdditionRecarry")
      } else {
        System.setProperty("hotswan.test.iosDeltaAdditionRecarry", prior)
      }
    }
  }

  @Test
  fun `the Ship names exactly the additions it carried, with their source fingerprints`() {
    val candidate = IosDeltaCandidate(
      modified = listOf(sessionCard),
      added = listOf(newBadge, newTint, "com.example.app.screens.NotCarried()"),
      removed = listOf(oldBadge, oldTint),
      adapterEligible = setOf(sessionCard),
      fingerprints = mapOf(sessionCard to "card-s1", newBadge to "new-36", newTint to "green"),
    )
    assertEquals(
      mapOf(newBadge to "new-36", newTint to "green"),
      iosCarriedAdditionFingerprints(candidate, carriedAbsent),
    )
    assertEquals(emptyMap<String, String>(), iosCarriedAdditionFingerprints(null, carriedAbsent))
  }

  @Test
  fun `a moved addition means the overlay vouches for nothing, and the OFF arm still vouches for the caller`() {
    assertEquals(emptySet<String>(), live(recordAfterFirstDelta, a5Save, recarry = true))
    assertEquals(setOf(sessionCard), live(recordAfterFirstDelta, a5Save, recarry = false))
  }

  @Test
  fun `an addition that vanished from the source also withdraws the overlay`() {
    val without = listOf(decl(sessionCard, "card-s1"), decl(newTint, "green"))
    assertEquals(emptySet<String>(), live(recordAfterFirstDelta, without, recarry = true))
  }

  @Test
  fun `control - when no addition moved, the overlay still vouches for the caller`() {
    val unchanged = listOf(decl(sessionCard, "card-s1"), decl(newBadge, "new-36"), decl(newTint, "green"))
    assertEquals(setOf(sessionCard), live(recordAfterFirstDelta, unchanged, recarry = true))
  }

  @Test
  fun `an edit to a carried addition is re-carried and built rather than refused as changing nothing`() {
    val (fixed, builtFixed) = route(a5Save, recarry = true)
    assertTrue("with the recarry on, the route asks for the delta to be built: $fixed", builtFixed)

    val (before, builtBefore) = route(a5Save, recarry = false)
    assertFalse("the OFF arm reproduces the refusal", builtBefore)
    assertTrue(
      "…with the refusal's own sentence: $before",
      (before as IosDeltaRoute.Fallback).reason.startsWith("this delta would change nothing"),
    )
  }

  @Test
  fun `a continuing record accumulates additions across ships, like its fingerprints`() {
    resetHotReloadDaemonStateForTesting()
    try {
      val docs = "/tmp/recarry-docs"
      keepIosInstalledBlocks(docs, image, setOf(sessionCard), session = recordAfterFirstDelta)
      val second = IosSessionInstalls(image, stamp, 0, mapOf(sessionCard to "card-s2"), mapOf(newBadge to "new-40"))
      keepIosInstalledBlocks(docs, image, setOf(sessionCard), session = second)
      val merged = readIosSessionInstalls(docs)!!
      assertEquals(mapOf(newBadge to "new-40", newTint to "green"), merged.carriedAdditions)
      assertEquals(mapOf(sessionCard to "card-s2"), merged.fingerprints)
    } finally {
      resetHotReloadDaemonStateForTesting()
    }
  }
}
