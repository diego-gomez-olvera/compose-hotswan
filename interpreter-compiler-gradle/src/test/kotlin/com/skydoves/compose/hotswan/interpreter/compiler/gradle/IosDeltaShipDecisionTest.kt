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

import org.gradle.testfixtures.ProjectBuilder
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
 * The delta tier's decision, observed by its consequences on a real task.
 *
 * Source pins can only forbid call-site shapes someone has already imagined (re-deriving `carried` from
 * `modified` one line above the call would turn check ⑤ into `modified ⊆ modified`). So this file asserts
 * none of the text. It drives [HotReloadIosTask.routeAndShipIosReloadDelta], the real shipping member, on
 * a real Gradle task, against a real `Documents` directory with a container marker and a Mach-O, and asks
 * only what an observer outside the process could ask:
 *
 *  - did an image get published into the app's `Documents`?
 *  - did the receipt claim an instant reload?
 *  - did the revert witness gain the keys?
 *
 * A key in `modified` that the delta task's record does not name must produce "no" to all three, however
 * the call site is written. The positive control ships the same edit with a record that names both keys
 * and proves all three go "yes", so the negative assertions cannot pass merely because nothing publishes.
 */
class IosDeltaShipDecisionTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private var responder: Thread? = null

  @Before fun coldDaemon() {
    resetHotReloadDaemonStateForTesting()
  }

  @After fun stopResponder() {
    responder?.interrupt()
    responder?.join(2_000)
    resetHotReloadDaemonStateForTesting()
  }

  // ── a key the record does not name, caught by consequence ────────────────────────────────────

  @Test fun `a key the delta task never named publishes NO image and claims NO reload`() {
    val documents = simulatorDocuments()
    val receipt = draft()

    // The image was built for ScheduleScreen alone; the save also moved CardTag (which the socket would
    // have carried, but the gate refused before it got the chance, so nothing is installed for it either).
    val applied = ship(
      documents = documents,
      receipt = receipt,
      built = record(carried = listOf(SCREEN)),
      modified = listOf(SCREEN, CARD),
    )

    assertFalse("the tier must decline, so the leg falls through to its own fall-back report", applied)
    assertEquals(
      "NOTHING may reach the app's Documents: the device would have installed a body for ScheduleScreen " +
        "and rendered CardTag's old one under a `reloaded instantly`",
      emptyList<String>(),
      publishedDeltas(documents),
    )
    assertEquals("…and no instant outcome may be claimed", ReceiptLegOutcome.UNKNOWN, receipt.outcome)
    assertEquals(0, receipt.acceptedClasses)
    assertEquals(
      "…and the revert witness must not learn about an install that never happened",
      emptySet<String>(),
      readIosInstalledBlocks(documents.absolutePath, IMAGE),
    )
  }

  @Test fun `CONTROL — the same edit ships when the record names BOTH keys, so the assertions above have teeth`() {
    val documents = simulatorDocuments()
    val receipt = draft()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")

    val applied = ship(
      documents = documents,
      receipt = receipt,
      built = record(carried = listOf(SCREEN, CARD)),
      modified = listOf(SCREEN, CARD),
    )

    assertTrue("this is the 88 % case the tier exists for", applied)
    assertEquals("exactly one image, published under a fresh name", 1, publishedDeltas(documents).size)
    assertEquals(ReceiptLegOutcome.INSTANT, receipt.outcome)
    assertEquals("the count is what the EDIT moved", 2, receipt.acceptedClasses)
    assertNull("registry residency is not a rendered screen", receipt.reachedScreen)
    assertEquals(
      "the carried keys enter the revert witness, or the next revert reports `0 update(s)` over this body",
      setOf(SCREEN, CARD),
      readIosInstalledBlocks(documents.absolutePath, IMAGE),
    )
  }

  @Test fun `HONESTY — the receipt's accepted count is what the EDIT moved, never the whole image`() {
    // A developer names a set once in `-PhotswanIosDeltaDecls` and then edits one of them, so `carried`
    // is legitimately wider than the edit. `acceptedClasses` is rendered by the reader as
    // `iOS instant reload (N update(s))`; reporting the image's size would claim updates the source did not
    // make. It is also the one field the delta wire cannot attest at all (`delta-installed` says only
    // "at least one body reached the registry"), which is why `ReceiptLeg.acceptedClasses` documents
    // the socket/delta split instead of calling itself the device's own count on both.
    val documents = simulatorDocuments()
    val receipt = draft()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")

    assertTrue(ship(documents, receipt, record(carried = listOf(SCREEN, CARD)), modified = listOf(SCREEN)))
    assertEquals("what the image holds", 2, receipt.pushedClasses)
    assertEquals("what this save actually moved", 1, receipt.acceptedClasses)
    assertEquals(0, receipt.declinedClasses)
    assertEquals(
      "…and the revert witness still holds the WHOLE image, because both bodies are now installed",
      setOf(SCREEN, CARD),
      readIosInstalledBlocks(documents.absolutePath, IMAGE),
    )
  }

  // ── the lazy build: refusals cost no compile ─────────────────────────────────────────────────

  @Test fun `a save the routing refuses builds NO delta at all — the cost, not just the verdict`() {
    // The delta is built lazily, only after routing accepts it, so a refused save spends no `konanc`
    // time. Driven through the real member on a real task, so it constrains the consequence rather than
    // the text.
    val documents = simulatorDocuments()
    deltaBuilds = 0
    // ⑤: the save moved a declaration the image does not carry.
    assertFalse(ship(documents, draft(), record(carried = listOf(SCREEN)), modified = listOf(SCREEN, CARD)))
    assertEquals("the coverage refusal must refuse without spending a `konanc` second", 0, deltaBuilds)
    assertEquals("…and without publishing anything", emptyList<String>(), publishedDeltas(documents))

    // ④: the image carries a declaration the adapter never made a site for.
    deltaBuilds = 0
    assertFalse(ship(documents, draft(), record(carried = listOf(UNADAPTED)), modified = listOf(UNADAPTED)))
    assertEquals("the renderability refusal must refuse for free too", 0, deltaBuilds)

    // ⑥: the app has warm-restarted onto a framework this host delivered, which the device refuses by
    // name for the rest of the process's life. Seeded exactly as the delivery arm seeds it, because the
    // refusal is deliberately fail-open without that knowledge ("I do not know" may not turn the tier off).
    keepIosWarmRestartedImage(documents.absolutePath, "hotswanreloadmsrd3l3s111")
    deltaBuilds = 0
    assertFalse(
      ship(documents, draft(), record(), modified = listOf(SCREEN), imageId = "0x1@hotswanreloadmsrd3l3s111"),
    )
    assertEquals("the warm-restart refusal must refuse for free too", 0, deltaBuilds)
    assertEquals("…and publish nothing", emptyList<String>(), publishedDeltas(documents))
  }

  @Test fun `a build that produced NOTHING answers null, not a phantom outcome`() {
    // [HotReloadIosTask.buildIosReloadDeltaNow] is the one place a delta enters the routing, so its `null`
    // is freshness witness 1: anything else it can return is an image the routing will believe in.
    //
    // Driven on a real task against a real (empty) cache root, so `buildIosReloadDelta`'s own refusal path
    // runs for real: no cache dylibs, so `iosReloadDeltaRefusal` declines and no `konanc` is ever spawned.
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotswanReloadNothingProbe", HotReloadIosTask::class.java).get()
    val artifact = machO()
    task.deltaFile.set(artifact)
    task.deltaCacheRoot.set(tmp.newFolder("emptyDyncache"))
    task.deltaTargetName.set("iosSimulatorArm64")
    assertNull(
      "a refused build must answer null — the routing has no other way to know it produced nothing",
      task.buildIosReloadDeltaNow(listOf(SCREEN)),
    )
    // ...and with no declarations named it must refuse for that reason and still answer null.
    assertNull(task.buildIosReloadDeltaNow(emptyList()))
    // The lazy holder turns that null into a priced record that names nothing, which is what keeps the
    // stage line honest and check ⑤ fed with an empty carried set rather than a phantom one.
    val lazyBuild = IosLazyDeltaBuild(task::buildIosReloadDeltaNow)
    assertNull(lazyBuild.of(listOf(SCREEN)))
    assertEquals(null, lazyBuild.record?.producedBytes)
    assertEquals(emptyList<String>(), lazyBuild.record?.installedDecls)
  }

  @Test fun `the routed set is the COMPILE's, never the candidate's`() {
    // `carried` is an argument of the routing, and passing `carried = candidate.modified` would make ⑤
    // compare `modified ⊆ modified` (always true) and ship whatever the image holds. Caught by
    // consequence: the task's own property names one declaration, the save moved two, and nothing may be
    // published or built.
    val documents = simulatorDocuments()
    deltaBuilds = 0
    val receipt = draft()
    assertFalse(
      "a key the compile was never told to carry may not ship",
      ship(documents, receipt, record(carried = listOf(SCREEN)), modified = listOf(SCREEN, CARD)),
    )
    assertEquals(emptyList<String>(), publishedDeltas(documents))
    assertEquals(ReceiptLegOutcome.UNKNOWN, receipt.outcome)
    assertEquals(0, deltaBuilds)
    assertEquals(
      "…and nothing reached the revert witness either",
      emptySet<String>(),
      readIosInstalledBlocks(documents.absolutePath, IMAGE),
    )

    // The positive control, so the negatives above cannot pass merely because nothing ever ships: the same
    // save with the compile told to carry both keys goes all the way through.
    answerNextDeltaWith(documents, "delta-installed $IMAGE 2")
    deltaBuilds = 0
    assertTrue(ship(documents, draft(), record(carried = listOf(SCREEN, CARD)), modified = listOf(SCREEN, CARD)))
    assertEquals("the ship path builds exactly once", 1, deltaBuilds)
    assertEquals(
      "…and it compiled exactly the set the coverage check ran against",
      listOf(SCREEN, CARD),
      deltaBuiltFor,
    )
  }

  // ── a warm-restarted process costs one ack, not one per save ─────────────────────────────────

  @Test fun `delta-superseded is learned once, and the NEXT save refuses before publishing`() {
    // `HotSwanReloadContainer` latches `warmRestarted` on the first embed and `HotSwanDeltaPoll` then
    // answers `delta-superseded` to every delta for the rest of the process's life, so the host must not
    // re-publish and re-wait for an ack on every save before the full reload runs anyway.
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-superseded $IMAGE 1")

    val first = ship(documents = documents, receipt = draft(), built = record(), modified = listOf(SCREEN))
    assertFalse("a superseded app cannot host a delta", first)
    assertEquals("…but the host had to publish once to find out", 1, publishedDeltas(documents).size)
    assertNotNull(
      "…and it must REMEMBER, keyed by the image that is answering",
      iosWarmRestartedImageOrNull(documents.absolutePath, IMAGE),
    )

    // Save 2: same process, same image. Nothing may be published and nothing may be waited for.
    publishedDeltas(documents).forEach { File(documents, it).delete() }
    val receipt = draft()
    val second = ship(documents = documents, receipt = receipt, built = record(), modified = listOf(SCREEN))
    assertFalse(second)
    assertEquals(
      "the second save spends no push and no ack at all",
      emptyList<String>(),
      publishedDeltas(documents),
    )
    assertEquals(ReceiptLegOutcome.UNKNOWN, receipt.outcome)

    // ...and a relaunched app is a different image, so the tier comes straight back.
    assertNull(
      "a relaunch puts the app's own base image back in front, which this host never delivered",
      iosWarmRestartedImageOrNull(documents.absolutePath, "0xfeed@Example.debug.dylib"),
    )
  }

  @Test fun `the framework delivery teaches it too, which is what stops the memo going stale every save`() {
    // The ack-only memo is not enough: after a supersession every save takes the full leg, each full leg
    // delivers a new framework under a new name, and the port file then names an image the memo has never
    // seen, so an ack-only memo would miss on every single save. The
    // delivery is therefore the primary writer: it records the `<base>` the swapped-in image reports as its
    // own Mach-O, at the moment the container's `consumed` proves the embed happened.
    val documents = simulatorDocuments()
    keepIosWarmRestartedImage(documents.absolutePath, "hotswanreloadrev1")

    assertNotNull(
      "the port file's `0x<hash>@<mach-o name>` must match a delivery recorded by name alone",
      iosWarmRestartedImageOrNull(documents.absolutePath, "0x33d540d0@hotswanreloadrev1"),
    )
    assertNull(
      "a DIFFERENT delivered framework is a different image and must not match",
      iosWarmRestartedImageOrNull(documents.absolutePath, "0x33d540d0@hotswanreloadrev2"),
    )
    assertNull("and an app that publishes no image cannot be asked", iosWarmRestartedImageOrNull(documents.absolutePath, null))

    val receipt = draft()
    assertFalse(ship(documents = documents, receipt = receipt, built = record(), modified = listOf(SCREEN), imageId = "0x1@hotswanreloadrev1"))
    assertEquals(
      "…so no image is published for an app the host itself warm-restarted",
      emptyList<String>(),
      publishedDeltas(documents),
    )
    assertEquals(ReceiptLegOutcome.UNKNOWN, receipt.outcome)
  }

  // ── the wiring the delivery half rests on ────────────────────────────────────────────────────

  @Test fun `the delivery records the warm restart at the PROVEN-CONSUMED point and nowhere else`() {
    // `consumed` is written by the container immediately after the embed that latches `warmRestarted`, so
    // it is the warm restart. Recording it anywhere weaker (a delivery that was merely copied) would refuse
    // the tier for an app that never loaded anything.
    val code = taskCode()
    assertEquals(
      "one writer on the delivery path",
      1,
      Regex(Regex.escape("keepIosWarmRestartedImage(documents.absolutePath, base)")).findAll(code).count(),
    )
    val flat = code.replace(Regex("""\s+"""), " ")
    assertTrue(
      "…inside the proven-consumed branch, next to the container memo's own re-issue",
      flat.contains("if (proof is IosDeliveryProof.Consumed) { containerProvenLive() keepIosWarmRestartedImage("),
    )
    // The ack half is a fact about the device, so it may only fire on the device's own token. The push
    // also carries whether the container announced that it had taken the delta ([IosDeltaPush.taken]),
    // so the traversal goes through `.ack`, but the trigger is still the one verdict and nothing else.
    assertTrue(
      "the ack writer must key off SUPERSEDED and nothing else",
      flat.contains("published.getOrNull()?.ack?.takeIf { it.verdict == IosDeltaVerdict.SUPERSEDED }?.let { keepIosWarmRestartedImage(documents.absolutePath, imageId) }"),
    )
    assertEquals(
      "…and it stays the ONLY writer on the ack path, so the notice cannot grow into a second one",
      1,
      Regex(Regex.escape("keepIosWarmRestartedImage(documents.absolutePath, imageId)")).findAll(code).count(),
    )
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  /** A real task, so the production member under test is reached through its real properties. */
  private fun ship(
    documents: File,
    receipt: ReloadReceiptLegDraft,
    built: IosDeltaStageRecord?,
    modified: List<String>,
    imageId: String? = IMAGE,
    /** What the device's `0x1D` ledger answers after the delta is installed. Null = an older/silent app. */
    health: IosReloadHealth? = null,
    /** What the device answers the `0x1F` render confirm with, or null for "no answer". */
    renderConfirm: IosRenderConfirm? = null,
    /**
     * The device's `0x13` install counter, answered in order: once before the publish and once after.
     * Empty (the default) models a runtime that does not answer the frame, i.e. no session record.
     * Injected rather than polled because the fixture's port file names a real port number that a live
     * HotSwan app on this machine could be holding.
     */
    installCounts: List<Long> = emptyList(),
    /** `declKey -> fp`, the source the carried bodies were compiled from. */
    fingerprints: Map<String, String> = emptyMap(),
    /** Injectable so a test can read back which stages this ship attributed its wall to. */
    stages: IosStageClock = IosStageClock(),
    /**
     * Run inside the injected `0x1F` ask, so a test can model a device that takes real time to answer.
     * The default keeps every existing caller's confirm instantaneous.
     */
    onRenderConfirm: () -> Unit = {},
    /** Installs an earlier reload made that this save reverted, and the literal keys of their files. */
    staleInstalls: List<String> = emptyList(),
    staleLiteralKeys: List<String> = emptyList(),
    /** The `0x23` answer; a test that names no stale install never reaches it. */
    uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome = { _, _, _, _ -> error("no uninstall expected") },
  ): Boolean {
    val counts = ArrayDeque(installCounts)
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotswanReloadProbe", HotReloadIosTask::class.java).get()
    val artifact = machO()
    task.deltaFile.set(artifact)
    // A real freshness input, older than the artifact, so the ordering witness runs for real rather than
    // over an empty collection.
    task.deltaFreshnessInputs.from(klib())
    // The carried set arrives on the task's own property (the compile's `deltaInstallDecls`) and never
    // from the candidate. That independence is what check ⑤ rests on, and this fixture keeps it: the
    // `modified` set below is a separate argument that the production code has no way of reading from here.
    task.deltaInstallDecls.set(built?.installedDecls ?: emptyList())
    return task.routeAndShipIosReloadDelta(
      push = OpStreamPushResult.NotApplicable(
        reason = "edited composable is not instant-reloadable",
        deltaCandidate = IosDeltaCandidate(
          modified = modified,
          added = emptyList(),
          removed = emptyList(),
          adapterEligible = setOf(SCREEN, CARD),
          fingerprints = fingerprints,
          staleInstalls = staleInstalls,
          staleLiteralKeys = staleLiteralKeys,
        ),
      ),
      deltaRenderConfirm = {
        onRenderConfirm()
        renderConfirm
      },
      documents = documents,
      base = "hotswanfast",
      udidValue = "SIM-A",
      bundleValue = "com.example.app",
      // The lazy build. Counted, because "the routing refused" and "the routing refused without spending
      // `konanc` seconds" are two different claims and only the second is the reason this shape exists.
      deltaBuild = { asked ->
        deltaBuilds++
        deltaBuiltFor = asked
        built?.producedBytes?.let { bytes ->
          IosDeltaBuildOutcome(delta = artifact, producedBytes = bytes, absence = null, staleInput = null)
        }
      },
      receipt = receipt,
      stages = stages,
      imageId = imageId,
      reloadHealth = { health },
      installedBlocks = { counts.removeFirstOrNull()?.let { IosInstalledBlocks(it, distinctKeys = 1) } },
      uninstall = uninstall,
    )
  }

  // ── a save that reverts one install and edits another ───────────────────────────────────────

  @Test fun `the reverted install goes back on the device first, then the delta ships`() {
    // A save that reverts an earlier delta's install and edits another body must not fall to the full
    // reload, whose warm restart would send the next save to the full reload too.
    val documents = simulatorDocuments()
    keepIosInstalledBlocks(documents.absolutePath, IMAGE, setOf(CARD))
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val asked = ArrayList<Pair<List<Int>, List<String>>>()
    var publishedWhenAsked: List<String>? = null
    val applied = ship(
      documents = documents,
      receipt = draft(),
      built = record(carried = listOf(SCREEN)),
      modified = listOf(SCREEN),
      staleInstalls = listOf(CARD),
      staleLiteralKeys = listOf("Card.kt:120"),
      uninstall = { _, _, keys, literals ->
        publishedWhenAsked = publishedDeltas(documents)
        asked += keys.toList() to literals
        IosUninstallOutcome.Done(IMAGE, uninstalled = keys.toList(), discarded = emptyList(), live = emptyList(), literalsDropped = 1)
      },
    )
    assertTrue("the save rides the delta instead of the full reload", applied)
    assertEquals("the reverted key, with its file's literal patches", listOf(listOf(declKeyToFunKey(CARD)) to listOf("Card.kt:120")), asked)
    assertEquals("it went back BEFORE the image went out", emptyList<String>(), publishedWhenAsked)
    assertEquals("…and then the image went out", 1, publishedDeltas(documents).size)
    assertFalse("the dropped block leaves the record", CARD in readIosInstalledBlocks(documents.absolutePath, IMAGE))
  }

  @Test fun `a revert the device does not settle ships nothing, so the full reload runs`() {
    val documents = simulatorDocuments()
    for (answer in listOf<IosUninstallOutcome>(
      IosUninstallOutcome.Done(IMAGE, uninstalled = emptyList(), discarded = emptyList(), live = listOf(declKeyToFunKey(CARD))),
      IosUninstallOutcome.Refused("busy"),
      IosUninstallOutcome.NoAnswer("silence"),
    )) {
      deltaBuilds = 0
      val receipt = draft()
      val applied = ship(
        documents = documents,
        receipt = receipt,
        built = record(carried = listOf(SCREEN)),
        modified = listOf(SCREEN),
        staleInstalls = listOf(CARD),
        uninstall = { _, _, _, _ -> answer },
      )
      assertFalse("$answer", applied)
      assertEquals("$answer: nothing may reach the app", emptyList<String>(), publishedDeltas(documents))
      assertEquals(ReceiptLegOutcome.UNKNOWN, receipt.outcome)
    }
  }

  // ── the session record this ship leaves behind, and why it is not the ack that licenses it ──────

  @Test fun `a ship the device counted in FULL records what it installed, and at which source`() {
    // Without this, the next save's delta still has to carry these keys (they stay `modified` until a
    // full reload promotes the baseline) and the session's second save becomes a full leg.
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).setLastModified(1_700_000_000_000L)

    assertTrue(
      ship(
        documents = documents,
        receipt = draft(),
        built = record(carried = listOf(SCREEN, CARD)),
        modified = listOf(SCREEN, CARD),
        health = IosReloadHealth(containedCount = 0, revertedCount = 4, imageId = IMAGE),
        installCounts = listOf(7L, 9L), // two carried, two accepted
        fingerprints = mapOf(SCREEN to "fp-s1", CARD to "fp-c1"),
      ),
    )
    val session = readIosSessionInstalls(documents.absolutePath)
      ?: error("a ship the device counted in full must leave a session record")
    assertEquals(mapOf(SCREEN to "fp-s1", CARD to "fp-c1"), session.fingerprints)
    assertEquals("anchored to this app launch", 1_700_000_000_000L, session.containerStamp)
    assertEquals("…and to the ledger reading the next save asks against", 4L, session.revertedCount)
  }

  @Test fun `a ship the device did NOT count in full records NOTHING, however green the ack`() {
    // `delta-installed` is a threshold, not a total: `HotSwanBlocks.installNative` can refuse an
    // individual key (the native path off, a value-parameter count past its ceiling) and the entry still
    // returns a non-zero count. Recording a refused key as "already live" is a stale screen on the next
    // save, so the counter's own delta, not the ack, is what licenses the record.
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).setLastModified(1_700_000_000_000L)

    assertTrue(
      "the leg still succeeds — the device did install something, and the ack is honest about that",
      ship(
        documents = documents,
        receipt = draft(),
        built = record(carried = listOf(SCREEN, CARD)),
        modified = listOf(SCREEN, CARD),
        health = IosReloadHealth(containedCount = 0, imageId = IMAGE),
        installCounts = listOf(7L, 8L), // two carried, one accepted
        fingerprints = mapOf(SCREEN to "fp-s1", CARD to "fp-c1"),
      ),
    )
    assertNull(
      "…but nothing here may tell a later save it need not carry these again",
      readIosSessionInstalls(documents.absolutePath),
    )
    assertEquals(
      "the REFUSAL witness is untouched — it over-records on purpose, and that direction is safe",
      setOf(SCREEN, CARD),
      readIosInstalledBlocks(documents.absolutePath, IMAGE),
    )
  }

  @Test fun `a silent ledger records nothing, because a revert would then be invisible`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    File(documents, HOTSWAN_CONTAINER_MARKER_NAME).setLastModified(1_700_000_000_000L)

    assertTrue(
      ship(
        documents = documents,
        receipt = draft(),
        built = record(carried = listOf(SCREEN)),
        modified = listOf(SCREEN),
        health = null, // an older runtime, or one that did not answer
        installCounts = listOf(7L, 8L),
        fingerprints = mapOf(SCREEN to "fp-s1"),
      ),
    )
    assertNull(readIosSessionInstalls(documents.absolutePath))
  }

  // ── the health-ledger fold ────────────────────────────────────────────────────────────────────────
  //
  // A delta can install and still crash on render, with the crash backstop containing a reload-attributed
  // exception. The delta arm folds in the device's health ledger, as the socket arm does, so it does not
  // report "applied" when the device knows otherwise.

  @Test
  fun `a REVERTED ledger makes the delta arm report failure, so the save falls back to the full reload`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val now = System.currentTimeMillis()
    val applied = ship(
      documents = documents,
      receipt = draft(),
      built = record(),
      modified = listOf(SCREEN),
      health = IosReloadHealth(revertedCount = 1, lastRevertedAtUnixMs = now + 60_000, lastRevertedKey = SCREEN),
    )
    assertFalse(
      "the device threw the install away — reporting success would be the worst available answer, and " +
        "`false` is what routes this save to the full reload the message names",
      applied,
    )
  }

  private fun shipToStoppedComposition(containedAt: Long): Boolean {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    return ship(
      documents = documents,
      receipt = draft(),
      built = record(),
      modified = listOf(SCREEN),
      health = IosReloadHealth(
        containedCount = 1,
        lastContainedAtUnixMs = containedAt,
        lastContainedKey = "IllegalStateException",
        runningRecomposers = 0,
      ),
    )
  }

  @Test
  fun `a composition that stopped before this delta sends the save to the full reload`() {
    assertFalse(
      "nothing this delta installed can reach the screen, and the full reload restarts the composition",
      shipToStoppedComposition(containedAt = System.currentTimeMillis() - 60_000),
    )
  }

  @Test
  fun `a composition this delta's own throw stopped keeps the save, which says what to fix`() {
    assertTrue(
      "a full reload would run the same throw again, so the save stands",
      shipToStoppedComposition(containedAt = System.currentTimeMillis() + 60_000),
    )
    // ...and the receipt carries it, so the IDE shows the save amber, not a plain green over a frozen screen.
    val route = taskSource().substringAfter("internal fun routeAndShipIosReloadDelta(")
    val caveatAt = route.indexOf("val deltaRenderCaveat = listOfNotNull(stopped?.message, renderCaveat)")
    assertTrue("the stop is folded into the render caveat", caveatAt > 0)
    assertTrue(route.indexOf("renderCaveat = deltaRenderCaveat,", caveatAt) > caveatAt)
  }

  @Test
  fun `a CONTAINED ledger still reports the install, because the registry really does hold it`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val now = System.currentTimeMillis()
    assertTrue(
      "a contained crash is the user's own code throwing on a path that IS live; a full reload would not " +
        "undo it, so this stays a success — with the containment named beside it",
      ship(
        documents = documents,
        receipt = draft(),
        built = record(),
        modified = listOf(SCREEN),
        health = IosReloadHealth(containedCount = 1, lastContainedAtUnixMs = now + 60_000, lastContainedKey = SCREEN),
      ),
    )
    // The assertion above is true for a silent ledger too, so on its own it proves nothing about the
    // containment being reported. The distinguishing signal is a log line, so the wiring is pinned at the
    // source (the same technique the sibling routing test uses), and `iosHealthVerdict`'s own tests
    // already pin that a Contained verdict carries the sentence.
    val arm = taskSource().substringAfter("internal fun routeAndShipIosReloadDelta(")
    val successAt = arm.indexOf("applied by the reload delta")
    val noteAt = arm.indexOf("IosHealthVerdict.Contained)?.let")
    assertTrue("the success line must still exist", successAt > 0)
    assertTrue("the containment note must be emitted", noteAt > 0)
    assertTrue(
      "…and AFTER the success line: the install is real, so this is a note beside a green, not instead " +
        "of one",
      noteAt > successAt,
    )
  }

  @Test
  fun `the ledger read this route makes by default is the delta route's own, not the socket arm's`() {
    // The poll's timing is pinned in IosReloadHealthPollTest; this pins that the route reaches it by default, since
    // every test above injects its own reader and none of them would notice the default going back.
    val signature = taskSource()
      .substringAfter("internal fun routeAndShipIosReloadDelta(")
      .substringBefore("): Boolean {")
    assertTrue(signature.contains("reloadHealth: (Int) -> IosReloadHealth? = ::pollIosDeltaReloadHealth,"))
  }

  @Test
  fun `both arms hand their ledger read to the late-containment note, and the delta arm says it on both outcomes`() {
    val code = taskSource()
    val arm = code.substringAfter("internal fun routeAndShipIosReloadDelta(").substringBefore("\ninternal fun ")
    val takeAt = arm.indexOf("takeIosLateContainmentNote(documents, read.health, shippedAtUnixMs)")
    assertTrue(
      "the delta arm must take the note from its own read",
      takeAt > 0 && takeAt > arm.indexOf("iosDeltaLedgerVerdict("),
    )
    val revertAt = arm.indexOf("ledger is IosHealthVerdict.Reverted")
    val successAt = arm.indexOf("applied by the reload delta", revertAt)
    assertTrue(
      "...and print it on the revert path and after the success line",
      arm.indexOf("lateContainment?.let", revertAt) in revertAt until successAt &&
        arm.indexOf("lateContainment?.let", successAt) > successAt,
    )
    val socket = code.substringAfter("internal fun pushOpStreamReloadOverSocket(")
    val readAt = socket.indexOf("reloadHealth(port, ledgerSettleMs) } }.getOrNull()")
    assertTrue(
      "the socket arm must take it from its read too",
      readAt > 0 &&
        socket.indexOf("takeIosLateContainmentNote(documents, health, sentAtUnixMs)") in readAt until readAt + 300,
    )
  }

  @Test
  fun `a landed delta names each carried file with the hash its compile read`() {
    val keys = tmp.newFolder("literal-keys")
    fun manifest(name: String, source: String, hash: String) =
      File(keys, name).writeText("# HotSwan v2 literal key manifest\nversion: 1\nsource: $source\nsourceHash: $hash\ncount: 0\n")
    manifest("A.kt-1.keys", "/p/A.kt", "aaa")
    manifest("B.kt-1.keys", "/p/B.kt", "bbb")
    manifest("B.kt-2.keys", "/p/B.kt", "ccc") // two compiles of B: which one ran is not known
    val sourceOf = mapOf("demo.A()" to "/p/A.kt", "demo.A2()" to "/p/A.kt", "demo.B()" to "/p/B.kt")
    assertEquals(
      listOf("hotswan-compiled: aaa /p/A.kt", "hotswan-compiled: - /p/B.kt", "hotswan-compiled: - *"),
      iosCompiledSourceLines(listOf("demo.B()", "demo.A()", "demo.A2()", "demo.Z()"), sourceOf, listOf(keys)),
    )
    assertEquals(emptyList<String>(), iosCompiledSourceLines(emptyList(), sourceOf, listOf(keys)))
    val code = taskSource()
    val arm = code.substringAfter("internal fun routeAndShipIosReloadDelta(").substringBefore("\ninternal fun ")
    val printedAt = arm.indexOf("iosCompiledSourceLines(ship.carried, candidate?.sourceOf.orEmpty(), candidate?.literalKeyDirs.orEmpty())")
    assertTrue("printed after the success note", printedAt > arm.indexOf("applied by the reload delta"))
    assertTrue("from the push's manifests", code.contains("sourceOf = declsPerManifest.flatten().mapNotNull { d -> d.source?.let { d.key to it } }.toMap(),"))
  }

  /** `HotReloadIosTask.kt`, for the wiring assertions above. */
  private fun taskSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "interpreter-compiler-gradle/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt")
          .takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    error("HotReloadIosTask.kt not found from ${System.getProperty("user.dir")}")
  }

  @Test
  fun `THE CONTROL — a silent ledger leaves the delta outcome byte-identical to a reload without a ledger read`() {
    // Without this, the two assertions above could be passing because any health argument changes the
    // outcome, and an app too old to answer 0x1D would have started failing its deltas.
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    assertTrue(
      "no ledger answer means `this leg cannot tell`, which must never turn an install into a failure",
      ship(documents = documents, receipt = draft(), built = record(), modified = listOf(SCREEN), health = null),
    )

    // The outcome is unchanged by a silent ledger, and that is what the assertion above pins. The arm
    // must still say that it could not read the ledger, so an unreachable device and a device that
    // answered "nothing happened" do not print the same confident line. Pinned at the source, the same
    // way the containment note above is.
    val arm = taskSource().substringAfter("internal fun routeAndShipIosReloadDelta(")
    val successAt = arm.indexOf("applied by the reload delta")
    val darkAt = arm.indexOf("IosHealthVerdict.Silent)?.let")
    assertTrue("the unreadable-ledger note must be emitted", darkAt > 0)
    assertTrue(
      "…and AFTER the success line: the install is real and only a POSITIVE report may downgrade it, so " +
        "this is a note beside a green, not instead of one",
      darkAt > successAt,
    )
    assertTrue(
      "…and it must say that nothing CONFIRMED the install, which is the whole point of separating " +
        "`Silent` from `Clean`",
      arm.substring(darkAt).take(600).contains("nothing on the device has confirmed it"),
    )
  }

  @Test
  fun `a ledger report from BEFORE this delta was shipped is not attributed to it`() {
    // The lower bound is the moment the delta is published. A containment from an earlier reload sitting
    // in the ledger must not make this save report a crash it had nothing to do with.
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val longAgo = System.currentTimeMillis() - 600_000
    assertTrue(
      ship(
        documents = documents,
        receipt = draft(),
        built = record(),
        modified = listOf(SCREEN),
        health = IosReloadHealth(
          containedCount = 3,
          lastContainedAtUnixMs = longAgo,
          revertedCount = 2,
          lastRevertedAtUnixMs = longAgo,
        ),
      ),
    )
  }

  /** How many times the routing asked for a `konanc` build during the last [ship]. */
  private var deltaBuilds: Int = 0

  /** What it asked the builder to carry, never the candidate's own set. */
  private var deltaBuiltFor: List<String>? = null

  private fun record(carried: List<String> = listOf(SCREEN)) = IosDeltaStageRecord(2437, 107_072, carried)

  // ── the delta arm's `reachedScreen` comes from a device render confirm ────────────────────────
  //
  // The delta line's count is a host number (what routing proved the image is entitled to change) and
  // the ack is a >=1 threshold, so "6 declaration(s)" could mean the device installed one and rendered
  // none. HotSwanDeltaPoll opens a render window around its installs, so the delta arm asks the same
  // `0x1F` render confirm the socket tier uses.

  @Test fun `a delta whose composition re-ran reports a rendered count, not just a host count`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val receipt = draft()
    ship(
      documents = documents,
      receipt = receipt,
      built = record(carried = listOf(SCREEN, CARD)),
      modified = listOf(SCREEN, CARD),
      renderConfirm = IosRenderConfirm(
        generation = 1_000_000_001L,
        settled = true,
        installedKeys = 2,
        gateArmedKeys = 2,
        gateConsumedKeys = 2,
      ),
    )
    val leg = receipt.build()
    assertEquals("every installed key armed a gate and every gate was consumed", true, leg.reachedScreen)
    assertEquals("…and the DEVICE's count rides its own field", 2, leg.renderedClasses)
  }

  @Test fun `a delta the device cannot answer for leaves the fields blank rather than guessing`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    val receipt = draft()
    ship(
      documents = documents,
      receipt = receipt,
      built = record(carried = listOf(SCREEN, CARD)),
      modified = listOf(SCREEN, CARD),
      renderConfirm = null,
    )
    val leg = receipt.build()
    assertNull("an older runtime or unreachable port must read as UNKNOWN, never false", leg.reachedScreen)
    assertNull("and must not invent a rendered count", leg.renderedClasses)
  }

  // ── the delta confirm's own wall time ────────────────────────────────────────────────────────────
  //
  // The delta confirm is the same blocking `0x1F` ask as the socket arm's, with the same
  // `IOS_RENDER_CONFIRM_WAIT_MS = 1_500` ceiling, and must be timed under its own stage; an untimed term
  // is silently attributed to `task=`. Pinned by making the device take a measurable time to answer:
  // only the confirm advances this clock, so a number under any other key cannot produce it.

  @Test fun `the DELTA render confirm is timed, so its blocking wait cannot hide inside the task bracket`() {
    val documents = simulatorDocuments()
    answerNextDeltaWith(documents, "delta-installed $IMAGE 1")
    var now = 0L
    val clock = IosStageClock(nanoTime = { now })
    ship(
      documents = documents,
      receipt = draft(),
      built = record(carried = listOf(SCREEN, CARD)),
      modified = listOf(SCREEN, CARD),
      renderConfirm = IosRenderConfirm(
        generation = 1_000_000_001L,
        settled = true,
        installedKeys = 2,
        gateArmedKeys = 2,
        gateConsumedKeys = 2,
      ),
      stages = clock,
      // The device answering at its ceiling: the case worth pricing, since the happy path is ~0 and a
      // term that is only ever ~0 in a test is a term whose absence no test would have caught.
      onRenderConfirm = { now += 1_500_000_000L },
    )
    assertEquals(
      "the delta arm's 0x1F wait must land under its own stage key, not unnamed inside task=",
      1_500L,
      clock.millis(IosStage.CONFIRM),
    )
  }

  private fun draft() = ReloadReceiptLegDraft(ReceiptLegKind.IOS, ":app:shared:hotswanReloadIosSimulatorArm64Fast")

  /** `<container>/Documents` with the container marker the routing requires. */
  private fun simulatorDocuments(): File = tmp.newFolder("container", "Documents").apply {
    File(this, HOTSWAN_CONTAINER_MARKER_NAME).writeText("")
    // The ledger read resolves its port from the app's own port file, exactly as the socket arm does.
    // Without it every ledger verdict is `Silent` and the fold below could never be exercised.
    File(this, HOTSWAN_PORT_FILE_NAME).writeText("8601\n")
  }

  /**
   * What the device would see: the same selection `HotSwanDeltaPoll.newestUnjudged` makes, dot-prefixed
   * staging siblings excluded, because a `.stg_...` file is by construction not a candidate.
   */
  private fun publishedDeltas(documents: File): List<String> = documents.list().orEmpty()
    .filter { it.endsWith(IOS_DELTA_FILE_SUFFIX) && !it.startsWith(".") }
    .sorted()

  /**
   * Play the container's one-second timer: wait for the image to arrive, then write [verdict].
   *
   * Without it the ack wait runs to [IOS_DELTA_ACK_TIMEOUT_MS] and the happy path could only ever be
   * observed as a timeout, i.e. the control would prove the publish and nothing after it.
   */
  private fun answerNextDeltaWith(documents: File, verdict: String) {
    val ack = File(documents, HOTSWAN_DELTA_ACK_NAME)
    responder = Thread {
      runCatching {
        val deadline = System.currentTimeMillis() + IOS_DELTA_ACK_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
          if (publishedDeltas(documents).isNotEmpty()) {
            ack.writeText(verdict)
            return@Thread
          }
          Thread.sleep(20)
        }
      }
    }.apply {
      isDaemon = true
      start()
    }
  }

  private fun machO(): File = File(tmp.newFolder(), "hotswan-reload-delta.dylib").apply {
    writeBytes(byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(), 0, 0, 0, 0))
  }

  private fun klib(): File = tmp.newFolder().apply {
    File(this, "shared.klib").apply {
      writeBytes(ByteArray(8))
      setLastModified(System.currentTimeMillis() - 60_000)
    }
    setLastModified(System.currentTimeMillis() - 60_000)
  }

  /** The task's code, comments stripped, so a KDoc describing the wiring cannot stand in for it. */
  private fun taskCode(): String = buildString {
    val file = repoFile(
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
        "gradle/HotReloadIosTask.kt",
    )
    for (raw in file.readLines()) {
      val trimmed = raw.trimStart()
      if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
      val slash = raw.indexOf("//")
      append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
      append('\n')
    }
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      File(dir, relative.substringAfter('/')).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    error("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }

  private companion object {
    const val SCREEN = "com.example.app.ScheduleScreen(androidx.compose.ui.Modifier,kotlin.Function0)"
    const val CARD = "com.example.app.CardTag(kotlin.String)"

    /** A key the reload adapter never turned into a `blockFor` site, so ④ has something to refuse. */
    const val UNADAPTED = "com.example.app.rememberMapState(kotlin.String)"

    /** The port file's own shape: `0x<identity hash>@<mach-o file name>`, as a device writes it. */
    const val IMAGE = "0x33d540d0@Example.debug.dylib"
  }
}
