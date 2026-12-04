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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The delta tier's routing decision, its freshness witnesses, and its ack.
 *
 * One pure function decides, before a byte reaches the device, whether this edit is one the delta can
 * carry, and every other answer leaves the reload exactly as it was. So the decision is tested as a
 * decision table rather than through the leg, and the wiring that makes the production call reach that
 * table is pinned separately.
 *
 * What this file pins:
 *  1. Freshness is not "a file is there". The delta task declares no outputs, so a previous reload's
 *     artifact survives at the well-known path whenever the task does not run (flag off, only the full
 *     leg requested, or `-x`).
 *  2. A body nothing renders is a refusal. `installNative` has no admission check, so a delta for a
 *     declaration the adapter never made a `blockFor` site for installs and changes nothing.
 *  3. Only `delta-installed` is a success. An unknown token, an absent ack and every other verdict fall
 *     back, by name.
 */
class IosDeltaRoutingTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ── the decision table ──────────────────────────────────────────────────────────────────────

  @Test fun `the happy path — a modified, carried, adapter-eligible edit ships`() {
    val delta = machO()
    val route = route(delta = delta)
    assertTrue("this is the 88 % case the tier exists for: $route", route is IosDeltaRoute.Ship)
    val ship = route as IosDeltaRoute.Ship
    assertEquals(listOf(SCREEN), ship.carried)
    assertEquals("the reported count is what the EDIT moved, not what the image happens to hold", listOf(SCREEN), ship.changed)
    assertEquals(delta, ship.delta)
  }

  @Test fun `a carried set WIDER than the edit still reports only what changed`() {
    // A developer names a set once and then edits one of them. The image installs both bodies (its entry
    // calls `installNative` per declaration), so `carried` is what a later revert must be held against,
    // but reporting `2 update(s)` for a one-declaration edit claims an update the source did not make.
    val route = route(
      carried = listOf(SCREEN, CARD),
      candidate = candidate(modified = listOf(SCREEN)),
    ) as IosDeltaRoute.Ship
    assertEquals(listOf(SCREEN, CARD), route.carried)
    assertEquals(listOf(SCREEN), route.changed)
  }

  @Test fun `a delta THIS reload did not build is never shipped`() {
    // The artifact is at a well-known, stable path, so with the flag off, with only the full leg
    // requested, or under `-x`, a previous reload's delta can be sitting right there: a valid, relocated,
    // signed Mach-O of older code. `dlopen`ing it would be a silently wrong screen.
    //
    // The build is lazy, so the witness is structural: what a `Ship` carries is the file the builder
    // committed in this very call, never the well-known path re-read.
    assertRefused(route(built = null), "no delta was built for this reload")
    // ...and a build that ran and refused (nothing named, no cache closure) is equally not a delta.
    assertRefused(route(built = IosDeltaStageRecord(31, null)), "no delta was built for this reload")
  }

  @Test fun `a Ship names the image the BUILD committed, never the path`() {
    // Guards against `IosDeltaRoute.Ship(delta = delta)` (the well-known path) instead of `produced.delta`.
    // They are the same file in production, so the substitution would pass every other test here: the
    // path holds whatever was last left there, while the committed file is by construction this reload's.
    val committed = File(tmp.root, "committed-by-this-reload.dylib").apply {
      writeBytes(byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(), 0, 0, 0, 0))
    }
    val wellKnown = machO()
    val route = iosDeltaRouteFor(
      candidate = candidate(),
      carried = listOf(SCREEN),
      delta = wellKnown,
      containerPresent = true,
      warmRestartedImage = null,
      build = { IosDeltaBuildOutcome(committed, 107_072, absence = null, staleInput = null) },
    )
    assertEquals(committed, (route as IosDeltaRoute.Ship).delta)
  }

  @Test fun `THE LAZY INVERSION — every refusal that needs no image refuses WITHOUT building one`() {
    // The build costs seconds of `konanc`, so every refusal that can be decided without an image must be
    // decided before the build runs.
    val cases = mapOf(
      "not wired" to { route(delta = null) },
      "nothing named" to { route(carried = emptyList()) },
      "no candidate" to { route(candidate = null) },
      "no container" to { route(containerPresent = false) },
      "superseded" to { route(warmRestartedImage = "0x1@hotswanreloadmsrd3l3s111") },
      "adds or removes" to { route(candidate = candidate(added = listOf(CARD))) },
      "unrenderable" to { route(carried = listOf(SCREEN), candidate = candidate(eligible = setOf(CARD))) },
      "uncarried" to { route(candidate = candidate(modified = listOf(SCREEN, CARD))) },
    )
    for ((name, run) in cases) {
      buildInvocations = 0
      val route = run()
      assertTrue("`$name` must refuse, got $route", route is IosDeltaRoute.Fallback)
      assertEquals("`$name` must not spend a single `konanc` second", 0, buildInvocations)
    }
    // ...and the control: the one route that ships is the one that builds, exactly once.
    buildInvocations = 0
    assertTrue(route() is IosDeltaRoute.Ship)
    assertEquals(1, buildInvocations)
  }

  @Test fun `ONE konanc per reload however many simulators route, and it prices itself`() {
    // `deliverLegs` loops over every selected simulator and each one routes independently. One image
    // serves them all; a bare lambda here would run `konanc` once per simulator.
    var calls = 0
    var sawStamp = 0L
    val lazyBuild = IosLazyDeltaBuild { decls, appLaunchStamp ->
      calls++
      sawStamp = appLaunchStamp
      IosDeltaBuildOutcome(machO(), 107_072, absence = null, staleInput = null).takeIf { decls.isNotEmpty() }
    }
    assertEquals(null, lazyBuild.record)
    val first = lazyBuild.of(listOf(SCREEN), 4_242L)
    val second = lazyBuild.of(listOf(SCREEN), 4_242L)
    assertEquals("the second simulator reuses the first's image", first, second)
    assertEquals(1, calls)
    // ...and the app's launch stamp reaches the build, which is the only thing that can judge a borrowed
    // topology's freshness (`iosBorrowedTopologyStaleOrNull`). Dropping it on the way down would make
    // that check abstain silently on every save.
    assertEquals("the launch stamp is passed, not re-derived below the simulator", 4_242L, sawStamp)
    // ...and it remembers what it spent, whatever the outcome, or the stage line loses `delta=`.
    assertEquals(listOf(SCREEN), lazyBuild.record?.installedDecls)
    assertEquals(107_072L, lazyBuild.record?.producedBytes)

    // A build that produced nothing is still priced, and its record may never name declarations it has
    // no image for: the same rule `recordIosReloadDeltaStage` enforces on the standalone task.
    val refused = IosLazyDeltaBuild { _, _ -> null }
    assertEquals(null, refused.of(listOf(SCREEN)))
    assertNotNull("a refusal still costs time and must still be reported", refused.record)
    assertEquals(null, refused.record?.producedBytes)
    assertEquals(emptyList<String>(), refused.record?.installedDecls)
  }

  @Test fun `the build is asked for EXACTLY the set the coverage check ran against`() {
    // If the routing checked coverage against one list and compiled another, the check would be
    // decoration. There is one list and it is handed to the builder, so the two cannot differ.
    buildInvocations = 0
    val carried = listOf(SCREEN, CARD)
    assertTrue(route(carried = carried, candidate = candidate(modified = listOf(SCREEN))) is IosDeltaRoute.Ship)
    assertEquals(carried, builtFor)
  }

  @Test fun `the artefact questions are asked of what the build produced, and AFTER it`() {
    // Order matters and is not cosmetic: they can only be asked of an image that exists, and an image
    // exists only once the build has run. Both still refuse, and both still fail closed.
    assertRefused(route(absence = "the reload delta at /x is empty."), "is empty")
    val delta = machO()
    assertRefused(
      route(delta = delta, staleInput = "shared.klib was written after ${delta.name}"),
      "cannot be shown to be current",
    )
  }

  @Test fun `a delta older than the klib it claims to carry is refused`() {
    // The witness that survives a lost record. A delta is written after the klib its entry is cached out
    // of, so an input newer than the delta proves the delta predates the code it claims to carry. Same
    // evidence class, direction and strict `>` as the device's own `ClosureMoved` rule.
    val delta = machO()
    assertRefused(
      route(delta = delta, staleInput = "shared.klib was written after ${delta.name}"),
      "cannot be shown to be current",
    )
  }

  @Test fun `the ordering witness is computed from real mtimes, and walks directories`() {
    val delta = machO()
    val klibDir = tmp.newFolder("klib")
    val klib = File(klibDir, "shared.klib").apply { writeBytes(ByteArray(8)) }
    // A directory's own mtime does not move when a file inside it is rewritten in place, which is
    // precisely the case this has to catch, so the walk, not a `stat` of the root.
    klib.setLastModified(delta.lastModified() - 5_000)
    klibDir.setLastModified(delta.lastModified() - 5_000)
    assertNull("an input older than the delta is not evidence", iosDeltaStaleInputOrNull(delta, listOf(klibDir)))

    klib.setLastModified(delta.lastModified() + 5_000)
    klibDir.setLastModified(delta.lastModified() - 5_000) // the directory still looks old
    assertEquals(
      "shared.klib was written after ${delta.name}",
      iosDeltaStaleInputOrNull(delta, listOf(klibDir)),
    )

    // The same second is not evidence. `konanc` rewrites the klib's `ir/files.knf` while it caches the
    // entry out of it, so on a successful build the klib is a few ms newer than the delta it produced. The
    // staleness being asked about is "a later build rebuilt the klib", which is seconds away, so a
    // millisecond comparison would refuse every real reload.
    klib.setLastModified((delta.lastModified() / 1000L) * 1000L + 999L)
    assertNull(
      "a klib written in the same second as the delta is the delta's OWN build, not a later one",
      iosDeltaStaleInputOrNull(delta, listOf(klibDir)),
    )
    klib.setLastModified(delta.lastModified())
    assertNull(iosDeltaStaleInputOrNull(delta, listOf(klibDir)))
    // ...and one second later still is.
    klib.setLastModified(((delta.lastModified() / 1000L) + 1L) * 1000L)
    assertEquals(
      "shared.klib was written after ${delta.name}",
      iosDeltaStaleInputOrNull(delta, listOf(klibDir)),
    )
    // A delta that is not there at all cannot be judged stale; the absence check owns that refusal.
    assertNull(iosDeltaStaleInputOrNull(File(tmp.root, "gone.dylib"), listOf(klibDir)))
  }

  @Test fun `the freshness witness fails CLOSED against a REALLY unreadable directory`() {
    // JDK 21 installs no security manager, so an unreadable directory does not throw: `listFiles()`
    // answers null, and `walkTopDown()`'s default `onFail` is `null`, which reads that as "this directory
    // is empty". A `chmod 000` directory would then hide every newer file under it and the delta would
    // ship. So this drives the real mode: a real directory, really unreadable, hiding a newer klib.
    val delta = machO()
    val denied = tmp.newFolder("denied")
    val hidden = File(denied, "shared.klib").apply { writeBytes(ByteArray(8)) }
    hidden.setLastModified(delta.lastModified() + 5_000)
    assumeTrue("this test needs a POSIX filesystem that can actually deny a read", denied.setReadable(false, false))
    // The control that makes the assertion meaningful: the JVM really does answer `null` rather than throw.
    assumeTrue("running as root would make the directory readable anyway", denied.listFiles() == null)
    try {
      val doubt = iosDeltaStaleInputOrNull(delta, listOf(denied))
      assertNotNull("a directory that could not be listed is NOT evidence that the delta is current", doubt)
      assertTrue("…and it says which input it could not read: $doubt", doubt!!.contains("denied"))
      // ...and the route treats "I could not tell" exactly like "it is stale": they are the same fact.
      assertRefused(route(delta = delta, staleInput = doubt), "cannot be shown to be current")
    } finally {
      denied.setReadable(true, false)
    }
    // A nested unreadable directory is the same case one level down: a klib's own `ir/` is exactly where
    // `files.knf` lives, i.e. the file the ordering witness exists to notice.
    val klib = tmp.newFolder("shared.klib")
    val ir = File(klib, "ir").apply { mkdirs() }
    File(ir, "files.knf").apply { writeBytes(ByteArray(4)) }.setLastModified(delta.lastModified() + 5_000)
    assumeTrue(ir.setReadable(false, false))
    try {
      assertNotNull(
        "an unreadable SUBDIRECTORY must refuse too, or the walk silently reports a truncated tree",
        iosDeltaStaleInputOrNull(delta, listOf(klib)),
      )
    } finally {
      ir.setReadable(true, false)
    }

    // The call site keeps its own guard for the throw this pure function cannot see (resolving the
    // `ConfigurableFileCollection` at all), and it must fail closed the same way.
    val ship = memberBody("internal fun buildIosReloadDeltaNow(")
    assertTrue(
      "the pure witness must still be the thing that is called",
      ship.contains("runCatching { iosDeltaStaleInputOrNull(relocated, deltaFreshnessInputs.files) }"),
    )
    assertTrue("…and a throw must produce a REASON, not a null", ship.contains(".getOrElse {"))
    assertFalse(
      "`getOrNull()` here is the defect: it reads a throw as `not stale` and ships",
      ship.contains("iosDeltaStaleInputOrNull(relocated, deltaFreshnessInputs.files) } .getOrNull()"),
    )
  }

  @Test fun `a body nothing renders is a refusal, not a green`() {
    // The refusal with no socket-path analogue: a compiled body references nothing by id, so
    // `HotSwanBlocks.installNative` has no admission check and cannot notice that the adapter never made a
    // `blockFor` site for this declaration. It would install, the device would ack `delta-installed`,
    // every step would succeed and the screen would not move.
    assertRefused(
      route(candidate = candidate(modified = listOf(SCREEN), eligible = setOf(CARD))),
      "no reloadable site",
    )
  }

  @Test fun `a refusal names EVERY offending declaration, not just the first`() {
    // Naming only the first offender would make a developer fix one name per build. The decision is
    // unchanged (the tier is all-or-nothing), so this is a wider report and not a wider refusal.
    val four = listOf(SCREEN, CARD, "org.x.Alpha()", "org.x.Beta()")
    val renderability = route(
      candidate = candidate(modified = four, eligible = emptySet()),
      carried = four,
    ) as IosDeltaRoute.Fallback
    four.forEach { assertTrue("the renderability refusal must name $it: ${renderability.reason}", it in renderability.reason) }

    val coverage = route(
      carried = listOf(SCREEN),
      candidate = candidate(modified = four, eligible = four.toSet()),
    ) as IosDeltaRoute.Fallback
    (four - SCREEN).forEach { assertTrue("the coverage refusal must name $it: ${coverage.reason}", it in coverage.reason) }
  }

  @Test fun `the OFF refusal names the door the IDE user HAS, not only the one they do not`() {
    // The runtime's gate is a per-process env var read once, which an IDE user cannot set on an app Xcode
    // launched. The remedy therefore has to name the IDE switch, not only the env var.
    val off = iosDeltaRefusalReason(IosDeltaVerdict.OFF)
    assertNotNull("OFF must have a reason at all", off)
    off!!
    assertTrue("the reachable remedy must be named: $off", off.contains("iOS reload delta"))
    assertTrue("…and the CLI/Xcode user's door stays named too: $off", off.contains("HOTSWAN_NATIVE_BLOCKS=1"))
    assertNull("INSTALLED is still the one token with no reason", iosDeltaRefusalReason(IosDeltaVerdict.INSTALLED))
  }

  @Test fun `a truncated list SAYS it was truncated, on every delta message`() {
    // A list cut at the limit must say so, or a truthful message reads as a wrong one. `namedOrSummarised`
    // is the one formatter, so the property is checked once for every site that uses it.
    val seven = (1..7).map { "org.x.D$it()" }
    assertEquals("[org.x.D1(), org.x.D2()]", namedOrSummarised(listOf("org.x.D2()", "org.x.D1()")))
    assertTrue(namedOrSummarised(seven), namedOrSummarised(seven).endsWith(" (+1 more)"))
    assertEquals(
      "exactly [NAMED_REJECTION_LIMIT] names is not a truncation and must not claim one",
      "[${(1..6).joinToString(", ") { "org.x.D$it()" }}]",
      namedOrSummarised(seven.take(NAMED_REJECTION_LIMIT)),
    )
  }

  @Test fun `an ADD or a REMOVE is a full reload, by name`() {
    // A delta installs a body over an existing site. A declaration the running app was never built with
    // has no site; a deleted one cannot be un-installed (`HotSwanBlocks` has install and no uninstall).
    assertRefused(route(candidate = candidate(modified = listOf(SCREEN), added = listOf(CARD))), "adds or removes")
    assertRefused(route(candidate = candidate(modified = listOf(SCREEN), removed = listOf(CARD))), "adds or removes")
  }

  @Test fun `an edit this delta does not carry is a refusal`() {
    // The coverage question. Without it the delta ships its own (unchanged) bodies, the device acks
    // `delta-installed`, and the declaration the developer actually edited keeps its old body while the
    // reload reports success.
    assertRefused(
      route(carried = listOf(SCREEN), candidate = candidate(modified = listOf(SCREEN, CARD), eligible = setOf(SCREEN, CARD))),
      "does not carry 1 declaration(s)",
    )
  }

  /**
   * The coverage refusal for a declaration a delta could never carry: a theme/dimension token edit.
   *
   * `modified` holds every declaration whose fingerprint moved, and a top-level `val` is one of them; the
   * delta's `carried` set is composable subjects, so the val can never be in it. The generic coverage
   * sentence hedges about which save the edit came from, which would point a token edit at the baseline,
   * the one thing that cannot help.
   *
   * Three arms:
   *  1. only a token: the categorical sentence, and not the baseline hedge;
   *  2. a token and an uncarried composable: the generic sentence (a mix is never described by half of
   *     itself);
   *  3. only an uncarried composable: the generic sentence.
   */
  @Test fun `a token edit is refused as a declaration no delta can carry, not as one this delta missed`() {
    val tokenOnly = route(
      carried = listOf(SCREEN),
      candidate = candidate(modified = listOf(SCREEN, TOKEN), eligible = setOf(SCREEN, CARD)),
    )
    assertRefused(tokenOnly, "can never ride a delta")
    assertRefused(tokenOnly, TOKEN)
    assertFalse(
      "a property has no reload site in any save, so the baseline hedge is the wrong thing to point at: " +
        (tokenOnly as IosDeltaRoute.Fallback).reason,
      tokenOnly.reason.contains("does not carry"),
    )

    val mixed = route(
      carried = emptyList<String>() + SCREEN,
      candidate = candidate(modified = listOf(SCREEN, TOKEN, CARD), eligible = setOf(SCREEN, CARD)),
    )
    assertRefused(mixed, "does not carry 2 declaration(s)")
    assertFalse(
      "a mix must not be described by half of itself: ${(mixed as IosDeltaRoute.Fallback).reason}",
      mixed.reason.contains("can never ride a delta"),
    )

    val composableOnly = route(
      carried = listOf(SCREEN),
      candidate = candidate(modified = listOf(SCREEN, CARD), eligible = setOf(SCREEN, CARD)),
    )
    assertRefused(composableOnly, "does not carry 1 declaration(s)")
  }

  @Test fun `HONESTY — the coverage refusal may not claim the named key is one THIS save edited`() {
    // `modified` is the diff against the last full delivery, and only a full reload advances that (a
    // socket `Applied` does not promote either). So:
    //
    //   save 1  edit CardTag only   -> the socket applies it on device, the baseline stays put
    //   save 2  edit BigScreen only -> CardTag is still `modified`, so the coverage check names it
    //
    // The refusal is correct and fail-closed (see `iosDeltaCandidateFor`'s KDoc for why subtracting the
    // installed-block record is not sound), but "which your edit changed" would be false about a
    // declaration this save never touched.
    val reason = (
      route(
        carried = listOf(SCREEN),
        candidate = candidate(modified = listOf(SCREEN, CARD), eligible = setOf(SCREEN, CARD)),
      ) as IosDeltaRoute.Fallback
      ).reason
    assertTrue("it must still NAME the key: $reason", reason.contains(CARD))
    assertFalse(
      "this save need not have touched it at all — the claim is unsupportable: $reason",
      reason.contains("your edit changed"),
    )
    assertTrue(
      "…and it must say what the comparison is really against, or the developer cannot make sense of it",
      reason.contains("last FULLY reloaded"),
    )
  }

  /**
   * A lost promotion with no early-return caller still ships, and is reported.
   *
   * The refusal predicate is the narrow one (a lost promotion into an early-return callee), because the
   * broad one would refuse edits that land. The price is that a lost promotion without such a caller
   * must be observed rather than silently allowed, so it ships with a note naming what was lost.
   */
  @Test fun `a lost promotion with no early-return caller ships, and says so`() {
    val route = route(candidate = candidate(promotionLost = setOf("demo.Lost\$lambda-3")))
    val ship = route as? IosDeltaRoute.Ship
    assertTrue("the broad-only case must still SHIP — it lands correctly", ship != null)
    val note = ship?.note
    assertTrue(
      "…and it must be REPORTED, or the narrow predicate lets a lost promotion pass unobserved — " +
        "note was $note",
      note != null && note.contains("demo.Lost\$lambda-3"),
    )
    assertTrue(
      "a reload that lost nothing must carry no note at all",
      (route(candidate = candidate()) as IosDeltaRoute.Ship).note == null,
    )
  }

  @Test fun `the crash-cell refusal refuses a lost promotion into an early-return callee, and nothing else`() {
    // Only one shape crashes: an edit that drops a `@Composable` lambda declaration (`promotionLost`
    // non-empty) in a body that calls a composable excluded for `EARLY_RETURN_GROUP_EXIT`. Every other
    // shape lands, and refusing one of them would be a coverage loss rather than a fix.
    // The crash cell: SCREEN lost a promoted lambda and calls an EARLY_RETURN-excluded composable.
    val refused = route(
      candidate = candidate(
        modified = listOf(SCREEN),
        promotionLost = setOf("demo.Header\$lambda-0"),
        earlyReturnCallers = setOf(SCREEN),
      ),
    )
    val reason = (refused as? IosDeltaRoute.Fallback)?.reason
    assertTrue(
      "the crash cell must fall back, and by name — was $refused",
      reason != null && reason.contains("demo.Header\$lambda-0"),
    )

    // ...and every landing cell must still ship.
    assertFalse(
      "a literal edit loses no promotion entry — it lands correctly",
      route(candidate = candidate(earlyReturnCallers = setOf(SCREEN))) is IosDeltaRoute.Fallback,
    )
    assertFalse(
      "a shape edit with NO early-return callee lands",
      route(candidate = candidate(promotionLost = setOf("x"))) is IosDeltaRoute.Fallback,
    )
    assertFalse(
      "a shape edit whose lost entry belongs to a body that is NOT an early-return caller lands — " +
        "the crash needs both halves in the same body",
      route(
        candidate = candidate(
          modified = listOf(SCREEN),
          promotionLost = setOf("x"),
          earlyReturnCallers = setOf(CARD),
        ),
      ) is IosDeltaRoute.Fallback,
    )
  }

  @Test fun `INVARIANT — a refused gate always yields something for the shape or coverage check to answer`() {
    // A candidate exists only where the gate refused, `allowed = offending.isEmpty()` makes a refused
    // gate's `offending` non-empty, and `iosDeltaCandidateFor` puts every offending key into
    // `modified ∪ added ∪ removed`. That containment is asserted here over every shape of refusal the gate
    // can produce. If the candidate factory ever let all three fall empty, the coverage check would become
    // `∅ ⊆ carried` and the tier would ship a `Ship(changed = [])`, i.e. `0 update(s)`.
    val shapes = listOf(
      // a modified uncovered composable, the common shape
      gateFor(screenFp = "2", cardFp = "1", mapOf(SCREEN to "1", CARD to "1"), SIGNATURES),
      // a modified socket-reloadable one alongside it
      gateFor(screenFp = "2", cardFp = "2", mapOf(SCREEN to "1", CARD to "1"), SIGNATURES),
      // a pure add (the baseline has neither key)
      gateFor(screenFp = "1", cardFp = "1", emptyMap(), emptyMap()),
      // a pure remove (the baseline names a declaration the source no longer has)
      gateFor(screenFp = "1", cardFp = "1", mapOf(SCREEN to "1", CARD to "1", GONE to "1"), SIGNATURES + (GONE to "s")),
      // a signature move, which is offending for its own reason
      gateFor(screenFp = "2", cardFp = "2", mapOf(SCREEN to "1", CARD to "1"), mapOf(SCREEN to "s", CARD to "OTHER")),
    )
    for (gate in shapes) {
      assertFalse("every shape here must be a REFUSED gate, or the candidate is never built: $gate", gate.allowed)
      assertTrue("a refused gate has offending keys — that is what `allowed` means", gate.offending.isNotEmpty())
      val candidate = iosDeltaCandidateFor(gate, ELIGIBLE)
      val answerable = candidate.modified.toSet() + candidate.added + candidate.removed
      assertTrue(
        "every offending key must be answerable by the shape or coverage check, or the route can ship an empty edit: $candidate",
        answerable.containsAll(gate.offending),
      )
      assertTrue(
        "…and the candidate can therefore never be empty on all three: $candidate",
        answerable.isNotEmpty(),
      )
    }
  }

  @Test fun `a warm-restarted app is refused BEFORE anything is published`() {
    // `HotSwanReloadContainer` latches `warmRestarted` on the first embed, and `HotSwanDeltaPoll` then
    // answers `delta-superseded` to every delta for the rest of the process's life, decided before the
    // file is even read. Publishing anyway would add a `deltaack` wait to every following full reload.
    assertRefused(
      route(warmRestartedImage = "0x33d540d0@hotswanreloadrev1"),
      "already warm-restarted onto a delivered framework",
    )
    // ...and the reason names the image, because "restart the app" is only actionable if it says which world
    // the app is in.
    val reason = (route(warmRestartedImage = "0x1@hotswanreloadrev1") as IosDeltaRoute.Fallback).reason
    assertTrue(reason, reason.contains("0x1@hotswanreloadrev1"))
    assertTrue("…and it says what to do about it", reason.contains("restart the app"))
    // Nothing said it warm-restarted, so the tier is untouched.
    assertTrue(route(warmRestartedImage = null) is IosDeltaRoute.Ship)
  }

  @Test fun `a resident delta that did not apply hands an edit the gate allowed back to the instant reload`() {
    // Without the resident rule the gate would have pushed this edit instantly. Reported as the Fast leg's miss, it
    // would go to the full reload instead, which also latches the delta tier off for the rest of the app's life.
    val flat = taskCode().replace(Regex("""\s+"""), " ")
    val ship = flat.indexOf("val applied = routeAndShipIosReloadDelta(")
    val handBack = flat.indexOf(
      "if (resident != null && (push as? OpStreamPushResult.NotApplicable)?.instantAllowed == true) { iosResidentUnavailable(",
    )
    val miss = flat.indexOf("fastFallbackReport( reason = reason,")
    assertTrue("the three sites exist: $ship $handBack $miss", ship > 0 && handBack > 0 && miss > 0)
    assertTrue("after the delta did not apply, and before the miss is reported", handBack in (ship + 1) until miss)
    assertTrue("…and it returns, so no miss follows it", flat.indexOf("return null", handBack) < miss)
  }

  @Test fun `the tier is silent unless the DECLARATION GATE is what refused`() {
    // A `NotApplicable` about the evidence (no port file, no manifest, an unreadable one, a cross-module
    // duplicate key, a stale provenance) carries no candidate, and a delta shipped on one of those would
    // be shipped without knowing what it is shipping for.
    assertRefused(route(candidate = null), "no named edit for a delta to carry")
  }

  @Test fun `no container means no wait, because nothing would ever load it`() {
    // The container's own one-second timer is what discovers, judges and loads a delta. Without one the
    // image sits in `Documents` forever and the ack wait is pure loss, added to the full reload that
    // then runs anyway.
    assertRefused(route(containerPresent = false), "no HotSwan reload container")
  }

  @Test fun `an unwired tier and an unnamed delta each refuse by their own name`() {
    assertRefused(route(delta = null), InterpreterCompilerGradlePlugin.PROP_IOS_DYNAMIC_CACHE)
    assertRefused(route(carried = emptyList()), InterpreterCompilerGradlePlugin.PROP_IOS_DELTA_DECLS)
  }

  @Test fun `the artifact itself is still checked, and its reason is passed through`() {
    assertRefused(route(absence = "the reload delta at /x is empty."), "is empty")
  }

  @Test fun `every refusal names something — a reason a developer can act on`() {
    // In its weakest, most mechanical form: no arm may return a blank or a bare
    // "unavailable". Every one of them is read out loud to the user on the fall-back line.
    val arms = listOf(
      route(delta = null),
      route(built = null),
      route(built = IosDeltaStageRecord(1, null)),
      route(absence = "the reload delta at /x/hotswan-reload-delta.dylib is empty."),
      route(staleInput = "shared.klib"),
      route(carried = emptyList()),
      route(candidate = null),
      route(containerPresent = false),
      route(warmRestartedImage = "0x1@hotswanreloadrev1"),
      route(candidate = candidate(modified = listOf(SCREEN), added = listOf(CARD))),
      route(candidate = candidate(modified = listOf(SCREEN), eligible = emptySet())),
      route(carried = listOf(SCREEN), candidate = candidate(modified = listOf(SCREEN, CARD), eligible = setOf(SCREEN, CARD))),
    )
    assertEquals("every arm must be exercised", 12, arms.size)
    for (arm in arms) {
      val reason = (arm as? IosDeltaRoute.Fallback)?.reason ?: fail("expected a refusal, got $arm").let { "" }
      assertTrue("a refusal must say something: '$reason'", reason.length > 20)
    }
  }

  // ── a delta that cannot be built is a fall-back, never a red build ──────────────────────────

  @Test fun `a konanc failure falls back by name and never fails the reload`() {
    // `konanc -Xfile-to-cache` can exit 2 for a composable whose body reads a top-level `val` declared in
    // its own file (`No file for [ File '.../hotswanInstallDeltaV1.kt' <- .../SpaceNight ]`). A tier that
    // cannot apply must fall back with a named reason, not take the build down with it.
    val code = deltaTaskCode()
    val body = code.substringAfter("internal fun buildIosReloadDelta(").substringBefore("\n}")
    assertTrue(
      "the build proper must be wrapped, so a konanc/install_name_tool/codesign failure is a refusal",
      body.replace(Regex("""\s+"""), " ").contains("val built = runCatching { val delta = newDriver().buildDelta(purpose)"),
    )
    assertTrue("…and the refusal must be NAMED", body.contains("iosReloadDeltaBuildFailureReason(failure)"))
    assertTrue(
      "…and it must leave NOTHING at the published path",
      body.replace(Regex("""\s+"""), " ").contains("discardStaleIosReloadDelta(staging) discardStaleIosReloadDelta(relocated)"),
    )
    // The reason itself has to diagnose, because a note carries no stack trace.
    val reason = iosReloadDeltaBuildFailureReason(
      RuntimeException("HotSwan iOS: konanc could not build a reload delta (exit 2, 3021ms)\nsecond line"),
    )
    assertTrue(reason, reason.contains("konanc could not build a reload delta"))
    assertFalse("one line, not a screenful: $reason", reason.contains("second line"))
    assertTrue("…and it must say what happens instead", reason.contains("falls back to the full leg"))
    // A throwable with no message at all still names something rather than reading as a blank.
    // The compiler's own line is what diagnoses a build failure. The `check(...)` that raises it writes a
    // long prose hint first and appends konanc's output after it, and the hint alone is longer than the
    // head limit, so taking only the first line would hide the real `No file for ... PaperCream`.
    val withCompilerOutput = iosReloadDeltaBuildFailureReason(
      IllegalStateException(
        "HotSwan iOS: konanc could not build a reload delta (exit 2). " + "x".repeat(600) + "\n" +
          "exception: java.lang.IllegalStateException: No file for [ File 'entry.kt' <- demo/PaperCream ]",
      ),
    )
    assertTrue(
      "the compiler's own diagnostic must survive the head limit, got: $withCompilerOutput",
      withCompilerOutput.contains("No file for") && withCompilerOutput.contains("PaperCream"),
    )
    // ...and a failure whose later lines say nothing new is unchanged: no empty "compiler said:" tail.
    assertTrue(
      !iosReloadDeltaBuildFailureReason(IllegalStateException("just a head\nand some prose"))
        .contains("compiler said"),
    )
    assertTrue(iosReloadDeltaBuildFailureReason(IllegalStateException()).contains("IllegalStateException"))
    // The cause chain is walked: konanc's own words are usually one level down.
    assertTrue(
      iosReloadDeltaBuildFailureReason(RuntimeException(null as String?, IllegalStateException("the real cause")))
        .contains("the real cause"),
    )
  }

  // ── the produced image has to be a delta, not merely a file ────────────────────────────────
  //
  // Both fixtures below are `nm -u` output of deltas built by `konanc` against an app's dynamic-cache closure,
  // one carried declaration each.

  /** `nm -u` of a sound delta: `ProbeControl()`, a body with nothing but literals in it. */
  private val soundImageNm = """
    _EnterFrame
    _Kotlin_mm_safePointFunctionPrologue
    _kclass:androidx.compose.runtime.Composer
    _kfun:androidx.compose.ui.graphics#Color(kotlin.Long){}androidx.compose.ui.graphics.Color
    _kfun:com.skydoves.compose.hotswan.reload.HotSwanBlocks#installNative(kotlin.Int;kotlin.Any;kotlin.Int;kotlin.Boolean){}kotlin.Boolean
    dyld_stub_binder
  """.trimIndent()

  @Test fun `a sound image is not refused`() {
    assertNull(iosReloadDeltaImageRefusal(nmSucceeded = true, nmOutput = soundImageNm))
  }

  @Test fun `an image that imports no installNative installs NOTHING and is refused by name`() {
    // What the compiler emits when it refuses to carry a declaration: `hotswanInstallDeltaV1() = 0`.
    // It may not report an error instead: that pass runs inside the app module's own
    // `compileKotlin<Target>`, and an error there fails the build the reload itself depends on. So the
    // empty entry is the refusal, and this is the only thing that can see it: an entry that installs
    // nothing exports exactly the same symbol as one that installs three.
    val reason = iosReloadDeltaImageRefusal(
      nmSucceeded = true,
      nmOutput = soundImageNm.lineSequence().filterNot { "installNative" in it }.joinToString("\n"),
    )
    assertNotNull("an image that installs nothing must be refused", reason)
    assertTrue(reason!!, reason.contains("installs NOTHING"))
    assertTrue("…and it must point at the log line that says WHY", reason.contains("reload delta cannot carry"))
    assertTrue("…and it must say what happens instead", reason.contains("full leg"))
  }

  @Test fun `an image carrying an unresolved-reference stub is refused, and importing installNative does not save it`() {
    // Why the two checks are not redundant: this is `nm -u` of a delta whose body called a same-file
    // `private @Composable` (the `XxxScreen` -> `private XxxScreenContent` idiom). It built, exported the
    // entry, relocated and signed, and Kotlin/Native had replaced the call with a throwing stub. It does
    // import `installNative`, so the emptiness check cannot see it: it installs a body that throws on
    // first render.
    val partiallyLinkedNm = soundImageNm +
      "\n_kfun:kotlin.internal#throwIrLinkageError(kotlin.String?){}kotlin.Nothing"
    val reason = iosReloadDeltaImageRefusal(nmSucceeded = true, nmOutput = partiallyLinkedNm)
    assertNotNull("a partially-linked image must be refused", reason)
    assertTrue(reason!!, reason.contains("throwIrLinkageError"))
    assertTrue("…and it must name the commonest cause", reason.contains("`private` declaration of its own file"))
    assertTrue("…and it must say the image would throw rather than merely be odd", reason.contains("throw"))
  }

  @Test fun `an nm that could not be read is the SAME refusal — this witness fails closed`() {
    val reason = iosReloadDeltaImageRefusal(nmSucceeded = false, nmOutput = "")
    assertNotNull("unreadable is not sound", reason)
    assertTrue(reason!!, reason.contains("could not be read"))
    // An empty-but-successful read is refused too, by the emptiness arm, never waved through.
    assertNotNull(iosReloadDeltaImageRefusal(nmSucceeded = true, nmOutput = ""))
  }

  @Test fun `the image refusal is CONSULTED by the driver, on the produced artifact`() {
    // The pure function is worthless if nothing calls it. Pinned at the one place that has the image in
    // hand and still owns the `.staging` commit point, so a refusal leaves nothing at the published path.
    val driver = repoFile("interpreter-compiler-gradle/$DRIVER_SOURCE_REL").readText()
    val flat = driver.replace(Regex("""\s+"""), " ")
    assertTrue(
      "the driver must read the image's UNDEFINED symbols — `nm -gU` answers a different question",
      flat.contains("""IosMachOTools.run(listOf("nm", "-u", delta.path))"""),
    )
    assertTrue(
      "…and hand both facts to the pure refusal",
      flat.contains("iosReloadDeltaImageRefusal(undefined.succeeded, undefined.output)"),
    )
    assertTrue(
      "…and THROW on it, so `produceDelta`'s runCatching discards the staging file and publishes nothing",
      flat.contains("""?.let { throw GradleException("HotSwan iOS: ${'$'}it") }"""),
    )
    assertTrue(
      "…inside requireEntryExport, which is called BEFORE the artifact is returned to be published",
      driver.substringAfter("private fun requireEntryExport").contains("iosReloadDeltaImageRefusal"),
    )
  }

  // ── the ack ────────────────────────────────────────────────────────────────────────────────

  @Test fun `only delta-installed is a success, and an unknown token is never one`() {
    assertEquals(IosDeltaVerdict.INSTALLED, parseDeltaAck("delta-installed img-7 1755100000000")?.verdict)
    assertNull("iosDeltaRefusalReason", iosDeltaRefusalReason(IosDeltaVerdict.INSTALLED))
    for (verdict in IosDeltaVerdict.entries - IosDeltaVerdict.INSTALLED) {
      assertNotNull("`${verdict.token}` must refuse", iosDeltaRefusalReason(verdict))
    }
    // A newer container that grows a new verdict reads as not proven on this host, never as a green.
    assertNull(parseDeltaAck("delta-teleported img-7 1"))
    assertNull(parseDeltaAck(null))
    assertNull(parseDeltaAck("   "))
    // The framework vocabulary is a different token space, and neither reader may accept the other's.
    assertNull("a framework verdict is not a delta verdict", parseDeltaAck("consumed img-7 1"))
    assertNull("…and the converse", parseDeliveryAck("delta-installed img-7 1"))
  }

  @Test fun `the delta ack is a different FILE from the framework ack`() {
    // Load-bearing, not tidiness: a delta token written into the framework's ack turns a `.framework`
    // delivery that really was `consumed` into an unknown token (unproven) on this very host.
    assertFalse(HOTSWAN_DELTA_ACK_NAME == HOTSWAN_CONTAINER_ACK_NAME)
    assertEquals("hotswan_v2_container.delta.ack", HOTSWAN_DELTA_ACK_NAME)
  }

  @Test fun `the ack wait refuses the PREVIOUS verdict, and gives up rather than hanging`() {
    var now = 0L
    var text: String? = "delta-installed old 1" // the previous delta's verdict, still on disk
    val waited = awaitContainerAck(
      staleText = text,
      timeoutMs = 400,
      pollIntervalMs = 100,
      now = { now },
      sleep = { now += it },
      read = { text },
      parse = ::parseDeltaAck,
    )
    assertNull("an unchanged file is the PREVIOUS delivery's verdict and must not pass as this one's", waited)
    assertTrue("…and the wait terminates at the deadline", now >= 400)

    now = 0L
    val stale = text
    text = "delta-inst" // a torn write: changed, but not yet parseable
    val torn = awaitContainerAck(
      staleText = stale,
      timeoutMs = 400,
      pollIntervalMs = 100,
      now = { now },
      sleep = {
        now += it
        if (now >= 200) text = "delta-installed new 2"
      },
      read = { text },
      parse = ::parseDeltaAck,
    )
    assertEquals("a half-written verdict is re-polled, never read as UNKNOWN", IosDeltaVerdict.INSTALLED, torn?.verdict)
  }

  // ── the lost race, and the notice that ends it ─────────────────────────────────────────────

  /**
   * A verdict that lands just past the blind budget must not be lost. Routing an accepted delta to the
   * full leg means a warm restart, after which the runtime latches `delta-superseded` and refuses every
   * delta for the life of the process, so one lost race ends the session's fast phase, not one save.
   *
   * The two calls below are the same device timeline. The only difference is whether the host understands
   * the container's "taken, verdict withheld" notice: delete the two arguments and the second assertion
   * fails with the first one's answer.
   */
  @Test fun `a verdict past the blind budget is LOST without the notice and WON with it`() {
    fun run(understandsNotice: Boolean): IosDeltaAck? {
      var now = 0L
      // The device: adopts at 1.2 s and says so, then settles a very late tick at 5.2 s.
      val read = {
        when {
          now >= 5_200 -> "delta-installed img-7 5200"
          now >= 1_200 -> "$IOS_DELTA_PENDING_TOKEN img-7 1200"
          else -> null
        }
      }
      return awaitContainerAck(
        staleText = null,
        timeoutMs = IOS_DELTA_ACK_TIMEOUT_MS,
        pollIntervalMs = IOS_DELIVERY_ACK_POLL_MS,
        now = { now },
        sleep = { now += it },
        read = read,
        parse = ::parseDeltaAck,
        working = { if (understandsNotice) iosIsDeltaPendingNotice(it) else false },
        workingGraceMs = if (understandsNotice) IOS_DELTA_PENDING_GRACE_MS else 0,
      )
    }

    assertNull(
      "the blind budget gives up at 4 s on a delta the device had already taken — the case the notice exists for",
      run(understandsNotice = false),
    )
    assertEquals(
      "…and a host that heard the device say it was still judging reads the verdict it was waiting for",
      IosDeltaVerdict.INSTALLED,
      run(understandsNotice = true)?.verdict,
    )
  }

  /**
   * The extension is a bound, not an open door: a notice that is never followed by a verdict must still
   * end the wait, and must end it once. Re-arming on every poll (the obvious mis-implementation, since the
   * notice sits in the file until the verdict replaces it) would slide the deadline forward forever and
   * hang the developer's build on an app that had crashed the instant after it installed.
   */
  @Test fun `the notice extends the wait ONCE, and the total is bounded`() {
    var now = 0L
    val waited = awaitContainerAck(
      staleText = null,
      timeoutMs = IOS_DELTA_ACK_TIMEOUT_MS,
      pollIntervalMs = IOS_DELIVERY_ACK_POLL_MS,
      now = { now },
      sleep = { now += it },
      // The app took the delta at 1.2 s and then died: the notice sits there for ever.
      read = { if (now >= 1_200) "$IOS_DELTA_PENDING_TOKEN img-7 1200" else null },
      parse = ::parseDeltaAck,
      working = ::iosIsDeltaPendingNotice,
      workingGraceMs = IOS_DELTA_PENDING_GRACE_MS,
    )
    assertNull("a notice is not a verdict, so this still refuses", waited)
    assertTrue("…it did wait longer than the blind budget", now > IOS_DELTA_ACK_TIMEOUT_MS)
    assertTrue(
      "…and it terminated, inside timeout + ONE grace (a per-poll re-arm would never return): $now",
      now <= IOS_DELTA_ACK_TIMEOUT_MS + IOS_DELTA_PENDING_GRACE_MS + IOS_DELIVERY_ACK_POLL_MS,
    )
  }

  /**
   * The notice can never become a green. It is kept out of [IosDeltaVerdict] precisely so that the
   * function which decides success ([iosDeltaRefusalReason], total over the enum) cannot reach it at all.
   */
  @Test fun `the pending notice is not a verdict on any reader, in either vocabulary`() {
    assertTrue(iosIsDeltaPendingNotice("delta-pending img-7 1755100000000"))
    assertTrue("trailing content and whitespace do not change the first token", iosIsDeltaPendingNotice("  delta-pending  img-7 1 \n"))
    assertFalse(iosIsDeltaPendingNotice(null))
    assertFalse(iosIsDeltaPendingNotice("   "))
    assertFalse("a prefix is not the token", iosIsDeltaPendingNotice("delta-pending-ish img-7 1"))
    // It parses as nothing in either token space, so no reader can act on it as an answer.
    assertNull("the delta reader maps it to UNKNOWN, i.e. not proven", parseDeltaAck("delta-pending img-7 1"))
    assertNull("the framework reader too", parseDeliveryAck("delta-pending img-7 1"))
    assertNull("and it is deliberately NOT a verdict token", IosDeltaVerdict.ofToken(IOS_DELTA_PENDING_TOKEN))
    // ...and no verdict is ever mistaken for the notice.
    for (verdict in IosDeltaVerdict.entries) {
      assertFalse("`${verdict.token}` is an answer, not a notice", iosIsDeltaPendingNotice("${verdict.token} img 1"))
    }
  }

  /**
   * The framework leg's wait cannot be extended: it has no writer for this notice, its wait sits after
   * the relink rather than in front of a fallback, and its budget is already 12 s.
   */
  @Test fun `the framework ack wait cannot be extended by anything`() {
    var now = 0L
    val waited = awaitDeliveryAck(
      staleText = null,
      timeoutMs = 400,
      pollIntervalMs = 100,
      now = { now },
      sleep = { now += it },
      read = { "$IOS_DELTA_PENDING_TOKEN img-7 1" },
    )
    assertNull(waited)
    assertTrue("…and it stopped at its own deadline, with no grace of any kind: $now", now <= 500)
    // The default is off, so the framework leg's loop has no extension at all.
    val loop = taskCode().substringAfter("internal fun <T : Any> awaitContainerAck(").substringBefore("\n}\n")
    assertTrue("the notice must be opt-in", loop.contains("working: (String) -> Boolean = { false }"))
    assertTrue("…and the grace with it", loop.contains("workingGraceMs: Long = 0"))
    assertTrue(
      "…and `working` must be unreachable when the grace is 0, so the framework leg cannot even call it",
      loop.contains("if (!extended && workingGraceMs > 0 && working(text))"),
    )
    assertTrue(
      "…and the extension is latched, so a notice that never resolves cannot slide the deadline forever",
      loop.contains("extended = true") && loop.contains("deadline = maxOf(deadline, now() + workingGraceMs)"),
    )
    assertTrue(
      "…and it only ever moves the deadline FORWARD",
      loop.contains("maxOf(deadline, now() + workingGraceMs)"),
    )
  }

  /**
   * The timeout sentence must match what happened: "the app never reported what it did with it" is false
   * when the app did report the notice, so the host needs two sentences.
   */
  @Test fun `the timeout says which true thing happened, and refuses either way`() {
    val silent = iosDeltaNoVerdictReason(taken = false)
    val taken = iosDeltaNoVerdictReason(taken = true)
    assertTrue("the silent case keeps the sentence it has always printed", silent.contains("never reported what it did with it"))
    assertTrue("…naming the blind budget", silent.contains("${IOS_DELTA_ACK_TIMEOUT_MS}ms"))
    assertFalse("the app DID report, so this must not say otherwise", taken.contains("never reported"))
    assertTrue("…it says what the app actually did", taken.contains("took the delta"))
    assertTrue(
      "…and names the budget it really waited, not the blind half of it",
      taken.contains("${IOS_DELTA_ACK_TIMEOUT_MS + IOS_DELTA_PENDING_GRACE_MS}ms"),
    )
    // Both refuse: the route is the same, only the sentence differs.
    val route = memberBody("internal fun routeAndShipIosReloadDelta(")
    assertTrue(
      "no verdict is no proof, so the reload still falls back whichever sentence is printed",
      route.contains("iosDeltaNoVerdictReason(push.taken).takeIf { push.ack == null }"),
    )
  }

  /**
   * The wiring, pinned: the delta ship must actually pass the notice and the grace, and the token must be
   * the same string in the two Gradle builds that speak it (`hotswan-ios` is a separate build, so the
   * constant is duplicated and only a test can hold them together).
   */
  @Test fun `the delta ship wires the notice, and both builds spell the token identically`() {
    val ship = memberBody("private fun shipIosReloadDelta(")
    assertTrue("the wait must be told how to recognise the notice", ship.contains("working = { text -> iosIsDeltaPendingNotice(text)"))
    assertTrue("…and how long it may spend on it", ship.contains("workingGraceMs = IOS_DELTA_PENDING_GRACE_MS"))
    assertTrue("…and it must carry out what the device said, for the sentence", ship.contains("IosDeltaPush(ack = ack, taken = taken)"))

    assertEquals("delta-pending", IOS_DELTA_PENDING_TOKEN)
    val delivery = runtimeSource("hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeltaDelivery.kt")
    assertTrue(
      "the runtime must spell the token exactly as this host reads it",
      delivery.contains("""internal const val HOTSWAN_DELTA_PENDING_TOKEN: String = "$IOS_DELTA_PENDING_TOKEN""""),
    )
    val poll = runtimeSource("hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeltaPoll.kt")
    assertTrue(
      "…and it must be written by the arm that WITHHOLDS the verdict, not by any other",
      poll.contains("if (watched.isEmpty()) announce(HotSwanDeltaVerdict.INSTALLED) else notePending()"),
    )
  }

  @Test fun `the delta ack deadline is far shorter than the framework one, and that is the point`() {
    // The framework leg waits after it has already spent the relink and the copy. This wait sits in
    // front of a fallback: every millisecond here is added to the full reload that then runs.
    assertTrue(
      "a delta wait as long as the framework's would make a failed delta cost more than it saves",
      IOS_DELTA_ACK_TIMEOUT_MS < IOS_DELIVERY_ACK_TIMEOUT_MS,
    )
    assertEquals(4_000L, IOS_DELTA_ACK_TIMEOUT_MS)
  }

  // ── the gate's new facts ───────────────────────────────────────────────────────────────────

  /**
   * A refused body edit must say why. The generic `edit not instant-reloadable yet: [...]` reads as
   * "HotSwan cannot handle this composable", while the truth is one of two nameable halves of
   * `covered ∧ adapterEligible`, both of which the gate already holds.
   */
  @Test fun `an uncovered body edit says the producer could not express it, and names it`() {
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(key = SCREEN, fp = "2", covered = false, sigFp = "s")),
      baseline = mapOf(SCREEN to "1"),
      adapterEligible = setOf(SCREEN), // the adapter did make a site; the producer is the failing half
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertFalse(gate.allowed)
    assertEquals(listOf(SCREEN), gate.notCovered)
    assertTrue("the split is explanatory — it is still offending", gate.offending.contains(SCREEN))
    assertTrue("and it must not be filed as the adapter's fault", gate.noAdapterSite.isEmpty())
    val reason = fastGateRefusalReason(gate)
    assertTrue("must name the producer half:\n$reason", reason.contains("producer could not express"))
    assertTrue("must name the declaration:\n$reason", reason.contains(SCREEN))
    assertFalse("and must NOT fall back to the generic sentence:\n$reason", reason.contains("not instant-reloadable yet"))
  }

  @Test fun `a covered edit with no adapter site says so, and says why pushing it would go stale`() {
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(key = SCREEN, fp = "2", covered = true, sigFp = "s")),
      baseline = mapOf(SCREEN to "1"),
      adapterEligible = emptySet(), // covered, but nothing on device would read the stream
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertFalse(gate.allowed)
    assertEquals(listOf(SCREEN), gate.noAdapterSite)
    assertTrue("and it must not be filed as the producer's fault", gate.notCovered.isEmpty())
    val reason = fastGateRefusalReason(gate)
    assertTrue("must name the adapter half:\n$reason", reason.contains("no reload adapter site"))
    assertTrue(
      "pushing a covered-but-unadapted body is the silent-stale bug, so the message must say the " +
        "screen would stay stale rather than sound like a capability gap:\n$reason",
      reason.contains("stale"),
    )
  }

  /**
   * The two specific branches are gated on accounting for the whole offending set: a mix has no single
   * true reason, so it keeps the generic sentence (with a tail counting each half).
   */
  @Test fun `a mixed refusal keeps the generic sentence byte-for-byte`() {
    val mixed = fastReloadGate(
      current = listOf(
        ReloadableDecl(key = SCREEN, fp = "2", covered = false, sigFp = "s"),
        ReloadableDecl(key = CARD, fp = "2", covered = true, sigFp = "s"),
      ),
      baseline = mapOf(SCREEN to "1", CARD to "1"),
      adapterEligible = setOf(SCREEN), // SCREEN: producer half; CARD: adapter half
      baselineSignatures = mapOf(SCREEN to "s", CARD to "s"),
    )
    assertEquals(listOf(SCREEN), mixed.notCovered)
    assertEquals(listOf(CARD), mixed.noAdapterSite)
    assertEquals(
      "two different halves at once has no single true reason; the tail counts both",
      "edit not instant-reloadable yet: [$SCREEN, $CARD] " +
        "(mixed: 1 not expressible by the producer, 1 with no adapter site)",
      fastGateRefusalReason(mixed),
    )

    // A key in the baseline and absent from `current` is a removal and gets the removal sentence. The
    // `else -> Unit` arm in the coverage attribution is unreachable by construction (a modified key must
    // be in `currentFp`, built from `current`, so its `covered` flag always exists); it is a defensive
    // default, not something a test can cover.
    val removalNotUnknown = fastReloadGate(
      current = emptyList(),
      baseline = mapOf(SCREEN to "1"),
      adapterEligible = setOf(SCREEN),
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertEquals(listOf(SCREEN), removalNotUnknown.removed)
    assertTrue(removalNotUnknown.notCovered.isEmpty() && removalNotUnknown.noAdapterSite.isEmpty())
    assertTrue(fastGateRefusalReason(removalNotUnknown).contains("no uninstall"))
  }

  /**
   * A declaration appearing or disappearing (including every rename, which is one of each) must be named
   * as such, not as "edit not instant-reloadable yet", which sounds like the composable is unsupported.
   */
  @Test fun `an added declaration says it has no site yet, a removed one says there is no uninstall`() {
    val addOnly = fastReloadGate(
      current = listOf(
        ReloadableDecl(key = SCREEN, fp = "1", covered = true, sigFp = "s"),
        ReloadableDecl(key = CARD, fp = "1", covered = true, sigFp = "s"),
      ),
      baseline = mapOf(SCREEN to "1"), // CARD is new
      adapterEligible = setOf(SCREEN, CARD),
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertEquals(listOf(CARD), addOnly.added)
    fastGateRefusalReason(addOnly).let {
      assertTrue("must say the site does not exist yet:\n$it", it.contains("no reloadable site"))
      assertTrue("must name it:\n$it", it.contains(CARD))
      assertFalse("must not fall back to the generic sentence:\n$it", it.contains("not instant-reloadable yet"))
    }

    val removeOnly = fastReloadGate(
      current = listOf(ReloadableDecl(key = SCREEN, fp = "1", covered = true, sigFp = "s")),
      baseline = mapOf(SCREEN to "1", CARD to "1"), // CARD is gone
      adapterEligible = setOf(SCREEN, CARD),
      baselineSignatures = mapOf(SCREEN to "s", CARD to "s"),
    )
    assertEquals(listOf(CARD), removeOnly.removed)
    fastGateRefusalReason(removeOnly).let {
      assertTrue("must name the install/uninstall asymmetry:\n$it", it.contains("no uninstall"))
      assertFalse(it, it.contains("not instant-reloadable yet"))
    }
  }

  /** A rename is one add plus one remove, the case the generic sentence served worst. */
  @Test fun `a rename is named as a declaration-set change, not as an unsupported composable`() {
    val renamed = fastReloadGate(
      current = listOf(ReloadableDecl(key = CARD, fp = "1", covered = true, sigFp = "s")),
      baseline = mapOf(SCREEN to "1"),
      adapterEligible = setOf(SCREEN, CARD),
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertEquals(listOf(CARD), renamed.added)
    assertEquals(listOf(SCREEN), renamed.removed)
    val why = fastGateRefusalReason(renamed)
    assertTrue("must describe the SET moving:\n$why", why.contains("set of declarations changed"))
    assertTrue("must count both sides:\n$why", why.contains("1 added") && why.contains("1 removed"))
    assertFalse("must not read as an unsupported composable:\n$why", why.contains("not instant-reloadable yet"))
  }

  /**
   * An add mixed with a modified-but-unreloadable declaration has no single true reason, so it keeps
   * the generic sentence.
   */
  @Test fun `an add mixed with an uncovered modification keeps the generic sentence`() {
    val mixed = fastReloadGate(
      current = listOf(
        ReloadableDecl(key = SCREEN, fp = "2", covered = false, sigFp = "s"), // modified + uncovered
        ReloadableDecl(key = CARD, fp = "1", covered = true, sigFp = "s"), // added
      ),
      baseline = mapOf(SCREEN to "1"),
      adapterEligible = setOf(SCREEN, CARD),
      baselineSignatures = mapOf(SCREEN to "s"),
    )
    assertEquals(listOf(CARD), mixed.added)
    assertTrue(mixed.notCovered.contains(SCREEN))
    assertEquals(
      "edit not instant-reloadable yet: [$CARD, $SCREEN] (mixed: 1 added, 1 not expressible by the producer)",
      fastGateRefusalReason(mixed),
    )
  }

  @Test fun `the gate splits added and removed out of offending, without moving allowed`() {
    val gate = fastReloadGate(
      // SCREEN is the tier's premise in one row: the adapter made a `blockFor` site for it
      // (`adapterEligible`) but the op-stream producer could not convert its body (`covered = false`), so
      // the socket path refuses it and it lands in `offending` as a modified declaration, exactly what a
      // compiled delta body can carry.
      current = listOf(
        ReloadableDecl(key = SCREEN, fp = "2", covered = false, sigFp = "s"),
        ReloadableDecl(key = CARD, fp = "1", covered = true, sigFp = "s"),
      ),
      baseline = mapOf(SCREEN to "1", "o.p.Gone()" to "1"),
      adapterEligible = setOf(SCREEN, CARD),
      baselineSignatures = mapOf(SCREEN to "s", "o.p.Gone()" to "s"),
    )
    assertFalse(gate.allowed)
    assertEquals(listOf(CARD), gate.added)
    assertEquals(listOf("o.p.Gone()"), gate.removed)
    assertTrue("the split is explanatory — every one is still offending", gate.offending.containsAll(gate.added + gate.removed))
    // ...and the modified remainder is what the routing reads as the delta's candidate set.
    assertEquals(listOf(SCREEN), iosDeltaCandidateFor(gate, ELIGIBLE).modified)
  }

  // ── the coverage gate must see everything that moved ─────────────────────────────────────────

  @Test fun `a socket-reloadable edit in the SAME save is not silently discarded`() {
    // BigScreen is `covered = false` (the producer could not convert its body), so the socket path
    // refuses it and it lands in `offending`. CardTag is covered and adapter-eligible, so the socket path
    // would have carried it: the gate files it under `changedReloadable`. Both moved in one save.
    //
    // `changedReloadable` is not "already handled": this gate runs before the socket attempt, so a
    // refused gate pushed nothing for either. A candidate built as `offending - added - removed` would
    // drop CardTag, ship a delta carrying only BigScreen and report an instant reload while CardTag still
    // renders its old body.
    val gate = fastReloadGate(
      current = listOf(
        ReloadableDecl(key = SCREEN, fp = "2", covered = false, sigFp = "s"),
        ReloadableDecl(key = CARD, fp = "2", covered = true, sigFp = "s"),
      ),
      baseline = mapOf(SCREEN to "1", CARD to "1"),
      adapterEligible = ELIGIBLE,
      baselineSignatures = mapOf(SCREEN to "s", CARD to "s"),
    )
    assertFalse(gate.allowed)
    assertEquals(listOf(SCREEN), gate.offending)
    assertEquals("the same save moved one the SOCKET would have carried", listOf(CARD), gate.changedReloadable)

    val candidate = iosDeltaCandidateFor(gate, ELIGIBLE)
    assertEquals(
      "`modified` means the fingerprint moved — not which path would have carried it",
      setOf(SCREEN, CARD),
      candidate.modified.toSet(),
    )
    // Must not be `Ship(carried=[BigScreen], changed=[BigScreen])`.
    assertRefused(route(carried = listOf(SCREEN), candidate = candidate), "does not carry 1 declaration(s)")
  }

  @Test fun `the steady state after a ship refuses instead of discarding, save after save`() {
    // Nothing promotes the gate baseline after a delta ship (not `promoteBaselineFingerprint`, whose one
    // caller is the framework copy, not a socket `Applied`, not the fast task), so a shipped declaration
    // stays `modified` for the rest of the session. A later save must therefore refuse rather than re-ship
    // the same delta and silently discard what the developer actually edited.
    val baseline = mapOf(SCREEN to "1", CARD to "1")
    val signatures = mapOf(SCREEN to "s", CARD to "s")

    // Save 1: only BigScreen moves. The delta carries it; this is the case the tier exists for.
    val save1 = gateFor(screenFp = "2", cardFp = "1", baseline, signatures)
    assertTrue(route(carried = listOf(SCREEN), candidate = iosDeltaCandidateFor(save1, ELIGIBLE)) is IosDeltaRoute.Ship)

    // Save 2: the same baseline, because nothing promoted it, and now CardTag moves too. BigScreen is
    // still `modified` against the baseline: that is the steady state, and it is deliberate.
    val save2 = gateFor(screenFp = "2", cardFp = "2", baseline, signatures)
    assertEquals("the shipped key never stops looking modified", listOf(SCREEN), save2.offending)
    assertEquals(listOf(CARD), save2.changedReloadable)
    assertRefused(
      route(carried = listOf(SCREEN), candidate = iosDeltaCandidateFor(save2, ELIGIBLE)),
      "does not carry 1 declaration(s)",
    )

    // ...and the loop terminates rather than repeating: that refusal is the fall-back, the fall-back is the
    // full leg, and the full leg is the one thing that promotes the baseline. The next save starts clean.
    // The alternative exit is real too: name both declarations and the delta carries both.
    val both = route(carried = listOf(SCREEN, CARD), candidate = iosDeltaCandidateFor(save2, ELIGIBLE))
    assertEquals(setOf(SCREEN, CARD), (both as IosDeltaRoute.Ship).changed.toSet())
  }

  @Test fun `a delta ship deliberately does NOT promote the gate baseline`() {
    // The decision, pinned so it is a decision and not an omission. Promoting on `delta-installed` would
    // trade a bounded staleness (one full reload) for an unbounded one: a promoted key is never `modified`
    // again, so a body that installed into the registry and never rendered would be invisible forever. The
    // evidence is registry residency; the baseline's contract is a whole delivery to this install (see
    // `routeAndShipIosReloadDelta`'s KDoc).
    val code = taskCode()
    assertEquals(
      "the framework copy is still the only promoter",
      1,
      Regex(Regex.escape("promoteBaselineFingerprint(documents.parentFile?.name, udidValue,")).findAll(code).count(),
    )
    val ship = memberBody("internal fun routeAndShipIosReloadDelta(")
    assertFalse(
      "a delta ship must not promote — that is what makes the tier self-healing",
      ship.contains("promoteBaselineFingerprint("),
    )
    // ...and the leg really does stop at a Ship, which is why the coverage check has to be total: no
    // fall-back report runs.
    val flat = code.replace(Regex("""\s+"""), " ")
    val appliedAt = flat.indexOf("if (applied) {")
    assertTrue("a Ship returns from the leg", appliedAt > 0)
    assertTrue(
      "…before the line the IDE keys its phase-2 full reload on",
      appliedAt < flat.indexOf("fastFallbackReport("),
    )
  }

  // ── the wiring: that the door to the decision is where it is claimed to be ───────────────────

  @Test fun `the tier is reachable ONLY from the FALLBACK arm, and only when wired`() {
    val code = taskCode()
    assertEquals(
      "exactly one call site — a second one would be a second door with its own reasoning",
      1,
      Regex(Regex.escape("routeAndShipIosReloadDelta(")).findAll(code).count() - 1, // minus the declaration
    )
    val flat = code.replace(Regex("""\s+"""), " ")
    assertTrue(
      "the call must be guarded by the artifact the FLAG-GATED wiring sets, or flag-off is not untouched",
      flat.contains("if (deltaFile.orNull != null) { val applied = routeAndShipIosReloadDelta("),
    )
    // ...and it must sit inside the FALLBACK arm, i.e. after the APPLIED arm returned. An edit the socket
    // carried must never reach the delta tier at all.
    val appliedAt = flat.indexOf("FastDecision.APPLIED ->")
    val fallbackAt = flat.indexOf("FastDecision.FALLBACK ->")
    val callAt = flat.indexOf("routeAndShipIosReloadDelta(")
    assertTrue("the delta tier is downstream of the socket path", callAt > fallbackAt)
    assertTrue(callAt > appliedAt)
    assertTrue("…and upstream of the fall-back report the IDE keys phase 2 on", callAt < flat.indexOf("fastFallbackReport("))
  }

  /**
   * Registration is not reachability. `iosUpstreamSplit` returns `upstreamTasks`, and the task's
   * copy-site must carry it, or the count is computed on every reload and reaches no line at all while
   * the split's own unit tests still pass. Pinned as source text because only the wiring is at stake.
   */
  @Test fun `the task CARRIES the split's coverage count, not merely computes it`() {
    val flat = taskCode().replace(Regex("""\s+"""), " ")
    assertTrue(
      "iosUpstreamSplit computes upstreamTasks; the copy-site must take it or no reader ever sees it",
      flat.contains("upstreamTasks = split.upstreamTasks,"),
    )
  }

  @Test fun `the candidate is born at the gate refusal and nowhere else`() {
    val code = taskCode()
    assertEquals(
      "one construction site: everything the routing trusts was established exactly there",
      1,
      Regex(Regex.escape("return IosDeltaCandidate(")).findAll(code).count(),
    )
    assertEquals(
      "…reached from exactly one place, the gate's own refusal",
      1,
      Regex(Regex.escape("iosDeltaCandidateFor(")).findAll(code).count() - 1, // minus the declaration
    )
    val flat = code.replace(Regex("""\s+"""), " ")
    val gateAt = flat.indexOf("if (!gate.allowed) {")
    val bornAt = flat.indexOf("val candidate = iosDeltaCandidateFor( gate = gate, adapterEligible = adapterEligible,")
    assertTrue("it is the gate refusal that carries it out", bornAt > gateAt)
    // ...carrying out, with it, the installs this save reverted, which its delta cannot take back alone
    // (the ship drops them first, with the literal patches of their files).
    assertTrue(
      "the refusal hands out the candidate with its stale installs",
      flat.indexOf("deltaCandidate = candidate.copy( staleInstalls = stale.toList(),") > bornAt,
    )
    assertTrue(
      "…and the literal keys of their files, read only when something is stale",
      flat.contains("staleLiteralKeys = if (stale.isEmpty()) { emptyList() } else { iosLiteralKeysOfSources("),
    )
    assertTrue("…and it is built from the gate's own measurement", flat.contains("added = gate.added,"))
    assertTrue(flat.contains("removed = gate.removed,"))
    assertTrue("…and from BOTH of the gate's changed buckets", flat.contains("modified += gate.changedReloadable"))
    // ...and the session subtraction is born in the same place, from the same fingerprints, or the gate's
    // `modified` would be the whole session's history on every save from the second onwards. Pinned as a
    // literal rather than by iterating whatever the call passes: a pin that walked the argument list
    // would stop testing a deleted argument.
    assertTrue(
      "the session subtraction is read at the one place that holds the fingerprints",
      flat.contains("current = currentFingerprints, liveImageId = expectedImageId,"),
    )
    assertEquals(
      "…and from exactly one place, for the same reason the candidate is",
      1,
      Regex(Regex.escape("iosSessionLiveDecls(")).findAll(code).count() - 1, // minus the declaration
    )
    assertTrue(
      "…against the app that is answering, not against a remembered one",
      flat.contains("liveImageId = expectedImageId, liveContainerStamp = iosContainerLaunchStamp(documents),"),
    )
    assertTrue("…and the candidate reads that one answer", flat.contains("alreadyLive = sessionLive,"))
    // ...and the same answer reaches the gate, a strictly stronger use of it: the candidate can only
    // narrow a refusal that already happened, while the gate can decline to refuse at all. Without the
    // gate's thread the save still lands, but one tier slower and with a full konanc link, so the two are
    // pinned separately.
    //
    // The existence check is not redundant with the ordering one: without the named local, `indexOf`
    // answers -1 and a bare `liveAt < gateAt` would pass.
    val liveAt = flat.indexOf("val sessionLive: Set<String> =")
    assertTrue("the answer is a named local, not an expression inlined at one call site", liveAt >= 0)
    assertTrue(
      "…computed upstream of the gate, which is what lets it WITHHOLD rather than merely narrow",
      liveAt < flat.indexOf("val gate = fastReloadGate("),
    )
    // Pinned against the gate's own argument list, not the bare `sessionLive = sessionLive,` that also
    // appears at the two revert-refusal call sites, which would keep the bare form satisfied even with
    // the gate's thread deleted.
    assertTrue(
      "…and the gate is told BEFORE it decides, not merely consulted afterwards",
      flat.contains("baselineSignatures = baselineSignatures, sessionLive = sessionLive,"),
    )
  }

  @Test fun `the carried set is what the DELTA TASK compiled, not a second reading of the property`() {
    // A carried argument re-derived from the candidate would make the coverage check compare
    // `modified ⊆ modified` (always true), so an edit would ship and report success regardless of what
    // the image contained. There is exactly one reader of `deltaInstallDecls` in a whole reload, and the
    // same value is handed to the coverage check and to the build. A call site handing the routing
    // `candidate.modified` instead is defended by consequence in `IosDeltaShipDecisionTest`.
    val code = taskCode()
    val flat = code.replace(Regex("""\s+"""), " ")
    assertEquals(
      "exactly one reader of the compile's decls, and it is the routing call",
      1,
      Regex(Regex.escape("deltaInstallDecls.getOrElse(emptyList())")).findAll(code).count(),
    )
    assertTrue(
      "the routing is handed that reader's value and nothing derived from the candidate",
      flat.contains("carried = resident?.decls ?: deltaInstallDecls.getOrElse(emptyList()),"),
    )
    // ...or, for a resident save, the decls its own compile compiled: one derived value, handed to the unit's
    // compile as its install set and written to the record the reload reads.
    val resident = repoFile("interpreter-compiler-gradle/$RESIDENT_COMPILE_SOURCE_REL").readText().replace(Regex("""\s+"""), " ")
    assertTrue(resident.contains("IosDeltaEntry.installDeclsOption(InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID, decls)"))
    assertTrue(resident.contains("return Outcome.Compiled(plan.unitKlib, generated, unit, millis, decls, absent, merged, token)"))
    assertTrue(resident.contains("decls = outcome.decls,"))
    // ...and the absent half the same way: the value the unit was compiled with, read back from the record.
    assertTrue(resident.contains("IosDeltaEntry.absentDeclsOption(InterpreterCompilerGradlePlugin.COMPILER_PLUGIN_ID, absent)"))
    assertTrue(resident.contains("absentDecls = outcome.absentDecls,"))
    assertTrue(flat.contains("val carriedAbsent = resident?.absentDecls?.toSet() ?: carriedAbsentDeclsOrEmpty()"))
    assertFalse("…and the reload task holds no second copy of the property", code.contains("deltaCarriedDecls"))
    assertFalse("…nor does the wiring set one", pluginCode().contains("deltaCarriedDecls"))
    assertEquals(
      "the wiring sets it from the COMPILE's own arguments, at one place",
      1,
      Regex(Regex.escape("task.deltaInstallDecls.set(")).findAll(pluginCode()).count(),
    )
    assertTrue(
      "…by inverting the option off `freeCompilerArgs`, never by re-reading the property",
      pluginCode().replace(Regex("""\s+"""), " ")
        .contains("task.deltaInstallDecls.set( compilation.compileTaskProvider.flatMap { compileTask -> (compileTask as org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>) .compilerOptions.freeCompilerArgs .map { IosDeltaEntry.declsFromCompilerArgs(it, COMPILER_PLUGIN_ID) } }, )"),
    )
    // The standalone task keeps its own record (a human can still type its name), and a record with no
    // image can never name declarations.
    resetHotReloadDaemonStateForTesting()
    recordIosReloadDeltaStage(RECORD_KEY, 31, null, listOf(SCREEN))
    assertEquals(emptyList<String>(), takeIosReloadDeltaStage(RECORD_KEY)?.installedDecls)
    recordIosReloadDeltaStage(RECORD_KEY, 2437, 107_072, listOf(SCREEN))
    assertEquals(listOf(SCREEN), takeIosReloadDeltaStage(RECORD_KEY)?.installedDecls)
    // ...and an empty carried set fails closed rather than shipping an unknown image.
    assertRefused(route(carried = emptyList()), InterpreterCompilerGradlePlugin.PROP_IOS_DELTA_DECLS)
  }

  @Test fun `every input the routing decision reads is COMPUTED, never fabricated`() {
    // The same question for every other input of the routing call. A gate whose inputs a call site can
    // invent is a gate that cannot fail: `absence = null` ships a delta that is not there,
    // `containerPresent = true` burns the ack timeout on every save, and a fabricated candidate ships on a
    // refusal that never established what changed.
    val ship = memberBody("internal fun routeAndShipIosReloadDelta(")
    val call = ship.substringAfter("iosDeltaRouteFor(").substringBefore("if (route is")
    for (argument in ROUTE_CALL_ARGUMENTS) {
      assertTrue("`$argument` must be computed at the call site — got: $call", call.contains(argument))
    }
  }

  @Test fun `the freshness record is taken FIRST, and exactly once`() {
    // A `take` performed late is a `take` a throw can skip, and a record that survives the build is one
    // the next reload reads and believes. Taken as the first thing the action does, used twice (the
    // routing decision and the stage line) and never re-read.
    val code = taskCode()
    assertEquals(
      1,
      Regex(Regex.escape("takeIosReloadDeltaStage(")).findAll(code).count(),
    )
    val body = memberBody("internal fun deliver()")
    val takeAt = body.indexOf("takeIosReloadDeltaStage(deltaStageKey.orNull)")
    assertTrue("the record must be taken in deliver()", takeAt > 0)
    assertTrue("…before the legs run, so nothing can survive into the next reload", takeAt < body.indexOf("deliverLegs(receipt, stages, deltaBuild)"))
    // The stage line prefers this action's own lazy build over anything an explicitly invoked
    // `hotswanIosReloadDelta<Target>` left behind, and prints no `delta=` at all when neither exists,
    // which is the user-visible statement that a socket-carried save spent nothing.
    assertTrue("…and the lazy build's own record wins", body.contains("val deltaBuilt = deltaBuild.record ?: upstreamDelta"))
    assertTrue("…and the same value still prices the stage line", body.contains("stages.add(IosStage.DELTA,"))
  }

  @Test fun `a successful ship is recorded in the host's revert witness`() {
    // `HotSwanBlocks` has install and no uninstall. Without this, the next save that reverts a
    // delta-installed edit finds the manifest back at its baseline and reports `0 update(s)` over a
    // screen still running the delta's body.
    val ship = memberBody("internal fun routeAndShipIosReloadDelta(")
    val flatShip = ship.replace(Regex("""\s+"""), " ")
    assertTrue(
      "the carried keys must enter the host record on success",
      flatShip.contains("keepIosInstalledBlocks( documents.absolutePath, imageId, ship.carried.toSet(),"),
    )
    val recordAt = ship.indexOf("keepIosInstalledBlocks(")
    assertTrue("…only after the ack proved it installed", recordAt > ship.indexOf("if (refusal != null)"))
    // ...and the session half of the same record, which is read in the opposite direction (to let the
    // next save carry less) and therefore may not be written on the ack alone. Literal pins, one per
    // fact the write is conditional on.
    assertTrue(
      "the session half is written from the same ship",
      flatShip.contains("session = iosDeltaSessionInstallsOrNull("),
    )
    assertTrue(
      "…and only when the device COUNTED every carried key in — `delta-installed` is a threshold, not a total",
      flatShip.contains("installsBefore = installsBefore,"),
    )
    val beforeAt = ship.indexOf("val installsBefore =")
    assertTrue("the before-count is read before anything is put in front of the app", beforeAt > 0)
    assertTrue(
      "…and strictly before the publish, or it would already include this image's own installs",
      beforeAt < ship.indexOf("val published = runCatching"),
    )
  }

  @Test fun `the delta arm does not claim the edit reached the SCREEN`() {
    // `delta-installed` is written straight after `commitBlock` bumps the per-key generation, before
    // recomposition, so it proves registry residency: the same class of proof an op-stream `Applied` is.
    // Parity with the socket path, whose instant arm also answers `null` here.
    val ship = memberBody("internal fun routeAndShipIosReloadDelta(")
    assertTrue("the delta arm still records its outcome", ship.contains("outcome = ReceiptLegOutcome.INSTANT,"))
    assertFalse("registry residency is not a rendered screen", ship.contains("reachedScreen = true"))
    assertFalse(
      "…and it is not a DISPROOF of one either — `false` is the receipt's word for the green-lie case",
      ship.contains("reachedScreen = false"),
    )
    val delivery = runtimeSource("hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeltaDelivery.kt")
    assertTrue(
      "the runtime's own contract is the evidence for this, and it must keep saying so",
      delivery.contains("Deliberately not spelled `consumed`"),
    )
  }

  @Test fun `a failed rename REFUSES rather than copying to the name the device scans`() {
    // The dot-staging exists so a half-written image is never a candidate. A copy straight to the final
    // name would defeat it: the container's one-second poll can pick the file up mid-copy, judge it
    // `delta-malformed`, and hold that name in its `judged` set.
    val ship = memberBody("private fun shipIosReloadDelta(")
    assertFalse("a copy to the final name must not exist", ship.contains("staging.copyTo(destination"))
    val renameAt = ship.indexOf("if (!staging.renameTo(destination)) {")
    assertTrue("the publish is still the rename", renameAt > 0)
    assertTrue(
      "…and a failed one leaves nothing behind and stops",
      ship.substring(renameAt).contains("staging.delete() error("),
    )
    // ...and the caller says what actually happened rather than blaming the app for not answering.
    val route = memberBody("internal fun routeAndShipIosReloadDelta(")
    assertTrue(route.contains("onFailure = { \"it could not be published into the app's Documents"))
  }

  @Test fun `the ship publishes by RENAME from a dot-prefixed sibling, under a fresh name`() {
    val ship = memberBody("private fun shipIosReloadDelta(")
    assertTrue("a unique name per push: the device refuses a path it has already mapped", ship.contains("\$base-\${System.currentTimeMillis()}\$IOS_DELTA_FILE_SUFFIX"))
    assertTrue("the staging name is dot-prefixed, which the device's discovery skips", ship.contains("File(documents, \".stg_\$name\")"))
    assertTrue("…and the publish is the rename", ship.contains("staging.renameTo(destination)"))
    assertTrue("the previous verdict is cleared FIRST, so a verdict file means THIS delta's verdict", ship.indexOf("ackFile.delete()") < ship.indexOf("stages.time(IosStage.DELTAPUSH)"))
    assertTrue("…and its text is kept as the latch for a filesystem where the delete fails", ship.contains("staleText = staleAck"))
    assertTrue("previous deltas are reclaimed — 107 KB per save into a directory nothing sweeps", ship.contains("endsWith(IOS_DELTA_FILE_SUFFIX)"))
  }

  @Test fun `the producer and the consumer are set from ONE path constant`() {
    // A drift between them fails nothing: the consumer would simply find no artifact and fall back
    // forever, so the tier would silently stop existing while every producer test stayed green.
    assertEquals("reload-out/hotswan-reload-delta.dylib", IOS_RELOAD_DELTA_RELATIVE_PATH)
    val plugin = pluginCode()
    assertEquals(
      "every site uses the constant (the producer, the Fast reload and the resident reload), none re-types it",
      3,
      Regex(Regex.escape("it.file(IOS_RELOAD_DELTA_RELATIVE_PATH)")).findAll(plugin).count(),
    )
    assertFalse(plugin.contains("\"reload-out/hotswan-reload-delta.dylib\""))
  }

  @Test fun `the consumer properties are set INSIDE the dynamic-cache gate`() {
    // `-PhotswanIosDynamicCache` unset must leave the observable graph, stage line,
    // receipt and outcome exactly as they are. The only structural guarantee of that is that every line
    // handing the reload task a delta lives inside the gated registration.
    val gated = functionBody(pluginCode(), "private fun registerIosDynamicCacheForTarget")
    // The resident reload is a second consumer of the same delta path, wired in the same gate. It takes no
    // freshness input: it never depends on the module compile's output, and checks its delta against the unit's klib.
    for ((wiring, sites) in DELTA_CONSUMER_WIRING.zip(listOf(2, 1))) {
      val everywhere = Regex(Regex.escape(wiring)).findAll(pluginCode()).count()
      assertEquals("`$wiring` is wired at $sites site(s)", sites, everywhere)
      assertEquals(
        "…and every one of them inside the gate",
        everywhere,
        Regex(Regex.escape(wiring)).findAll(gated).count(),
      )
    }
    // No third wiring may hand the reload task a second reading of `-PhotswanIosDeltaDecls`; see the
    // carried-set test above.
    assertEquals(2, DELTA_CONSUMER_WIRING.size)
  }

  @Test fun `the file-suffix and ack-name wire constants match the runtime's own`() {
    // `hotswan-ios` is a separate Gradle build, so these are duplicated by necessity. Read from its
    // source rather than agreed with a fixture: the failure mode is a host that ships a file the device
    // never scans for, which no test on either side alone can see.
    val runtime = runtimeSource("hotswan-ios/interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/hotswan/reload/HotSwanNativeDelta.kt")
    assertTrue(
      "the device scans for `$IOS_DELTA_FILE_SUFFIX`",
      runtime.contains("const val DELTA_SUFFIX: String = \"$IOS_DELTA_FILE_SUFFIX\""),
    )
    val delivery = runtimeSource("hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeltaDelivery.kt")
    assertTrue(
      "the device writes its verdict to <marker>.delta.ack",
      delivery.contains("hotSwanContainerMarkerPath()?.let { \"\$it.delta.ack\" }"),
    )
    // Every token this host knows must exist on the device, spelled identically.
    for (verdict in IosDeltaVerdict.entries) {
      assertTrue(
        "`${verdict.token}` is not a token the runtime writes",
        delivery.contains("(\"${verdict.token}\")"),
      )
    }
  }

  // ── fixtures ───────────────────────────────────────────────────────────────────────────────

  // ── the narrowed shape check: an addition the delta carries is not a full reload ──────────────────

  @Test
  fun `with no carry the shape gate is exactly what it was`() {
    // A build that derives nothing must not get a different gate.
    assertRefused(
      route(candidate = candidate(modified = listOf(SCREEN), added = listOf(CARD))),
      "adds or removes",
    )
    assertRefused(
      route(candidate = candidate(modified = listOf(SCREEN), removed = listOf(CARD))),
      "adds or removes",
    )
  }

  @Test
  fun `an addition the delta carries does not force the full leg`() {
    val route = route(
      candidate = candidate(modified = listOf(SCREEN), added = listOf(CARD)),
      carriedAbsent = setOf(CARD.substringBefore('(')),
    )
    assertTrue("a carried addition must ship, got: $route", route is IosDeltaRoute.Ship)
  }

  @Test
  fun `an addition it does NOT carry is still refused, and named`() {
    val route = route(
      candidate = candidate(modified = listOf(SCREEN), added = listOf(CARD)),
      // The carry is active, but for something else entirely.
      carriedAbsent = setOf("demo.SomethingElse"),
    )
    assertRefused(route, "does not carry")
  }

  @Test
  fun `a removal rides along once the carry is active, because its callers changed too`() {
    // Source that still called a removed declaration would not compile, so every caller changed; every
    // caller is in a changed file; the carried set is derived per file. The old body stays installed and
    // unreachable, which is not a wrong screen.
    val route = route(
      candidate = candidate(modified = listOf(SCREEN), removed = listOf(CARD)),
      carriedAbsent = setOf("demo.Anything"),
    )
    assertTrue("a removal must not block a carrying delta, got: $route", route is IosDeltaRoute.Ship)
  }

  /**
   * [built] models the lazy build: `null` (or a record with no `producedBytes`) is a build that produced
   * nothing, which is what the builder answers with `null`. [buildInvocations] counts the calls, so a test
   * can assert the seconds were never spent as well as that the route refused.
   */
  private fun route(
    candidate: IosDeltaCandidate? = candidate(),
    carriedAbsent: Set<String> = emptySet(),
    carried: List<String> = listOf(SCREEN),
    built: IosDeltaStageRecord? = IosDeltaStageRecord(2437, 107_072, carried),
    delta: File? = machO(),
    absence: String? = null,
    staleInput: String? = null,
    containerPresent: Boolean = true,
    warmRestartedImage: String? = null,
  ): IosDeltaRoute = iosDeltaRouteFor(
    candidate = candidate,
    carried = carried,
    carriedAbsent = carriedAbsent,
    delta = delta,
    containerPresent = containerPresent,
    warmRestartedImage = warmRestartedImage,
    build = { asked ->
      buildInvocations++
      builtFor = asked
      built?.producedBytes?.let { bytes ->
        IosDeltaBuildOutcome(
          delta = delta ?: machO(),
          producedBytes = bytes,
          absence = absence,
          staleInput = staleInput,
        )
      }
    },
  )

  /** How many times the routing asked for a `konanc` build; 0 is the point of the lazy shape. */
  private var buildInvocations: Int = 0

  /** The declaration set the routing handed the builder, so the coverage check and the image agree. */
  private var builtFor: List<String>? = null

  private fun candidate(
    modified: List<String> = listOf(SCREEN),
    added: List<String> = emptyList(),
    removed: List<String> = emptyList(),
    eligible: Set<String> = setOf(SCREEN, CARD),
    promotionLost: Set<String> = emptySet(),
    earlyReturnCallers: Set<String> = emptySet(),
  ) = IosDeltaCandidate(
    modified = modified,
    added = added,
    removed = removed,
    adapterEligible = eligible,
    promotionLost = promotionLost,
    earlyReturnCallers = earlyReturnCallers,
  )

  /** The real gate, for the two-declaration corpus the coverage regressions replay save by save. */
  private fun gateFor(
    screenFp: String,
    cardFp: String,
    baseline: Map<String, String>,
    signatures: Map<String, String>,
  ): FastReloadGate = fastReloadGate(
    current = listOf(
      // covered = false: the socket path cannot carry it, so `offending`. The delta's shape.
      ReloadableDecl(key = SCREEN, fp = screenFp, covered = false, sigFp = "s"),
      // covered and adapter-eligible: `changedReloadable`, which the socket path would have carried.
      ReloadableDecl(key = CARD, fp = cardFp, covered = true, sigFp = "s"),
    ),
    baseline = baseline,
    adapterEligible = ELIGIBLE,
    baselineSignatures = signatures,
  )

  /** A file that is a real 64-bit Mach-O head, so [iosReloadDeltaAbsence] is not what refuses. */
  private fun machO(): File = created ?: File(tmp.root, "hotswan-reload-delta.dylib").apply {
    writeBytes(byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(), 0, 0, 0, 0))
    created = this
  }

  private var created: File? = null

  private fun assertRefused(route: IosDeltaRoute, contains: String) {
    val reason = (route as? IosDeltaRoute.Fallback)?.reason
      ?: fail("expected a named refusal, got $route").let { return }
    assertTrue("expected a refusal naming `$contains`, got: $reason", reason.contains(contains))
  }

  private fun memberBody(signature: String): String {
    val code = taskCode()
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private fun functionBody(code: String, signature: String): String {
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private fun taskCode(): String = codeOf(repoFile("interpreter-compiler-gradle/$TASK_SOURCE_REL"))

  private fun deltaTaskCode(): String = repoFile("interpreter-compiler-gradle/$DELTA_TASK_SOURCE_REL").readText()

  private fun pluginCode(): String = codeOf(repoFile("interpreter-compiler-gradle/$PLUGIN_SOURCE_REL"))

  private fun runtimeSource(relative: String): String = repoFile(relative).readText()

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      File(dir, relative.substringAfter('/')).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** The file's code with comments removed, so a KDoc describing the wiring cannot stand in for it. */
  private fun codeOf(file: File): String = buildString {
    for (raw in file.readLines()) {
      val trimmed = raw.trimStart()
      if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
      val slash = raw.indexOf("//")
      append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
      append('\n')
    }
  }

  private companion object {
    const val SCREEN = "com.example.app.ScheduleScreen(androidx.compose.ui.Modifier,kotlin.Function0)"
    const val CARD = "com.example.app.CardTag(kotlin.String)"

    /** A declaration the baseline names and the source no longer has: the remove shape. */
    const val GONE = "com.example.app.Gone()"

    /** A top-level `val` (a theme token). Parenless, so no delta can ever carry it. */
    const val TOKEN = "com.example.app.ui.theme.LocalAppTheme"
    const val RECORD_KEY = ":app:shared:hotswanIosReloadDeltaIosSimulatorArm64"
    val ELIGIBLE = setOf(SCREEN, CARD)
    val SIGNATURES = mapOf(SCREEN to "s", CARD to "s")

    /**
     * The arguments [iosDeltaRouteFor] is called with, verbatim (whitespace collapsed). Each one is a
     * join a call site could re-derive, so the whole list is pinned.
     */
    val ROUTE_CALL_ARGUMENTS = listOf(
      "candidate = (push as? OpStreamPushResult.NotApplicable)?.deltaCandidate,",
      "carried = resident?.decls ?: deltaInstallDecls.getOrElse(emptyList()),",
      "delta = delta,",
      "build = deltaBuild,",
      "containerPresent = File(documents, HOTSWAN_CONTAINER_MARKER_NAME).exists(),",
      "warmRestartedImage = iosWarmRestartedImageOrNull(documents.absolutePath, imageId),",
    )
    const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt"
    const val RESIDENT_COMPILE_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/IosResidentCompile.kt"
    const val DELTA_TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotSwanIosReloadDeltaTask.kt"
    const val DRIVER_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/IosDynamicCacheDriver.kt"
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
    val DELTA_CONSUMER_WIRING = listOf(
      "task.deltaFile.set(cacheRoot.map { it.file(IOS_RELOAD_DELTA_RELATIVE_PATH) })",
      "task.deltaFreshnessInputs.from(compilation.output.classesDirs)",
    )
  }
}
