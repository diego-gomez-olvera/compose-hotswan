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

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The session baseline: what the running app process already has installed, and the facts that must be
 * proven before a reload may carry less because of it.
 *
 * The gate diffs each compile against the shard the last full delivery promoted, and a fast leg never
 * advances that shard, so within one launch the changed set only grows. The delta tier's carried set is a
 * compile argument fixed before the compile, so without a session record the coverage check
 * (`carried ⊇ modified` in `iosDeltaRouteFor`) would fail from the second save on.
 *
 * A delta install lives only as long as the process. If "already installed" survived an app relaunch, the
 * app would come back on the installed build without the delta while the host believed the declaration was
 * live, and the next save would not carry it: a silent stale reload. Every admission below makes the record
 * die with the process it describes; the `RE-RUN ROBUSTNESS` tests hold that line.
 *
 * Every assertion pins a literal key or an exact set rather than iterating the collection it protects, so
 * a deleted entry cannot silently drop out of the test.
 */
class IosSessionBaselineTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private val alpha = "demo.Alpha(kotlin.String)"
  private val beta = "demo.Beta(kotlin.String)"
  private val image = "0xaaa@Base.dylib"

  @Before fun cold() = resetHotReloadDaemonStateForTesting()

  @After fun clean() = resetHotReloadDaemonStateForTesting()

  private fun ledger(reverted: Long = 0, imageId: String? = image): IosReloadHealth =
    IosReloadHealth(containedCount = 0, revertedCount = reverted, imageId = imageId)

  private fun record(
    stamp: Long = 1_000L,
    imageId: String = image,
    reverted: Long = 0,
    fingerprints: Map<String, String> = mapOf(alpha to "fp-a1"),
  ) = IosSessionInstalls(imageId, stamp, reverted, fingerprints)

  // ── the admissions, one test per fact ───────────────────────────────────────────────────────────

  @Test fun `a declaration installed in THIS launch, at THIS source, is already live`() {
    val live = iosSessionLiveDecls(
      record = record(),
      current = mapOf(alpha to "fp-a1", beta to "fp-b9"),
      liveImageId = image,
      liveContainerStamp = 1_000L,
      health = { ledger() },
    )
    assertEquals("exactly the key the record proved, and only it", setOf(alpha), live)
  }

  @Test fun `RE-RUN ROBUSTNESS — a relaunch discards the record, and the ledger is not even asked`() {
    // The container marker is deleted by the cold-launch reset and rewritten by the hosting container's
    // `viewDidLoad`, which a reload never re-runs. A moved stamp is therefore a new process, running the
    // compiled body, so the next save must carry the declaration again.
    var asked = 0
    val live = iosSessionLiveDecls(
      record = record(stamp = 1_000L),
      current = mapOf(alpha to "fp-a1"),
      liveImageId = image,
      liveContainerStamp = 2_000L, // the app came back
      health = {
        asked++
        ledger()
      },
    )
    assertEquals("nothing survives a relaunch", emptySet<String>(), live)
    assertEquals("…and the wire is not consulted about a process that is gone", 0, asked)
  }

  @Test fun `RE-RUN ROBUSTNESS — an unknown launch stamp is not a matching one`() {
    // `0` is what [iosContainerLaunchStamp] answers when the marker is absent or unreadable. Reading it
    // as "same launch" would make every container without a marker permanently subtractable.
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(stamp = 0L),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = image,
        liveContainerStamp = 0L,
        health = { ledger() },
      ),
    )
  }

  @Test fun `a warm restart puts a different Kotlin world in front, so nothing carries over`() {
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = "0xbbb@hotswanreload3.dylib",
        liveContainerStamp = 1_000L,
        health = { ledger(imageId = "0xbbb@hotswanreload3.dylib") },
      ),
    )
  }

  @Test fun `an app that publishes no image token can never license a subtraction`() {
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = null,
        liveContainerStamp = 1_000L,
        health = { ledger() },
      ),
    )
  }

  @Test fun `a device that REVERTED something since the install retracts the whole record`() {
    // `HotSwanBlocks.finishReloadGate` runs as a side effect of the reloaded composable's next
    // recomposition and `pendingGates` has no expiry, so an off-screen composable can be gate-reverted
    // several saves after the push that installed it. The cumulative revert counter is the only channel
    // that reports it; the install counters are monotone and do not move on a revert.
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(reverted = 0),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = image,
        liveContainerStamp = 1_000L,
        health = { ledger(reverted = 1) },
      ),
    )
  }

  @Test fun `a device that did not answer its ledger proves nothing`() {
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = image,
        liveContainerStamp = 1_000L,
        health = { null },
      ),
    )
  }

  @Test fun `a ledger naming a DIFFERENT image than the port file is the wire contradicting the file`() {
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(
        record = record(),
        current = mapOf(alpha to "fp-a1"),
        liveImageId = image,
        liveContainerStamp = 1_000L,
        health = { ledger(imageId = "0xccc@Other.dylib") },
      ),
    )
  }

  @Test fun `a declaration the developer has since edited AGAIN is not already live`() {
    // Why the record keeps fingerprints and not just keys: after a second edit of the same declaration,
    // a key-only record would answer "already live" about the first version.
    val live = iosSessionLiveDecls(
      record = record(fingerprints = mapOf(alpha to "fp-a1", beta to "fp-b1")),
      current = mapOf(alpha to "fp-a2", beta to "fp-b1"),
      liveImageId = image,
      liveContainerStamp = 1_000L,
      health = { ledger() },
    )
    assertEquals("only the untouched one", setOf(beta), live)
  }

  @Test fun `no record and no matching key both cost ZERO round trips`() {
    var asked = 0
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(null, mapOf(alpha to "fp-a1"), image, 1_000L) {
        asked++
        ledger()
      },
    )
    assertEquals(
      emptySet<String>(),
      iosSessionLiveDecls(record(), mapOf(alpha to "fp-a2"), image, 1_000L) {
        asked++
        ledger()
      },
    )
    assertEquals("the ordinary first save of a session opens no socket here", 0, asked)
  }

  // ── the write admission ─────────────────────────────────────────────────────────────────────────

  @Test fun `a proven install records the key AT THE SOURCE it was installed from`() {
    val written = present(
      iosSessionInstallsOrNull(image, 1_000L, ledger(reverted = 3), listOf(alpha), mapOf(alpha to "fp-a1")),
    )
    assertEquals(mapOf(alpha to "fp-a1"), written.fingerprints)
    assertEquals("the revert counter is the baseline a later save asks against", 3L, written.revertedCount)
    assertEquals(1_000L, written.containerStamp)
    assertEquals(image, written.imageId)
  }

  @Test fun `no image, no launch stamp and no ledger each refuse to write a record`() {
    val fps = mapOf(alpha to "fp-a1")
    assertNull("no image token", iosSessionInstallsOrNull(null, 1_000L, ledger(), listOf(alpha), fps))
    assertNull("no launch stamp", iosSessionInstallsOrNull(image, 0L, ledger(), listOf(alpha), fps))
    assertNull("no ledger", iosSessionInstallsOrNull(image, 1_000L, null, listOf(alpha), fps))
    assertNull(
      "a ledger from another image",
      iosSessionInstallsOrNull(image, 1_000L, ledger(imageId = "0xzzz@X"), listOf(alpha), fps),
    )
    assertNull("no fingerprint for any key", iosSessionInstallsOrNull(image, 1_000L, ledger(), listOf(alpha), emptyMap()))
  }

  @Test fun `a key with no fingerprint is left OUT rather than recorded at an unknown source`() {
    val written = present(
      iosSessionInstallsOrNull(image, 1_000L, ledger(), listOf(alpha, beta), mapOf(alpha to "fp-a1")),
    )
    assertEquals(setOf(alpha), written.fingerprints.keys)
  }

  // ── the delta arm's extra admission: the device counted every carried key in ─────────────────────

  @Test fun `a delta records only when the install counter rose by exactly what it carried`() {
    val documents = documentsWithMarker()
    val fps = mapOf(alpha to "fp-a1", beta to "fp-b1")
    val carried = listOf(alpha, beta)
    assertNotNull(
      "two carried, two accepted",
      iosDeltaSessionInstallsOrNull(documents, image, ledger(), carried, fps, installsBefore = 7L, installsAfter = 9L),
    )
    assertNull(
      "one of the two was refused by installNative — `delta-installed` says nothing about which",
      iosDeltaSessionInstallsOrNull(documents, image, ledger(), carried, fps, installsBefore = 7L, installsAfter = 8L),
    )
    assertNull(
      "a concurrent writer moved the counter too, so this reading cannot separate the two",
      iosDeltaSessionInstallsOrNull(documents, image, ledger(), carried, fps, installsBefore = 7L, installsAfter = 10L),
    )
    assertNull(
      "an unreadable counter is not a proof",
      iosDeltaSessionInstallsOrNull(documents, image, ledger(), carried, fps, installsBefore = null, installsAfter = 9L),
    )
    assertNull(
      "…in either direction",
      iosDeltaSessionInstallsOrNull(documents, image, ledger(), carried, fps, installsBefore = 7L, installsAfter = null),
    )
  }

  // ── the record's own merge rules ────────────────────────────────────────────────────────────────

  @Test fun `two proven installs in ONE launch accumulate, so the session grows rather than resets`() {
    val path = tmp.newFolder("docs-merge").absolutePath
    keepIosInstalledBlocks(path, image, setOf(alpha), record(fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(path, image, setOf(beta), record(fingerprints = mapOf(beta to "fp-b1")))
    assertEquals(
      mapOf(alpha to "fp-a1", beta to "fp-b1"),
      present(readIosSessionInstalls(path)).fingerprints,
    )
  }

  @Test fun `RE-RUN ROBUSTNESS — a proof taken in a NEW launch replaces the old one, never merges`() {
    val path = tmp.newFolder("docs-relaunch").absolutePath
    keepIosInstalledBlocks(path, image, setOf(alpha), record(stamp = 1_000L, fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(path, image, setOf(beta), record(stamp = 2_000L, fingerprints = mapOf(beta to "fp-b1")))
    val kept = present(readIosSessionInstalls(path))
    assertEquals("the relaunched process holds ONLY what this launch installed", mapOf(beta to "fp-b1"), kept.fingerprints)
    assertEquals(2_000L, kept.containerStamp)
    assertEquals(
      "…while the REFUSAL half still remembers everything, exactly as before",
      setOf(alpha, beta),
      readIosInstalledBlocks(path, image),
    )
  }

  @Test fun `an install this host could not prove DROPS the session half and keeps the refusal half`() {
    val path = tmp.newFolder("docs-unproven").absolutePath
    keepIosInstalledBlocks(path, image, setOf(alpha), record(fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(path, image, setOf(beta), session = null)
    assertNull("an unprovable install must not leave a record that omits its own keys", readIosSessionInstalls(path))
    assertEquals(setOf(alpha, beta), readIosInstalledBlocks(path, image))
  }

  @Test fun `a proof from another Kotlin image replaces the record rather than merging into it`() {
    val path = tmp.newFolder("docs-image").absolutePath
    keepIosInstalledBlocks(path, image, setOf(alpha), record(fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(
      path,
      "0xbbb@hotswanreload3.dylib",
      setOf(beta),
      record(imageId = "0xbbb@hotswanreload3.dylib", fingerprints = mapOf(beta to "fp-b1")),
    )
    assertEquals(mapOf(beta to "fp-b1"), present(readIosSessionInstalls(path)).fingerprints)
  }

  // ── the merge's revert term ────────────────────────────────────────────────────────────────────
  //
  // [iosSessionLiveDecls]'s admission 3 refuses to subtract anything once the device's cumulative
  // `revertedCount` has moved. The merge must apply the same rule when the record is written: merging a
  // new count beside old keys would make the two agree from the next save on, so admission 3 could never
  // fire for that revert. A revert during the delta's own `konanc` build is scored `Silent` by
  // [iosHealthVerdict] (`revertedAt < shippedAtUnixMs`), so the merge is the only place to catch it.
  //
  // These three vary the one input every other merge test holds at 0.

  @Test fun `a proof taken after the device REVERTED something starts the record over instead of laundering it`() {
    val path = tmp.newFolder("docs-revert-merge").absolutePath
    // Save 1: alpha installed, the device has reverted nothing.
    keepIosInstalledBlocks(path, image, setOf(alpha), record(reverted = 0, fingerprints = mapOf(alpha to "fp-a1")))
    // ...the device reverts alpha inside the next save's build window, then save 2 installs beta and reads
    // the ledger after: a higher cumulative count, beside a proof that says nothing about alpha.
    keepIosInstalledBlocks(path, image, setOf(beta), record(reverted = 1, fingerprints = mapOf(beta to "fp-b1")))
    val kept = present(readIosSessionInstalls(path))
    assertEquals(
      "the record may claim only what THIS proof attested — alpha was not in it and the device had " +
        "already changed its mind about something",
      mapOf(beta to "fp-b1"),
      kept.fingerprints,
    )
    assertEquals("…and it carries the count it was actually taken at", 1L, kept.revertedCount)
    assertEquals(
      "…while the REFUSAL half still remembers both, so nothing that DETECTS a revert loses evidence",
      setOf(alpha, beta),
      readIosInstalledBlocks(path, image),
    )
  }

  @Test fun `the merge COMPARES the revert counter rather than requiring zero, so a session past one still accumulates`() {
    val path = tmp.newFolder("docs-revert-stable").absolutePath
    // A session that reverted something long ago and has been quiet since. Both proofs were taken at the
    // same count, so nothing changed between them and the merge must still run; a term written as
    // `fresh.revertedCount == 0L` would break every such session permanently.
    keepIosInstalledBlocks(path, image, setOf(alpha), record(reverted = 4, fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(path, image, setOf(beta), record(reverted = 4, fingerprints = mapOf(beta to "fp-b1")))
    assertEquals(
      "an unchanged counter is not a change of mind",
      mapOf(alpha to "fp-a1", beta to "fp-b1"),
      present(readIosSessionInstalls(path)).fingerprints,
    )
  }

  @Test fun `THE HARM — a laundered revert would pass the revert-counter admission forever and subtract the reverted key`() {
    val path = tmp.newFolder("docs-revert-harm").absolutePath
    keepIosInstalledBlocks(path, image, setOf(alpha), record(reverted = 0, fingerprints = mapOf(alpha to "fp-a1")))
    keepIosInstalledBlocks(path, image, setOf(beta), record(reverted = 1, fingerprints = mapOf(beta to "fp-b1")))
    // The next save: the device still reports 1 (the counter is monotone), so a record that had merged
    // the two would match on admission 3 and hand `alpha` back as "already live", and the delta would not
    // carry the declaration the device is no longer running.
    val live = iosSessionLiveDecls(
      record = readIosSessionInstalls(path),
      current = mapOf(alpha to "fp-a1", beta to "fp-b1"),
      liveImageId = image,
      liveContainerStamp = 1_000L,
      health = { ledger(reverted = 1) },
    )
    assertTrue("the reverted declaration must NOT be subtracted — the app is running its compiled body", alpha !in live)
    assertEquals("…and the one this proof actually attested still is", setOf(beta), live)
  }

  // ── the launch stamp itself ─────────────────────────────────────────────────────────────────────

  @Test fun `the launch stamp is the container marker's mtime, and 0 when there is none`() {
    val empty = tmp.newFolder("docs-nomarker")
    assertEquals("no marker is not a launch", 0L, iosContainerLaunchStamp(empty))
    val documents = documentsWithMarker()
    val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME)
    marker.setLastModified(1_700_000_000_000L)
    assertEquals(1_700_000_000_000L, iosContainerLaunchStamp(documents))
    // ...and the container rewriting it (which is what a relaunch does) moves the answer.
    marker.setLastModified(1_700_000_009_000L)
    assertEquals(1_700_000_009_000L, iosContainerLaunchStamp(documents))
  }

  // ── the coverage and no-change refusals: what the routing does with the answer ─────────────────

  @Test fun `THE TWO-SAVE SHAPE — save 2 ships, carrying only what save 2 moved`() {
    // Save 1 edited Alpha and the delta installed it; save 2 edits Beta. `modified` is {Alpha, Beta}
    // because only a full reload advances the baseline, and the compile was told to carry {Beta}.
    val candidate = IosDeltaCandidate(
      modified = listOf(alpha, beta),
      added = emptyList(),
      removed = emptyList(),
      adapterEligible = setOf(alpha, beta),
      alreadyLive = setOf(alpha),
    )
    val route = route(candidate = candidate, carried = listOf(beta))
    val ship = route as? IosDeltaRoute.Ship ?: error("expected a Ship, got $route")
    assertEquals("the image carries this save's declaration", listOf(beta), ship.carried)
    assertEquals("…and reports ONLY it as an update, not the session's history", listOf(beta), ship.changed)
  }

  @Test fun `without the subtraction the SAME save is a full leg naming save 1's declaration`() {
    // Without `alreadyLive` the coverage refusal fires on save 2. Pinned so that removing it from the
    // check shows up here as well as in the positive test above.
    val route = route(
      candidate = IosDeltaCandidate(
        modified = listOf(alpha, beta),
        added = emptyList(),
        removed = emptyList(),
        adapterEligible = setOf(alpha, beta),
        alreadyLive = emptySet(),
      ),
      carried = listOf(beta),
    )
    val reason = (route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got $route")
    assertTrue("it must still name the key it is short of: $reason", reason.contains(alpha))
    assertTrue(reason.contains("does not carry 1 declaration(s)"))
  }

  @Test fun `already-live can never rescue an ADD — there is no site to install over`() {
    val route = route(
      candidate = IosDeltaCandidate(
        modified = emptyList(),
        added = listOf(alpha),
        removed = emptyList(),
        adapterEligible = setOf(alpha),
        alreadyLive = setOf(alpha),
      ),
      carried = listOf(alpha),
    )
    val reason = (route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got $route")
    assertTrue(reason, reason.contains("adds or removes declarations"))
  }

  @Test fun `already-live can never rescue a declaration with no reloadable SITE`() {
    val route = route(
      candidate = IosDeltaCandidate(
        modified = listOf(alpha),
        added = emptyList(),
        removed = emptyList(),
        adapterEligible = emptySet(),
        alreadyLive = setOf(alpha),
      ),
      carried = listOf(alpha),
    )
    val reason = (route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got $route")
    assertTrue(reason, reason.contains("no reloadable site in this build"))
  }

  @Test fun `a delta that would change nothing refuses, and spends no konanc seconds`() {
    var builds = 0
    val route = iosDeltaRouteFor(
      candidate = IosDeltaCandidate(
        modified = listOf(alpha),
        added = emptyList(),
        removed = emptyList(),
        adapterEligible = setOf(alpha),
        alreadyLive = setOf(alpha),
      ),
      carried = listOf(alpha),
      delta = File(tmp.root, "unused.dylib"),
      containerPresent = true,
      warmRestartedImage = null,
      build = {
        builds++
        error("the build must never be asked for an image that changes nothing")
      },
    )
    val reason = (route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got $route")
    assertTrue(reason, reason.contains("would change nothing"))
    assertEquals("…decided before the image, like every other refusal above it", 0, builds)
  }

  @Test fun `the candidate can never be WIDENED by the subtraction`() {
    // `alreadyLive` may only remove something the gate's own diff already put in `modified`; a caller
    // handing it an unrelated key must not be able to add one.
    val candidate = iosDeltaCandidateFor(
      gate = FastReloadGate(allowed = false, offending = listOf(alpha), changedReloadable = emptyList()),
      adapterEligible = setOf(alpha),
      fingerprints = mapOf(alpha to "fp-a1"),
      alreadyLive = setOf(alpha, beta, "demo.Nowhere()"),
    )
    assertEquals(setOf(alpha), candidate.alreadyLive)
    assertEquals(listOf(alpha), candidate.modified)
    assertEquals(mapOf(alpha to "fp-a1"), candidate.fingerprints)
  }

  // ── end to end, through the real gate: the session's second save, and the relaunch after it ─────

  /**
   * The negative twin of the next test: one fingerprint apart (`fp-a1` here, `fp-a2` there), and the two
   * must disagree, or the session overlay is unconditional rather than evidence-led.
   *
   * The device attests it installed Alpha, but at an older source. Save 2 compiles Alpha at `fp-a2`, so
   * admission 4 rejects the record: what is running is not what was just compiled. The gate must count
   * Alpha as offending, refuse, and hand back a delta candidate. (A withheld key never enters `modified`,
   * so `alreadyLive` is empty here by construction; the subtraction itself is pinned on the pure function
   * above.)
   */
  @Test fun `SAVE 2 — an attestation naming an OLDER source is rejected, so the gate still refuses`() {
    val session = Session()
    session.installedInThisLaunch(alpha, "fp-a1")

    val candidate = session.candidateForSaveTwo()
    assertEquals("the gate still measures BOTH against the last FULL delivery", listOf(alpha, beta), candidate.modified.sorted())
    assertEquals("…and an attestation about an older source licenses no subtraction", emptySet<String>(), candidate.alreadyLive)

    val route = route(candidate, carried = listOf(beta))
    val reason = (route as? IosDeltaRoute.Fallback)?.reason ?: error("expected a Fallback, got $route")
    assertTrue("it must name the declaration nothing is delivering: $reason", reason.contains(alpha))
  }

  /**
   * End to end through the gate's session overlay: Alpha is device-live at this compile's own source and
   * is withheld; Beta moved but is producer-uncovered, so the save lands on the delta tier. The delta must
   * carry save 2's declaration and report only it. Without the gate's `sessionLive`, Alpha would land in
   * `modified` and the coverage refusal would fail the ship for a declaration the app already runs.
   */
  @Test fun `SAVE 2 — with Alpha withheld, an uncovered Beta still ships a delta carrying only save 2`() {
    val session = Session()
    session.installedInThisLaunch(alpha, "fp-a2")

    val candidate = session.candidateForSaveTwo(betaCovered = false)
    assertEquals("Alpha is live at this very source, so the gate withholds it", listOf(beta), candidate.modified)

    val ship = route(candidate, carried = listOf(beta)) as? IosDeltaRoute.Ship
      ?: error("save 2 must ship: ${route(candidate, carried = listOf(beta))}")
    assertEquals("…and reports ONLY save 2's declaration as an update", listOf(beta), ship.changed)
  }

  /**
   * A delta-installed declaration must not latch the gate. Save 1 rode the delta tier because Alpha is
   * producer-uncovered, and the device installed it. Save 2 edits Beta only; without the overlay, Alpha is
   * still off its baseline, so the gate would refuse the socket for the rest of the session. A declaration
   * the device attests it is running at exactly this compile's fingerprint is not a reason to refuse.
   *
   * The relaunch test below is the counterpart that must keep refusing: after a restart the app runs
   * Alpha's compiled body again. A change that passed this test by refusing less would break that one.
   */
  @Test fun `a delta-live declaration must not latch the gate, so save 2 rides the socket`() {
    FakeApp().use { app ->
      app.start()
      val session = Session(port = app.port)
      session.installedInThisLaunch(alpha, "fp-a2")
      val result = session.pushSaveTwo()
      assertTrue(
        "save 2 edits Beta only and Alpha is device-attested live at fp-a2, so the gate has no reason to " +
          "refuse — got $result",
        result is OpStreamPushResult.Applied,
      )
    }
  }

  /**
   * The gate reports what the session overlay withheld. `offending` explains a refusal, but an allow needs
   * its own witness, or "the overlay withheld everything" and "there was nothing to withhold" look the
   * same. An empty `withheldBySession` on an allow says the overlay changed nothing about the decision.
   */
  @Test fun `the gate reports what the session overlay withheld from it`() {
    val decl = ReloadableDecl(key = alpha, fp = "fp-a2", covered = false, sigFp = "sig-a")
    val withheld = fastReloadGate(
      current = listOf(decl),
      baseline = mapOf(alpha to "fp-a1"),
      adapterEligible = emptySet(),
      sessionLive = setOf(alpha),
    )
    assertEquals("the overlay withheld it, and the gate must say so", listOf(alpha), withheld.withheldBySession)
    assertTrue("…and withholding is why it allowed", withheld.allowed)

    val notWithheld = fastReloadGate(
      current = listOf(decl),
      baseline = mapOf(alpha to "fp-a1"),
      adapterEligible = emptySet(),
    )
    assertEquals(
      "with nothing live the same save reports an EMPTY withheld list, not a missing one",
      emptyList<String>(),
      notWithheld.withheldBySession,
    )
    assertFalse("…and it refuses, which is the behaviour without the overlay", notWithheld.allowed)
  }

  /**
   * The kill switch (`hotswan.test.iosSessionOverlay=false`) must restore the behaviour without the overlay
   * exactly: the delta-installed declaration is still off its baseline, the gate counts it as `offending`,
   * and the save is refused with a candidate for the delta tier. If this passes while the overlay-on test
   * also passes, the switch has stopped switching.
   */
  @Test fun `the OFF arm restores the latch of a gate without the overlay exactly`() {
    val key = "hotswan.test.iosSessionOverlay"
    val previous = System.getProperty(key)
    System.setProperty(key, "false")
    try {
      FakeApp().use { app ->
        app.start()
        val session = Session(port = app.port)
        session.installedInThisLaunch(alpha, "fp-a2")
        val result = session.pushSaveTwo()
        val refusal = result as? OpStreamPushResult.NotApplicable
          ?: error("with the overlay OFF the gate must latch exactly as it does without the overlay — got $result")
        assertTrue(
          "…and the refusal must still carry a delta candidate, which is what made the latch survivable",
          refusal.deltaCandidate != null,
        )
      }
    } finally {
      if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
    }
  }

  @Test fun `RE-RUN ROBUSTNESS — after a relaunch the delta-installed declaration must be carried again`() {
    // Same record, same manifests, same compile: only the app has been restarted. Its registry is empty,
    // so Alpha runs its compiled body again and the reload must demand that the image carry it.
    val session = Session()
    session.installedInThisLaunch(alpha, "fp-a2")
    session.relaunch()

    val candidate = session.candidateForSaveTwo()
    assertEquals("a relaunched app is running NOTHING this host installed", emptySet<String>(), candidate.alreadyLive)
    assertTrue("…and Alpha is a declaration the delta must carry again", alpha in candidate.modified)

    val route = route(candidate, carried = listOf(beta))
    val reason = (route as? IosDeltaRoute.Fallback)?.reason
      ?: error("a delta that omits Alpha must NOT ship after a relaunch, got $route")
    assertTrue("…and the refusal names it: $reason", reason.contains(alpha))
    assertTrue(reason, reason.contains("does not carry 1 declaration(s)"))
  }

  @Test fun `a SOCKET save records what it installed, so a later delta need not carry it either`() {
    // A session mixes tiers: covered edits ride the socket and uncovered ones ride a delta. A socket
    // install that left no session record would keep its key `modified` forever and block every later
    // delta.
    FakeApp().use { app ->
      app.start()
      val session = Session(port = app.port)
      val push = session.saveOne()
      assertTrue("the covered edit must take the socket, got $push", push is OpStreamPushResult.Applied)
      val recorded = present(readIosSessionInstalls(session.documents.absolutePath))
      assertEquals(
        "the pushed declaration is recorded AT THE SOURCE the stream was built from",
        mapOf(beta to "fp-b2"),
        recorded.fingerprints,
      )
      assertEquals("…anchored to this launch", iosContainerLaunchStamp(session.documents), recorded.containerStamp)
      assertEquals("…and to this image", image, recorded.imageId)
    }
  }

  @Test fun `RE-RUN ROBUSTNESS — a socket-installed declaration is also forgotten across a relaunch`() {
    FakeApp().use { app ->
      app.start()
      val session = Session(port = app.port)
      assertTrue(session.saveOne() is OpStreamPushResult.Applied)
      session.relaunch()
      assertEquals(
        "the app came back on its compiled build — nothing this host pushed is live",
        emptySet<String>(),
        iosSessionLiveDecls(
          record = readIosSessionInstalls(session.documents.absolutePath),
          current = mapOf(beta to "fp-b2"),
          liveImageId = image,
          liveContainerStamp = iosContainerLaunchStamp(session.documents),
          health = { ledger() },
        ),
      )
    }
  }

  @Test fun `the session ledger read does NOT pay the settle wait the post-push read does`() {
    // Nothing was pushed on the path that asks, so there is no recomposition to settle. Reusing the
    // post-push reader would add IOS_HEALTH_SETTLE_MS to every gate refusal in a session.
    java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()).use { server ->
      val json = """{"containedCount":0,"reloadGeneration":0}"""
      val worker = kotlin.concurrent.thread(isDaemon = true) {
        runCatching {
          server.accept().use { socket ->
            java.io.DataInputStream(socket.getInputStream()).let { input ->
              input.readByte()
              input.readInt()
            }
            val payload = json.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().apply {
              write(byteArrayOf(com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE))
              write(
                byteArrayOf(
                  (payload.size ushr 24).toByte(),
                  (payload.size ushr 16).toByte(),
                  (payload.size ushr 8).toByte(),
                  payload.size.toByte(),
                ),
              )
              write(payload)
              flush()
            }
          }
        }
      }
      val startedAt = System.nanoTime()
      val health = pollIosSessionLedger(server.localPort)
      val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
      worker.join(3_000)
      assertEquals("the fixture answered", 0L, present(health).revertedCount)
      assertTrue(
        "the session read must not sleep out the $IOS_HEALTH_SETTLE_MS ms settle — took ${elapsedMs}ms",
        elapsedMs < IOS_HEALTH_SETTLE_MS,
      )
    }
  }

  /**
   * A port nothing is listening on: bound and immediately released. Everything dialling it gets
   * `connection refused`, deterministically.
   */
  private fun deadPort(): Int =
    java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }

  /**
   * One app container across a session: a `Documents` with a port file, a container marker whose mtime is
   * the launch stamp, and a module whose manifest, baseline and subjects describe two declarations: `Alpha`
   * uncovered (so a save that moves it refuses the socket gate and reaches the delta tier) and `Beta`
   * covered.
   *
   * The port defaults to a dead one, never the live HotSwan port 8601: once the overlay lets a save
   * through, the allowed path dials the port, and a HotSwan app running on the developer's machine would
   * otherwise decide the verdict. Tests that need an answer pass `port = app.port` from a [FakeApp].
   */
  private inner class Session(private val port: Int = deadPort()) {
    val documents: File = documentsWithMarker()
    private val module: File = tmp.newFolder("module-${docSeq++}")
    private val manifest: File = File(module, "op-stream-manifest.json")
    private val shard: File = File(module, BASELINE_SHARD_FILE_NAME)
    private val stampSource: File = ManifestStampTestSupport.sourceFile(tmp.newFolder("stamp-${docSeq++}"))

    init {
      File(documents, HOTSWAN_PORT_FILE_NAME).writeText("$port\n$IOS_PORT_FILE_IMAGE_PREFIX$image\n")
      File(module, ADAPTER_SUBJECTS_FILE_NAME).writeText("""["$alpha", "$beta"]""")
      shard.writeText(
        EmittedClassFingerprint.serialize(
          mapOf(
            alpha to "fp-a1",
            beta to "fp-b1",
            BASELINE_SIGNATURE_KEY_PREFIX + alpha to "sig-a",
            BASELINE_SIGNATURE_KEY_PREFIX + beta to "sig-b",
          ),
        ),
      )
    }

    /** `Alpha` is uncovered throughout, so moving it refuses the socket gate. */
    private fun writeManifest(alphaFp: String, betaFp: String, betaCovered: Boolean = true) {
      val comps = listOf(alpha, beta).joinToString(", ") {
        """{"funKey": ${declKeyToFunKey(it)}, "valueParamCount": 0, "ops": [1], "consts": []}"""
      }
      val rows = """{"key": "$alpha", "fp": "$alphaFp", "covered": false, "sigFp": "sig-a"}, """ +
        """{"key": "$beta", "fp": "$betaFp", "covered": $betaCovered, "sigFp": "sig-b"}"""
      val stamp = ManifestStampTestSupport.stampJson(listOf(stampSource))
      manifest.writeText(
        """{"schemaVersion": 4, "count": 2, "build": $stamp, """ +
          """"composables": [$comps], "reloadableDecls": [$rows]}""",
      )
    }

    /** Every diagnostic note the last [push] emitted, in order. */
    val notes: MutableList<String> = ArrayList()

    private fun push(): OpStreamPushResult = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = shard,
      udid = "SIM-A",
      connectTimeoutMs = 800,
      readTimeoutMs = 1500,
      sessionLedger = { ledger() },
      note = { notes.add(it) },
    )

    /** Save 1 through the socket: only `Beta` moved, and it is covered, so the gate allows. */
    fun saveOne(): OpStreamPushResult {
      writeManifest(alphaFp = "fp-a1", betaFp = "fp-b2")
      return push()
    }

    /** Save 1 through the delta tier: the device attested it installed [key] at [fp]. */
    fun installedInThisLaunch(key: String, fp: String) {
      keepIosInstalledBlocks(
        documents.absolutePath,
        image,
        setOf(key),
        session = present(
          iosSessionInstallsOrNull(
            imageId = image,
            containerStamp = iosContainerLaunchStamp(documents),
            health = ledger(),
            keys = listOf(key),
            fingerprints = mapOf(key to fp),
          ),
        ),
      )
    }

    /** The user quits and reopens the app: the container rewrites its presence marker. */
    fun relaunch() {
      val marker = File(documents, HOTSWAN_CONTAINER_MARKER_NAME)
      marker.setLastModified(marker.lastModified() + 5_000L)
    }

    /**
     * Save 2 of the session, raw: Alpha is still off its baseline at the fingerprint the device already
     * installed, and Beta is the new edit. Exposed separately from [candidateForSaveTwo] because the
     * overlay tests assert on what this returns (a refusal without the overlay, `Applied` with it).
     */
    fun pushSaveTwo(betaCovered: Boolean = true): OpStreamPushResult {
      writeManifest(alphaFp = "fp-a2", betaFp = "fp-b2", betaCovered = betaCovered)
      return push()
    }

    fun candidateForSaveTwo(betaCovered: Boolean = true): IosDeltaCandidate {
      val result = pushSaveTwo(betaCovered = betaCovered)
      val refusal = result as? OpStreamPushResult.NotApplicable ?: error("the gate must refuse, got $result")
      return refusal.deltaCandidate ?: error("a gate refusal must carry a candidate: ${refusal.reason}")
    }
  }

  /**
   * The allow reports what the overlay withheld on the real push path, not only at unit level: this drives
   * `pushOpStreamReloadOverSocket` and asserts on the note sink the task passes.
   */
  @Test
  fun `the overlay's withholding is REPORTED on the real push path`() {
    val session = Session()
    // Alpha is uncovered and has moved; the device installed exactly that fingerprint earlier in this
    // launch, so the overlay withholds it and the gate allows a save it would otherwise refuse.
    session.installedInThisLaunch(alpha, "fp-a2")
    session.pushSaveTwo()

    assertTrue(
      "the overlay changed this gate's verdict and said nothing about it on the push path. Notes: " +
        "${session.notes}",
      session.notes.any { it.contains("the session overlay vouched for") },
    )
    assertTrue(
      "the withheld declaration must be NAMED, or the note cannot be joined to an edit. Notes: " +
        "${session.notes}",
      session.notes.any { it.contains(alpha) },
    )
    assertTrue(
      "it must ride the stable diagnostic head, or the IDE will not stream it and " +
        "resolveIosGradleFailureReason may pick it as an unrelated leg's failure reason. Notes: " +
        "${session.notes}",
      session.notes.any { it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) && it.contains("vouched for") },
    )
  }

  /**
   * Control: without it the test above would pass on a note emitted unconditionally, which would put a
   * line on every ordinary reload and make the witness worthless.
   */
  @Test
  fun `CONTROL — a save the overlay did not touch emits no withheld note`() {
    val session = Session()
    val result = session.pushSaveTwo()

    assertTrue(
      "the fixture must still REFUSE with nothing live, or this control is not about the overlay at all",
      result is OpStreamPushResult.NotApplicable,
    )
    assertTrue(
      "a reload the overlay changed nothing about must not claim it vouched for anything. Notes: " +
        "${session.notes}",
      session.notes.none { it.contains("vouched for") },
    )
  }

  /**
   * A loopback stand-in for the app: it answers the op-stream push, the `0x1D` health ledger and the
   * `0x13` install-stats frame the shipped code reads on a first-of-session save.
   */
  private inner class FakeApp : AutoCloseable {
    private val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    /**
     * The `0x13` stats reply, swappable (as in `IosStaleInstallRefusalTest.FakeDevice.statsJson`).
     *
     * The default reports `installedKeys:0`, which is not neutral: `iosUnaccountedInstallRefusalOrNull`
     * fails open on `live.distinctKeys == 0`, and the zero-update record drop takes the same disjunct. A
     * test asserting on a stale install or on the session record surviving must set a non-empty registry.
     */
    @Volatile
    var statsJson: String =
      """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":0,""" +
        """"installedStreams":0,"installedKeys":0,"installedTopN":[],"containedCount":0}"""

    fun start() {
      kotlin.concurrent.thread(isDaemon = true, name = "fake-app") {
        runCatching {
          while (!server.isClosed) {
            server.accept().use { socket ->
              val input = java.io.DataInputStream(socket.getInputStream())
              val type = input.readByte()
              val size = input.readInt()
              val payload = ByteArray(size).also { if (size > 0) input.readFully(it) }
              val reply = when (type) {
                com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST -> {
                  val request = com.skydoves.compose.hotswan.protocol.Protocol
                    .decodeOpStreamReloadRequestFromPayload(payload)
                  com.skydoves.compose.hotswan.protocol.Protocol.encodeOpStreamReloadResponse(
                    com.skydoves.compose.hotswan.protocol.Messages.OpStreamReloadResponse.Ok(
                      installedCount = request.streams.size,
                      imageId = image,
                    ),
                  )
                }

                com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST ->
                  frame(
                    com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_RESPONSE,
                    """{"containedCount":0,"reloadGeneration":1,"imageId":"$image"}""",
                  )

                com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_STATS_REQUEST ->
                  frame(com.skydoves.compose.hotswan.protocol.Protocol.FRAME_TYPE_STATS_RESPONSE, statsJson)

                else -> null
              }
              reply?.let {
                socket.getOutputStream().apply {
                  write(it)
                  flush()
                }
              }
            }
          }
        }
      }
    }

    private fun frame(type: Byte, json: String): ByteArray {
      val payload = json.toByteArray(Charsets.UTF_8)
      return byteArrayOf(
        type,
        (payload.size ushr 24).toByte(),
        (payload.size ushr 16).toByte(),
        (payload.size ushr 8).toByte(),
        payload.size.toByte(),
      ) + payload
    }

    override fun close() {
      runCatching { server.close() }
    }
  }

  // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

  private fun <T : Any> present(value: T?): T = value ?: throw AssertionError("expected a value, got null")

  private var docSeq = 0

  private fun documentsWithMarker(): File =
    File(tmp.newFolder("container-${docSeq++}"), "Documents").apply {
      mkdirs()
      File(this, HOTSWAN_CONTAINER_MARKER_NAME).writeText("")
    }

  /** A routing call that gets past the earlier checks, so the test is about coverage and no-change. */
  private fun route(candidate: IosDeltaCandidate, carried: List<String>): IosDeltaRoute =
    iosDeltaRouteFor(
      candidate = candidate,
      carried = carried,
      delta = File(tmp.root, "delta.dylib"),
      containerPresent = true,
      warmRestartedImage = null,
      build = {
        IosDeltaBuildOutcome(
          delta = File(tmp.root, "built.dylib"),
          producedBytes = 1,
          absence = null,
          staleInput = null,
        )
      },
    )
}
