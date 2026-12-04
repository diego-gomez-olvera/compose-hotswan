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
 * **A key two declarations share must not hide an edit to either copy, nor call a new copy an edit.**
 *
 * A declaration key carries no file, so two `private` top-level declarations of one name in one package share it,
 * and one manifest lists both rows. Real apps have such keys with different fingerprints (for example a private
 * colour declared in two screens), and an anchor swap can add copies of names another file already declares.
 */
class FastGateDuplicateKeyTest {

  private val key = "com.example.app.screens.Charcoal"
  private val info = ReloadableDecl(key, fp = "info-v1", covered = false, source = "InfoScreen.kt")
  private val speaker = ReloadableDecl(key, fp = "speaker-v1", covered = false, source = "SpeakerDetailScreen.kt")

  /** A save of [current] after a FULL delivery of [delivered], through the promote's writer and the reload's reader. */
  private fun gate(
    delivered: List<ReloadableDecl>,
    current: List<ReloadableDecl>,
    eligible: Set<String> = emptySet(),
  ): FastReloadGate {
    val rows = EmittedClassFingerprint.parse(EmittedClassFingerprint.serialize(baselineShardRows(delivered)))
    val (fingerprints, signatures, _) = splitBaselineShard(rows)
    return fastReloadGate(
      current,
      fingerprints,
      adapterEligible = eligible,
      baselineSignatures = signatures,
      baselineCopies = baselineCopies(rows),
    )
  }

  @Test
  fun `an edit to either copy of a shared key is a change the gate refuses`() {
    for ((copy, edited) in listOf(
      "the first copy" to listOf(info.copy(fp = "info-v2"), speaker),
      "the second copy" to listOf(info, speaker.copy(fp = "speaker-v2")),
    )) {
      val g = gate(listOf(info, speaker), edited)
      assertFalse("an edit to $copy read as no change at all: $g", g.allowed)
      assertEquals(listOf(key), g.declaredTwice)
      assertTrue(fastGateRefusalReason(g), fastGateRefusalReason(g).contains("not a composable body"))
    }
  }

  @Test
  fun `the same pair unedited is no change`() {
    assertTrue(gate(listOf(info, speaker), listOf(info, speaker)).allowed)
  }

  @Test
  fun `a copy added or removed in another file is not a change to either`() {
    // The anchor swap's shape: its delta carries the new copy, and every copy that existed is as it was.
    assertTrue("grown", gate(listOf(speaker), listOf(info, speaker)).allowed)
    assertTrue("shrunk", gate(listOf(info, speaker), listOf(speaker)).allowed)
    // …including a new copy identical to the old one (`CloudWhite` in the swap), which a set difference would miss.
    assertTrue("grown by a twin", gate(listOf(speaker), listOf(speaker.copy(source = "Other.kt"), speaker)).allowed)
    assertFalse(
      "…while a twin that replaced an edited copy is still an edit",
      gate(listOf(info, speaker), listOf(speaker.copy(source = "InfoScreen.kt"), speaker)).allowed,
    )
  }

  @Test
  fun `a shared composable key is refused by name on both routes, though each copy is reloadable`() {
    val composable = "com.example.app.screens.InkText(kotlin.String)"
    val first = ReloadableDecl(composable, fp = "a-v1", covered = true, sigFp = "sig", source = "ScheduleScreen.kt")
    val second = ReloadableDecl(composable, fp = "b-v1", covered = true, sigFp = "sig", source = "SpeakersScreen.kt")
    val g = gate(listOf(first, second), listOf(first.copy(fp = "a-v2"), second), eligible = setOf(composable))
    assertFalse(g.allowed)
    assertEquals(listOf(composable), g.declaredTwice)
    assertEquals(emptyList<String>(), g.changedReloadable)
    assertTrue(fastGateRefusalReason(g), fastGateRefusalReason(g).contains("shares this name"))
    val route = iosDeltaRouteFor(
      candidate = iosDeltaCandidateFor(g, adapterEligible = setOf(composable)),
      carried = listOf(composable),
      delta = File("shared-key-delta.dylib"),
      containerPresent = true,
      warmRestartedImage = null,
      build = { error("a delta for a shared key must not be built") },
    )
    assertTrue("$route", route is IosDeltaRoute.Fallback && route.reason.contains("installs a body by name"))
  }

  @Test
  fun `a module without a shared key writes a plain one-row-per-key shard`() {
    val single = ReloadableDecl("p.Other", fp = "other-v1", covered = false)
    assertEquals(mapOf("p.Other" to "other-v1"), baselineShardRows(listOf(single)))
    assertEquals(
      "info-v1,speaker-v1",
      baselineShardRows(listOf(speaker, info))[BASELINE_COPIES_KEY_PREFIX + key],
    )
  }
}
