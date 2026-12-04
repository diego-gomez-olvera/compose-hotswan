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

/**
 * What the declaration gate and the delta candidate say about an anchor swap between two `ScheduleScreen.kt`
 * variants, computed by the real deciders from the real gate inputs of both, as a FULL delivery of one variant
 * followed by a save of the other presents them.
 *
 * The inputs are frozen under `src/test/resources/anchor-swap/`: `space` and `sky` are the compiler plugins'
 * sidecars for the same module with the two `ScheduleScreen.kt` variants. The baseline goes through the promote's
 * own writer and the reload's own reader, so this is the shard the reload task would read, not a model of it.
 *
 * This characterises the deciders on those inputs; it is not an oracle for the device. When what the compiler
 * emits changes, regenerate both sidecar sets from one module and re-derive these expectations; never edit them
 * to match.
 */
class AnchorSwapRoutePredictionTest {

  private class Variant(private val name: String, exclusionsFilter: (String) -> String = { it }) {
    private fun read(file: String): String =
      AnchorSwapRoutePredictionTest::class.java.classLoader
        .getResource("anchor-swap/$name/$file")
        ?.readText()
        ?: error("missing fixture anchor-swap/$name/$file")

    val decls = parseReloadableDecls(read("op-stream-manifest.json"))
    val promoted = parsePromotionSet(read(PROMOTION_SET_FILE_NAME))
    val subjects = parseAdapterSubjects(read(ADAPTER_SUBJECTS_FILE_NAME))
    val earlyReturnCallers = parseEarlyReturnCallers(exclusionsFilter(read(ADAPTER_EXCLUSIONS_FILE_NAME)))
  }

  private class Prediction(val gate: FastReloadGate, val candidate: IosDeltaCandidate) {
    val into = candidate.modified.filter { it in candidate.earlyReturnCallers }

    /** [iosDeltaRouteFor]'s crash-cell predicate, verbatim. */
    val fires4b = candidate.promotionLost.isNotEmpty() && into.isNotEmpty()
  }

  /** A save of [to] after a FULL delivery of [from], through the promote's writer and the reload's reader. */
  private fun predict(from: Variant, to: Variant): Prediction {
    val shard = EmittedClassFingerprint.serialize(baselineShardRows(from.decls, promoted = from.promoted))
    val rows = EmittedClassFingerprint.parse(shard)
    val (fingerprints, signatures, promotion) = splitBaselineShard(rows)
    val gate = fastReloadGate(
      current = to.decls,
      baseline = fingerprints,
      adapterEligible = to.subjects,
      baselineSignatures = signatures,
      baselineCopies = baselineCopies(rows),
    )
    val candidate = iosDeltaCandidateFor(
      gate = gate,
      adapterEligible = to.subjects,
      fingerprints = to.decls.associate { it.key to it.fp },
      promotionLost = promotionLostSince(promotion.keys, to.promoted.toSet()),
      earlyReturnCallers = to.earlyReturnCallers,
    )
    return Prediction(gate, candidate)
  }

  private class Routed(val route: IosDeltaRoute, val built: Boolean)

  /**
   * The real [iosDeltaRouteFor] on [p]'s candidate, on a fresh install (no warm restart) unless
   * [warmRestartedImage] says otherwise.
   *
   * One input is an assumption, stated rather than derived: the carry covers the whole set change (every
   * modified declaration carried, every addition in `carriedAbsent`). The production derivations read the
   * baseline's stamped sources and every module file, which this fixture does not freeze. With the
   * assumption, the refusals that remain are exactly the ones this test is about.
   */
  private fun route(p: Prediction, warmRestartedImage: String? = null): Routed {
    var built = false
    val route = iosDeltaRouteFor(
      candidate = p.candidate,
      carried = p.candidate.modified,
      delta = java.io.File("anchor-swap-prediction.dylib"),
      containerPresent = true,
      warmRestartedImage = warmRestartedImage,
      build = {
        built = true
        null
      },
      carriedAbsent = p.candidate.added.mapTo(HashSet()) { it.substringBefore('(').trim() },
    )
    return Routed(route, built)
  }

  private fun assertRefusedAtTheCrashCell(r: Routed) {
    val reason = (r.route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got ${r.route}")
    assertTrue(reason, "which calls a composable this build could not adapt" in reason)
    assertTrue(reason, "ScheduleScreenContent" in reason)
    assertFalse("the crash-cell refusal fires before any delta is built", r.built)
  }

  private val space = Variant("space")
  private val sky = Variant("sky")

  private fun bare(keys: Collection<String>) = keys.map { it.substringBefore('(').substringAfterLast('.') }.toSortedSet()

  @Test
  fun `the fixtures are both whole-module views, not a truncated or one-file sidecar`() {
    // A one-file sidecar would make every prediction below vacuous, so its absence is asserted first.
    assertEquals(571, space.decls.size)
    assertEquals(575, sky.decls.size)
    assertEquals(89, space.subjects.size)
    assertEquals(94, sky.subjects.size)
    assertEquals(77, space.promoted.size)
    assertEquals(82, sky.promoted.size)
  }

  @Test
  fun `space to sky is refused by the gate and then by the crash cell, through ScheduleScreenContent`() {
    val p = predict(space, sky)
    assertFalse(p.gate.allowed)
    assertEquals(9, p.candidate.added.size)
    assertEquals(16, p.candidate.removed.size)
    assertEquals(setOf("ScheduleScreen", "ScheduleScreenContent", "ScheduleList", "SessionCard"), bare(p.candidate.modified))
    assertEquals(
      sortedSetOf("AuroraTeal", "CosmicPurple", "GalaxyColors", "NebulaMagenta", "SpaceNight", "SpaceVoid", "StarfieldDivider", "Starlight"),
      p.candidate.promotionLost.toSortedSet(),
    )
    assertEquals(setOf("ScheduleScreenContent"), bare(p.into))
    // The renderability check passes: every modified declaration has an adapter site in the Sky image.
    assertTrue(p.candidate.modified.all { it in p.candidate.adapterEligible })
    assertTrue(p.fires4b)
    assertRefusedAtTheCrashCell(route(p))
  }

  @Test
  fun `sky to space is refused the same way, so the swap's return trip is not the easy direction`() {
    val p = predict(sky, space)
    assertFalse(p.gate.allowed)
    assertEquals(16, p.candidate.added.size)
    assertEquals(9, p.candidate.removed.size)
    assertEquals(setOf("ScheduleScreen", "ScheduleScreenContent", "ScheduleList", "SessionCard"), bare(p.candidate.modified))
    assertEquals(13, p.candidate.promotionLost.size)
    assertTrue("StickerFrame" in p.candidate.promotionLost)
    assertEquals(setOf("ScheduleScreenContent"), bare(p.into))
    assertTrue(p.candidate.modified.all { it in p.candidate.adapterEligible })
    assertTrue(p.fires4b)
    assertRefusedAtTheCrashCell(route(p))
  }

  @Test
  fun `on a warm-restarted process the latch refuses the swap before the crash cell is even consulted`() {
    // After any FULL (a warm restart) the delta-superseded latch refuses the same save before the crash cell.
    val r = route(predict(space, sky), warmRestartedImage = "hotswan-reload-7")
    val reason = (r.route as IosDeltaRoute.Fallback).reason
    assertTrue(reason, "already warm-restarted" in reason)
    assertFalse(r.built)
  }

  @Test
  fun `the counterfactual - with ErrorLoadingContent adaptable, the crash cell does not fire in either direction`() {
    // The counterfactual where ErrorLoadingContent becomes adaptable: the same real reader over the exclusion
    // sidecar minus that one entry. ErrorLoadingContent is the only excluded callee ScheduleScreenContent calls;
    // the other two early-return exclusions (PollOptionScreen, StaticMap) stay, and must still be read.
    val withoutErrorLoading: (String) -> String = { json ->
      val entries = json.substringAfter("\"excluded\"").substringAfter('[').substringBeforeLast(']')
      val kept = entries.split(Regex("""(?<=\}),\s*(?=\{)""")).filterNot { entry ->
        Regex(""""key"\s*:\s*"([^"]*)"""").find(entry)?.groupValues?.get(1).orEmpty().contains(".ErrorLoadingContent(")
      }
      json.replace(entries, kept.joinToString(","))
    }
    val spaceA3 = Variant("space", withoutErrorLoading)
    val skyA3 = Variant("sky", withoutErrorLoading)
    // Positive control on the transform: it removed ErrorLoadingContent's callers and nothing else.
    assertTrue(space.earlyReturnCallers.any { "ScheduleScreenContent(" in it })
    assertFalse(spaceA3.earlyReturnCallers.any { "ScheduleScreenContent(" in it })
    assertTrue(spaceA3.earlyReturnCallers.any { "RoomSection(" in it })

    for ((from, to) in listOf(spaceA3 to skyA3, skyA3 to spaceA3)) {
      val p = predict(from, to)
      assertTrue(p.candidate.promotionLost.isNotEmpty())
      assertTrue(p.into.isEmpty())
      assertFalse(p.fires4b)
      // The real route now passes every host-side refusal and asks for the delta to be built.
      assertTrue(route(p).built)
    }
  }
}
