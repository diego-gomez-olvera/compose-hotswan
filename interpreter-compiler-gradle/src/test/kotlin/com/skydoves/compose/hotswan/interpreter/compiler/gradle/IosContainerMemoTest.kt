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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The `xcrun simctl get_app_container` memo, which saves a process spawn per reload for a path that moves
 * only when the app is reinstalled. These tests pin the rules that keep it from returning a wrong answer:
 *
 *  - it is consumed by the attempt that reads it and re-issued only from a proof point, so no exit path
 *    (including a thrown one) has to remember to evict;
 *  - a hit must still find `<path>/Documents` on disk, which is what a reinstall removes;
 *  - it expires [IOS_APP_CONTAINER_MEMO_TTL_MS] after the spawn that produced it, and a proof does not
 *    extend that;
 *  - a container whose port file names no image is never admitted, because the downstream identity check
 *    fails open on such a file.
 *
 * The spawn also answered "is this simulator still running", so a memo hit whose app answers with silence
 * re-asks it ([iosMemoNeedsStateQuestion]), while the ordinary fall-back does not.
 *
 * The daemon state is a JVM static (see [resetHotReloadDaemonStateForTesting]), so every test starts from
 * the cold state of a fresh Gradle daemon; without the reset one class's leftovers become another's fixture.
 */
class IosContainerMemoTest {

  @get:Rule val tmp = TemporaryFolder()

  @Before fun coldDaemon() {
    resetHotReloadDaemonStateForTesting()
  }

  private val udid = "0F0F0F0F-0000-4000-8000-000000000001"
  private val bundle = "com.example.app.ios"
  private val path = "/Users/x/Devices/$udid/data/Containers/Data/Application/896DF376"
  private val now = 1_760_000_000_000L

  /** Admission's on-disk half stubbed out, so a decision test never depends on a filesystem. */
  private val live: (String) -> Boolean = { true }
  private val gone: (String) -> Boolean = { false }

  /** ...and admission's identity half, stubbed for the same reason. */
  private val named: (String) -> Boolean = { true }
  private val anonymous: (String) -> Boolean = { false }

  /** A real port file of an app that publishes its image identity. */
  private val identifiedPortFile = "8601\nimage=0x33d540d0@hotswanreloadmsrd3l3s5\n"

  /** ...and the common shape of a port file without an identity: a port and nothing else. */
  private val anonymousPortFile = "8601"

  // ── the win: a second Gradle invocation answers without a spawn ──────────────────────────────────

  @Test fun `a cold daemon remembers nothing, so the first reload spawns simctl`() {
    assertNull(
      "with no memo the caller must fall through to `get_app_container` — a hit here would be an answer " +
        "invented from nothing",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  @Test fun `a proven container is replayed by the next Gradle invocation`() {
    // Reload 1: one spawn, then the app proved it answered through the path.
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)

    // Reload 2 is its own Gradle invocation but the same daemon, so it answers without a spawn.
    val hit = takeIosAppContainerMemo(udid, bundle, nowMs = now + 1_000, containerIsLive = live)

    assertEquals(path, hit?.path)
    assertEquals(
      "the spawn's own wall clock must ride along, or the TTL below has nothing to measure from",
      now,
      hit?.spawnedAtUnixMs,
    )
  }

  @Test fun `one simulator's container is never handed to another, nor one bundle's to another`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)

    assertNull(
      "a sibling simulator has its own container; answering with this one would deliver into the wrong app",
      takeIosAppContainerMemo("OTHER-UDID", bundle, nowMs = now, containerIsLive = live),
    )
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    assertNull(
      "a different bundle id on the same simulator is a different container",
      takeIosAppContainerMemo(udid, "com.other.app", nowMs = now, containerIsLive = live),
    )
  }

  // ── the discipline: consumed by the attempt, re-issued only by proof ─────────────────────────────

  @Test fun `the memo is CONSUMED by the attempt that reads it`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)

    assertEquals(path, takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live)?.path)
    assertNull(
      "THE invalidate-on-failure rule: a reload that read the memo and then proved nothing — a refused " +
        "fast path, an unproven delivery, a thrown exception — must leave nothing behind, so the next " +
        "reload re-spawns `simctl`. A `get` here instead of a `take` would let a stale path answer forever",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  @Test fun `a proof re-issues the SAME entry rather than a fresher one`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    val hit = takeIosAppContainerMemo(udid, bundle, nowMs = now + 5_000, containerIsLive = live)!!

    // What the reload does at a proof point: hand the carried stamp back, never `System.currentTimeMillis()`.
    keepIosAppContainerMemo(udid, bundle, hit.path, hit.spawnedAtUnixMs, namesImage = named)

    assertNull(
      "a proof must not extend the window: an endless chain of instant reloads would otherwise keep a " +
        "path alive for a whole session, and the TTL's job is to bound exactly that",
      takeIosAppContainerMemo(
        udid,
        bundle,
        nowMs = now + IOS_APP_CONTAINER_MEMO_TTL_MS + 1,
        containerIsLive = live,
      ),
    )
  }

  @Test fun `a blank path is never remembered`() {
    keepIosAppContainerMemo(udid, bundle, "", spawnedAtUnixMs = now, namesImage = named)
    assertNull(
      "a failed lookup answers with an empty string; remembering it would make every later reload " +
        "resolve `/Documents` at the filesystem root",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  // ── fail closed: the two admission tests ────────────────────────────────────────────────────────

  @Test fun `a container whose Documents directory is gone is refused`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)

    assertNull(
      "`simctl uninstall` deletes the data container, and a reinstall mints a new UUID — the one event " +
        "that actually moves this path. A hit that skipped the on-disk check would push into a directory " +
        "no app is reading",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = gone),
    )
    assertNull(
      "and a refused hit must not stay behind for the next reload to trip over either",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  @Test fun `an entry older than the TTL is refused, and so is one from the future`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    assertNotNullPath(
      takeIosAppContainerMemo(
        udid,
        bundle,
        nowMs = now + IOS_APP_CONTAINER_MEMO_TTL_MS,
        containerIsLive = live,
      ),
    )

    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    assertNull(
      "one millisecond past the window is outside it — the residual the on-disk check cannot see " +
        "(a lingering directory) is bounded in seconds, not for a session",
      takeIosAppContainerMemo(
        udid,
        bundle,
        nowMs = now + IOS_APP_CONTAINER_MEMO_TTL_MS + 1,
        containerIsLive = live,
      ),
    )

    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    assertNull(
      "a clock that moved backwards makes the age negative; that is not freshness, it is an unusable " +
        "measurement, and the slow path is always correct",
      takeIosAppContainerMemo(udid, bundle, nowMs = now - 1, containerIsLive = live),
    )
  }

  @Test fun `PRODUCTION's call shape — every default — is the one that must fail closed`() {
    // Every test above injects `live`/`gone`/`named`, while production calls
    // `takeIosAppContainerMemo(udid, bundle)` and `keepIosAppContainerMemo(udid, bundle, path, stamp)` with
    // all of the defaults. This one drives the defaults against a real directory and a real clock, and
    // exercises each default in the one state where only that default can refuse.
    val container = tmp.newFolder("896DF376")
    val documents = File(container, "Documents").apply { mkdirs() }
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(identifiedPortFile)

    // (a) The shipped shape must hit on a live, identified container: a memo that refuses everything saves
    // nothing and silently puts the spawn back on every reload.
    keepIosAppContainerMemo(udid, bundle, container.absolutePath, System.currentTimeMillis())
    assertEquals(container.absolutePath, takeIosAppContainerMemo(udid, bundle)?.path)

    // (b) The read-side default alone: admission passed while `Documents` was there, and the reinstall that
    // takes it away must still be caught at the read.
    keepIosAppContainerMemo(udid, bundle, container.absolutePath, System.currentTimeMillis())
    assertTrue(documents.renameTo(File(container, "Documents-after-reinstall")))
    assertNull(
      "a container without `Documents` is what a reinstall leaves behind, and the DEFAULT `containerIsLive` " +
        "is the only thing standing between that and a delivery into a directory no app is reading",
      takeIosAppContainerMemo(udid, bundle),
    )

    // (c) The admission default alone: `Documents` is back, so the read-side check passes and only the
    // identity test can refuse this, which it must because the port file names no image.
    File(container, "Documents").mkdirs()
    File(container, "Documents/$HOTSWAN_PORT_FILE_NAME").writeText(anonymousPortFile)
    keepIosAppContainerMemo(udid, bundle, container.absolutePath, System.currentTimeMillis())
    assertNull(
      "the DEFAULT `namesImage` is what makes the port file's missing `image=` line cost the memo instead " +
        "of costing a reload: without it this container is remembered and its port answered by whoever " +
        "holds 8601",
      takeIosAppContainerMemo(udid, bundle),
    )
  }

  @Test fun `the window is THIRTY SECONDS, and its SIZE is the whole safety argument`() {
    // Pinned as a literal, like `IOS_HEALTH_SETTLE_MS` below. Every other test is written relative to this
    // symbol, so they pin the window's shape and are blind to its size. The size is the safety argument: a
    // lingering data-container directory the on-disk check cannot tell from a live one is acceptable only
    // because the added staleness lasts seconds, not a session.
    assertEquals(
      "IOS_APP_CONTAINER_MEMO_TTL_MS must stay 30 s — it mirrors the IDE's `IOS_CONTAINER_MEMO_TTL_MS`, " +
        "and a longer window silently widens the exact residual the KDoc claims is bounded in seconds",
      30_000L,
      IOS_APP_CONTAINER_MEMO_TTL_MS,
    )
  }

  @Test fun `the on-disk check asks for Documents, not merely for the container`() {
    val container = tmp.newFolder("896DF376")
    assertFalse(
      "an app that has never written its Documents dir has nothing for the reload to read or copy into",
      iosContainerDocumentsExist(container.absolutePath),
    )
    File(container, "Documents").mkdirs()
    assertTrue(iosContainerDocumentsExist(container.absolutePath))
    assertFalse(
      "a path that is gone entirely (the reinstall case) is not live",
      iosContainerDocumentsExist(File(container, "vanished").absolutePath),
    )
    assertFalse("a blank path is not a container", iosContainerDocumentsExist("  "))
  }

  // ── the memo refuses to remember what nothing can later identify ────────────────────────────────
  //
  // A push is checked against the image its port file names, and `iosImageMismatchOrNull` fails open when
  // the file names none (a runtime that publishes no identity must not have its reloads refused). That is
  // only safe while the port file belongs to the app that was resolved, which the `simctl` spawn guaranteed
  // by failing (exit 149) on a simulator that is not running. Without the spawn, a shut-down simulator's
  // stale container can name a port held by a live app on another simulator, so a hit would push into the
  // wrong app and be told `Ok`. The memo therefore only admits containers whose port file names an image.

  @Test fun `a container whose port file names no image is never remembered`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = anonymous)

    assertNull(
      "an unidentified container is one whose push can only ever be answered by WHOEVER holds the port it " +
        "names — the identity check has nothing to compare and lets the reply stand. Remembering it is what " +
        "turns that into a wrong-app `Ok`; refusing costs one `simctl` spawn",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  @Test fun `an IDENTIFIED container is still remembered — the refusal must not eat the saving`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)

    assertEquals(
      "the over-refusal direction, and it is silent: a `namesImage` that answered false for everything " +
        "would hand the 104 ms spawn back to every reload while every other test here stayed green",
      path,
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live)?.path,
    )
  }

  @Test fun `the refusal is at ADMISSION, so no entry is left for the next reload to find`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = anonymous)

    // Two reads, both null. Refusing at read time instead would leave a map entry no reload may believe,
    // which the first read would have to consume to be safe.
    assertNull(takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live))
    assertNull(
      "nothing was ever stored, so there is nothing to consume, expire or self-heal",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  @Test fun `naming an image on one reload and not the next stops being remembered`() {
    // Reload 1 proves an identified container; reload 2 reads it (consuming it) and re-proves, but by then
    // the app publishes no identity, so the chain ends there rather than living on to the TTL.
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    val hit = takeIosAppContainerMemo(udid, bundle, nowMs = now + 1_000, containerIsLive = live)!!
    keepIosAppContainerMemo(udid, bundle, hit.path, hit.spawnedAtUnixMs, namesImage = anonymous)

    assertNull(
      "the memo is re-issued at every proof point, so the identity test is re-asked at every proof point — " +
        "a container that stops publishing an image is remembered for at most the one reload it was still " +
        "publishing during",
      takeIosAppContainerMemo(udid, bundle, nowMs = now + 2_000, containerIsLive = live),
    )
  }

  @Test fun `the identity test reads the port file exactly where the push reads it`() {
    val container = tmp.newFolder("C0C0C0C0")
    assertFalse("no container at all names nothing", iosContainerPortFileNamesImage(container.absolutePath))
    assertFalse("a blank path is not a container", iosContainerPortFileNamesImage("  "))

    val documents = File(container, "Documents").apply { mkdirs() }
    assertFalse(
      "a `Documents` with no port file is an app that never published a connection",
      iosContainerPortFileNamesImage(container.absolutePath),
    )

    // A stale container's real shape: a port and nothing else. It is the file that makes the identity check
    // fail open, so it is the file the memo must refuse.
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(anonymousPortFile)
    assertFalse(iosContainerPortFileNamesImage(container.absolutePath))

    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("8601\nimage=\n")
    assertFalse(
      "a blank token identifies nothing, and `parseIosServerImage` already reads it as absent — the two " +
        "must not disagree, or the memo admits what the comparison cannot use",
      iosContainerPortFileNamesImage(container.absolutePath),
    )

    // The real shape of a live app's file, byte-for-byte.
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(identifiedPortFile)
    assertTrue(iosContainerPortFileNamesImage(container.absolutePath))
    assertEquals("0x33d540d0@hotswanreloadmsrd3l3s5", iosPortFileImageOrNull(documents))

    // Unreadable is the third `null`: a directory where the file should be throws inside `readText`.
    val unreadable = tmp.newFolder("unreadable")
    File(unreadable, "Documents/$HOTSWAN_PORT_FILE_NAME").mkdirs()
    assertFalse(
      "an unreadable port file is UNKNOWN, and UNKNOWN must never be admitted — a throw here would turn a " +
        "missed saving into a failed reload",
      iosContainerPortFileNamesImage(unreadable.absolutePath),
    )
    assertNull(iosPortFileImageOrNull(File(unreadable, "Documents")))
  }

  @Test fun `THE HAZARD — a dead simulator's stale container naming a live app's port`() {
    // A shut-down simulator's container publishes `8601` and no identity, while the app answering 8601
    // belongs to a booted simulator. The spawn would refuse this at exit 149, so the memo must refuse it.
    val dead = tmp.newFolder("AAAAAAAA", "C0C0C0C0")
    File(dead, "Documents").mkdirs()
    File(dead, "Documents/$HOTSWAN_PORT_FILE_NAME").writeText(anonymousPortFile)

    // A real stamp and the real clock, every default in force. With the fixture's fake `now` the TTL would
    // refuse the entry first and admission would never run.
    keepIosAppContainerMemo(
      "AAAAAAAA-0000-4000-8000-000000000001",
      bundle,
      dead.absolutePath,
      System.currentTimeMillis(),
    )

    assertNull(
      "with `Documents` present (all 149 of that simulator's containers still have one) the on-disk half " +
        "admits this happily, and the TTL cannot see it either — the identity test is the ONLY thing that " +
        "refuses, and what it buys is the pre-memo behaviour: one `simctl` spawn, exit 149, `it is Shutdown`",
      takeIosAppContainerMemo("AAAAAAAA-0000-4000-8000-000000000001", bundle),
    )
  }

  @Test fun `the cold-daemon reset drops the container memo too`() {
    keepIosAppContainerMemo(udid, bundle, path, spawnedAtUnixMs = now, namesImage = named)
    resetHotReloadDaemonStateForTesting()
    assertNull(
      "every test class sharing this JVM resets in @Before; if this map were left out of the reset, one " +
        "class's remembered container would become another's fixture, which is why " +
        "this state lives in `DaemonState`",
      takeIosAppContainerMemo(udid, bundle, nowMs = now, containerIsLive = live),
    )
  }

  // ── the wiring, pinned against the task source ──────────────────────────────────────────────────

  @Test fun `the simctl spawn is memo-guarded and the memo is re-issued only from a proof`() {
    val code = taskSource().readText()
    val deliverAt = code.indexOf("private fun deliverToSimulator(")
    assertTrue("deliverToSimulator must exist", deliverAt > 0)

    val takeAt = code.indexOf("takeIosAppContainerMemo(udidValue, bundleValue)", deliverAt)
    val spawnAt = code.indexOf("\"get_app_container\"", deliverAt)
    assertTrue("the memo must be consulted inside deliverToSimulator", takeAt > deliverAt)
    assertTrue(
      "…and BEFORE the spawn, or the simctl cost is paid anyway and the memo saves nothing",
      takeAt < spawnAt,
    )

    // Exactly one writer, the proof helper: a path must never be remembered before something proved it.
    assertEquals(
      "`keepIosAppContainerMemo` must be called from exactly one place — the `containerProvenLive` helper",
      1,
      code.split("keepIosAppContainerMemo(").size - 1,
    )
    assertTrue(
      "the sole writer must be the proof helper, not the resolution",
      code.contains("val containerProvenLive = {\n      keepIosAppContainerMemo("),
    )
    assertTrue(
      "…and it must call the SHIPPED shape, with every admission default in force. Passing `namesImage` " +
        "here would test one function and ship another",
      code.contains("keepIosAppContainerMemo(udidValue, bundleValue, containerPath, container.spawnedAtUnixMs)\n"),
    )

    // ...and it may only be invoked where the app proved it answered: the socket `Ok`, the delta tier's
    // `delta-installed` ack, and the framework delivery's `consumed` ack.
    assertEquals(
      "exactly three proof points: the op-stream `Applied` return, the delta tier's own ack, and " +
        "the `Consumed` delivery. A FOURTH call site would remember a container that nothing on device " +
        "confirmed — a stale path wearing a cache's clothes",
      3,
      Regex("^\\s*containerProvenLive\\(\\)$", RegexOption.MULTILINE).findAll(code).count(),
    )
    // The delivery's call sits inside a multi-statement `if` (it also records the warm restart, see
    // `keepIosWarmRestartedImage`), so the pin is on the guard containing the call. Deleting
    // `proof is IosDeliveryProof.Consumed` would remember a container that never loaded anything.
    val guarded = code.replace(Regex("""\s+"""), " ")
    assertTrue(
      "the delivery's re-issue must stay inside the proven-consumed branch",
      guarded.contains("if (proof is IosDeliveryProof.Consumed) { containerProvenLive()"),
    )
    // The delta tier's ack is a proof of the same kind: the container read a file written into this very
    // directory and answered about it. Pinned to its guard, so an edit cannot keep the call while deleting
    // the check that earns it.
    val fallbackArm = code.substringAfter("FastDecision.FALLBACK ->").substringBefore("FastDecision.COPY ->")
      .replace(Regex("""\s+"""), " ")
    assertTrue(
      "the delta tier's re-issue must sit behind its own ack, never beside it",
      fallbackArm.contains("if (applied) {") &&
        fallbackArm.indexOf("containerProvenLive()") > fallbackArm.indexOf("if (applied) {"),
    )
  }

  // ── the state question the memo must not swallow ────────────────────────────────────────────────

  @Test fun `only a memo hit the app answered with SILENCE re-asks simctl for the state`() {
    // The spawn answers two questions at once: where the container is and, by exiting 149, that the
    // simulator is not running. Without the second answer, a simulator shut down between two reloads inside
    // the TTL would get a generic `app not reachable`, a framework copy into a dead container and an ack wait.
    val silent = OpStreamPushResult.NotApplicable(
      "app not reachable (no reload connection yet)",
      appUnreachable = true,
    )
    val declined = OpStreamPushResult.NotApplicable("edited composable is not instant-reloadable: [demo.Home()]")

    assertTrue(
      "a memo hit whose app answered NOTHING is the one shape a shut-down simulator produces — and the " +
        "memo is precisely the reason nothing else asked",
      iosMemoNeedsStateQuestion(fromMemo = true, push = silent),
    )
    assertFalse(
      "THE happy-path guard: an uncovered edit is a LIVE app declining a payload, and that is the ordinary " +
        "88 % fall-back. Asking `simctl list` here would put a process spawn back on the common path to " +
        "re-answer a question the app just answered by replying at all",
      iosMemoNeedsStateQuestion(fromMemo = true, push = declined),
    )
    assertFalse(
      "a SPAWN already settled the state question — on failure it asks it outright, on success it IS the " +
        "answer — so the spawn path must stay byte-for-byte as it was",
      iosMemoNeedsStateQuestion(fromMemo = false, push = silent),
    )
    assertFalse(
      "an installed op-stream is a live app by definition",
      iosMemoNeedsStateQuestion(fromMemo = true, push = OpStreamPushResult.Applied(installedCount = 3, port = 49999)),
    )
    assertFalse(
      "a device that answered `RestartRequired` answered — it is running",
      iosMemoNeedsStateQuestion(fromMemo = true, push = OpStreamPushResult.Failed("restart required: schema changed")),
    )
  }

  @Test fun `a container nothing answers through is reported as SILENCE, not as a declined payload`() {
    // The flag is a fact about the wire, so it is read from the real helper rather than asserted about a
    // constructed value. With no port file the push returns before any socket is opened.
    val silent = pushOpStreamReloadOverSocket(
      documents = tmp.newFolder("Documents-no-port"),
      manifestFile = null,
      buildId = "b",
      pluginVersion = "v",
    )
    assertTrue("expected NotApplicable, got $silent", silent is OpStreamPushResult.NotApplicable)
    assertTrue(
      "no port file is an app that never published a connection — or a dead simulator's leftovers — and " +
        "only that shape may spend a `simctl` spawn re-interrogating the simulator",
      (silent as OpStreamPushResult.NotApplicable).appUnreachable,
    )

    // ...and the counter-example, on the same helper: a port file the app did publish plus nothing to push.
    // This path returns at `manifests.isEmpty()`, before any socket contact, so no port is ever dialled.
    val documents = tmp.newFolder("Documents-no-manifest")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("49999\n")
    val declined = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = null,
      buildId = "b",
      pluginVersion = "v",
    )
    assertTrue("expected NotApplicable, got $declined", declined is OpStreamPushResult.NotApplicable)
    assertFalse(
      "a build-once refusal says nothing about whether the simulator is running; treating it as silence " +
        "would add a `simctl list` spawn to a reload that is merely missing its manifest",
      (declined as OpStreamPushResult.NotApplicable).appUnreachable,
    )
  }

  @Test fun `the state question is asked BEFORE the framework copy and the ack wait`() {
    val code = taskSource().readText()
    val deliverAt = code.indexOf("private fun deliverToSimulator(")
    val guardAt = code.indexOf("if (iosMemoNeedsStateQuestion(fromMemo = container.spawn == null, push = push)) {", deliverAt)
    val branchAt = code.indexOf("when (fastPathDecision(push, fastPathOnly)) {", deliverAt)
    val copyAt = code.indexOf("stages.time(IosStage.COPY) {", deliverAt)

    assertTrue(
      "the memo path must re-ask the state question; without it a memo hit skips the ONLY place this leg " +
        "ever asks whether the simulator is still running",
      guardAt > deliverAt,
    )
    assertTrue(
      "…before the three-way branch, so the FAST leg reports the named refusal instead of a generic miss",
      guardAt < branchAt,
    )
    assertTrue(
      "…and therefore before the framework copy and the ${IOS_DELIVERY_ACK_TIMEOUT_MS / 1000}s ack " +
        "wait, which is the time a downgrade would waste",
      branchAt < copyAt && guardAt < copyAt,
    )
    assertEquals(
      "both branches must end in the SAME named refusal (`it is Shutdown, not Booted` + how to fix it) — " +
        "a memo hit that degrades to a different, vaguer message is the regression this pins",
      2,
      code.split("iosSimulatorUnreachable(udidValue, simulatorStatus(udidValue))?.let { return it }").size - 1,
    )
  }

  @Test fun `the settle sleep is documented as a dead end rather than quietly shortened`() {
    val code = taskSource().readText()
    // The device publishes no positive "the gate has run" signal, so a poll cannot terminate early on the
    // happy path. The constant stays 200 and the reason stays next to it, so nobody tunes it blindly.
    assertTrue(
      "IOS_HEALTH_SETTLE_MS must stay 200 until a device-side settle signal exists",
      code.contains("internal const val IOS_HEALTH_SETTLE_MS: Long = 200"),
    )
    assertTrue(
      "the dead end must stay recorded next to the constant",
      code.contains("reloadGeneration` advances inside `install` itself"),
    )
  }

  private fun assertNotNullPath(memo: IosAppContainerMemo?) {
    assertEquals("the window's last millisecond is still inside it", path, memo?.path)
  }

  /** The task source, found by walking up from `user.dir`, as in `IosShutdownSimulatorSkipTest`. */
  private fun taskSource(): File {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    throw AssertionError("HotReloadIosTask.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
