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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * **One reload at a time on the save path.**
 *
 * Two Gradle builds against one project truncate each other's Kotlin incremental state
 * (`NoSuchFileException: …/dirty-sources.txt`, `Failed to create MD5 hash for file: …/source-to-output.tab_i`)
 * and burn wall clock for zero output.
 *
 * The IDE's save gate must not be a check-then-act. If the arm-check read `WATCHING` and `RELOADING` were
 * published seconds later inside the launched coroutine (after an `adb screencap` and a
 * literal-diff analysis), a save arriving in that window would also read `WATCHING` and launch a rival
 * build, which is reachable on a 300 ms debounce. [admitReload] makes that impossible.
 *
 * **What this file proves.**
 * - [admitReload] admits at most one caller per busy window, by construction (CAS), not by timing luck.
 * - The test can *tell the two shapes apart*: the mutation test in section 2 runs the check-then-act
 *   shape side by side and shows it admitting two callers where the CAS admits one. Without that,
 *   "exactly one" would be unfalsifiable.
 * - The wiring pins below prove `HotSwanService.onFilesChanged` actually routes its gate through it and
 *   that `RELOADING` is published in exactly one place. A perfect primitive nothing calls is worthless.
 *
 * A save that loses the race takes the deferred queue and goes when the in-flight reload finishes. Two
 * other doors never ask the state machine: a save after a cancel and a restart (which meets a
 * legitimately armed `WATCHING`), and `HotReloadAction`, which calls `HotReloadService.run` directly.
 * Both are closed below this gate rather than in it: every Gradle build, the manual action's and the
 * pre-warms' included, takes one build permit from just before its child starts until the child is
 * gone, and a cancel before the spawn refuses the spawn. The pins at the end cover that; the
 * mechanism's own tests are in `ReloadOwnershipTest`.
 */
class DuplicateReloadAdmissionTest {

  // ═════════════ 1. a deterministic replay of the racing interleaving ═════════════

  @Test fun `a save landing before the coroutine publishes RELOADING does NOT launch a second build`() {
    // The interleaving the CAS exists for, single-threaded and therefore fully deterministic: nothing
    // runs between the two saves, as when the first save's coroutine has not yet reached
    // `updateState(RELOADING)` because it is still in `captureBeforeScreenshotBytes`
    // (an `adb screencap`) or `LiteralDiffAnalyzer.analyze`. Seconds of window, on a path whose
    // debounce is 300 ms.
    val state = AtomicReference(ReloadState.WATCHING)

    val firstSave = admitReload(state)
    val secondSave = admitReload(state)

    assertTrue("save #1 must start the reload", firstSave)
    assertFalse(
      "save #2 must NOT start a second one — a rival `gradlew` on the same Kotlin IC state is how " +
        "`dirty-sources.txt` gets truncated under a live compiler",
      secondSave,
    )
    assertEquals(ReloadState.RELOADING, state.get())
  }

  @Test fun `the losing save leaves the state untouched, so it is a QUEUE decision and not a state change`() {
    // The refusal must be inert. If losing the race mutated the state, the deferral branch would be
    // deciding the state machine's next step from a value it had itself just perturbed.
    for (busy in listOf(ReloadState.IDLE, ReloadState.PREPARING, ReloadState.COMPILING, ReloadState.RELOADING)) {
      val state = AtomicReference(busy)
      assertFalse("$busy must not admit a reload", admitReload(state))
      assertEquals("$busy must be left exactly as it was", busy, state.get())
    }
  }

  @Test fun `both ARMED states admit — a failed reload must not stop the next save`() {
    // `isArmedForReload` accepts ERROR on purpose: a reload that failed parks red, and only a completing
    // reload drains the deferred queue, so refusing here would make hot reload stop dead after the first
    // failure. The admission gate must not narrow that set while making it atomic.
    for (armed in ReloadState.entries.filter { isArmedForReload(it) }) {
      val state = AtomicReference(armed)
      assertTrue("$armed is armed and must admit the first caller", admitReload(state))
      assertEquals(ReloadState.RELOADING, state.get())
      assertFalse("…and refuse the second", admitReload(state))
    }
    assertEquals(
      "if this set ever changes, the gate's meaning changed with it",
      listOf(ReloadState.WATCHING, ReloadState.ERROR),
      ReloadState.entries.filter { isArmedForReload(it) },
    )
  }

  @Test fun `the gate re-arms — a completed reload lets the next save through`() {
    // The opposite failure to the one being fixed: a gate that latches closed is a hot reload that works
    // exactly once. Both park states a reload can end in must re-open it.
    for (park in listOf(ReloadState.WATCHING, ReloadState.ERROR)) {
      val state = AtomicReference(ReloadState.WATCHING)
      assertTrue(admitReload(state))
      state.set(park) // what `drainDeferred(park)` / `returnToWatchingAndProcessDeferred(park)` do
      assertTrue("a reload that parked in $park must admit the next save", admitReload(state))
    }
  }

  // ═════════════ 2. the test is not vacuous: it separates the fixed shape from the broken one ═══════════

  @Test fun `a check-then-act admits BOTH callers where the CAS admits ONE`() {
    // The check-then-act gate:
    //
    //     if (!isArmedForReload(state)) { …queue…; return }     ← reads the state
    //     reloadJob = scope.launch { … updateState(RELOADING) } ← publishes it later, elsewhere
    //
    // Modelled faithfully by deferring the publish, which is the whole of the defect. Running it here is
    // what makes the assertions above falsifiable: if this model and `admitReload` produced the same
    // answer, the CAS would be a no-op and every test in this file a false green.
    val brokenState = AtomicReference(ReloadState.WATCHING)
    var brokenLaunches = 0
    val pendingPublish = mutableListOf<() -> Unit>()
    repeat(2) {
      if (isArmedForReload(brokenState.get())) {
        brokenLaunches++
        pendingPublish += { brokenState.set(ReloadState.RELOADING) } // the coroutine, seconds later
      }
    }
    pendingPublish.forEach { it() }
    assertEquals("the check-then-act shape launches twice — the two rival gradlew processes", 2, brokenLaunches)

    val fixedState = AtomicReference(ReloadState.WATCHING)
    var fixedLaunches = 0
    repeat(2) { if (admitReload(fixedState)) fixedLaunches++ }
    assertEquals("the CAS launches once, from the identical save sequence", 1, fixedLaunches)
  }

  // ═════════════ 3. impossible by construction, not merely unlikely ═════════════

  @Test fun `N threads racing the same gate produce exactly one launch, every round`() {
    // The deterministic replay above pins one interleaving. This pins that no other interleaving
    // exists: whatever order the CAS sees, "exactly one winner" is an invariant of compare-and-set, so
    // the assertion is deterministic even though the scheduling is not. A lock around the check could
    // not make this claim (see `admitReload`'s KDoc on why mutual exclusion over a check whose publish
    // happens later still admits everyone).
    val threads = 8
    val rounds = 500
    val pool = Executors.newFixedThreadPool(threads)
    try {
      repeat(rounds) { round ->
        val state = AtomicReference(if (round % 2 == 0) ReloadState.WATCHING else ReloadState.ERROR)
        val admitted = AtomicInteger()
        val refused = AtomicInteger()
        val barrier = CyclicBarrier(threads)
        val futures = (1..threads).map {
          pool.submit {
            barrier.await(10, TimeUnit.SECONDS)
            if (admitReload(state)) admitted.incrementAndGet() else refused.incrementAndGet()
          }
        }
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        assertEquals("round $round: exactly one save may launch a build", 1, admitted.get())
        assertEquals("round $round: every other save must be queued", threads - 1, refused.get())
        assertEquals(ReloadState.RELOADING, state.get())
      }
    } finally {
      pool.shutdownNow()
      assertTrue("the racing pool must terminate", pool.awaitTermination(10, TimeUnit.SECONDS))
    }
  }

  @Test fun `a losing CAS is retried, never reported as busy`() {
    // The one case a single-shot `return state.compareAndSet(current, RELOADING)` would get wrong:
    // a caller reads ERROR, a completing reload re-arms it to WATCHING, and the caller's CAS then fails on
    // a state that is still perfectly admissible. Reporting that as "busy" queues the edit with no reload
    // in flight to drain it: the save is stranded until the user saves again.
    //
    // Pinned as source shape, not behaviour, and deliberately so: forcing a CAS to fail inside one thread
    // is impossible (`AtomicReference.compareAndSet` is final and enum states are identity-compared), and
    // the only alternative, a test-only injection seam in the primitive, would be more mechanism than
    // the rule it protects. The concurrent round above exercises the retry at runtime; this states it.
    val body = memberBody(
      pluginSource("ReloadOutcome.kt"),
      "internal fun admitReload(state: java.util.concurrent.atomic.AtomicReference<ReloadState>): Boolean",
    )
    val normalized = normalize(body)
    assertTrue("the CAS must sit in a retry loop: `$normalized`", normalized.contains("while (true)"))
    assertTrue(
      "…which must RE-READ the state each pass, not reuse a value captured outside it",
      normalized.contains("val current = state.get()"),
    )
    assertTrue(
      "…and the transition must be a COMPARE-and-set. A `get()` then `set()` inside the same loop is " +
        "the check-then-act race with extra steps: two callers both read an armed state and both proceed. " +
        "Only the concurrent round above can catch that at runtime, and only probabilistically — this " +
        "line is what makes it impossible.",
      normalized.contains("state.compareAndSet(current, ReloadState.RELOADING)"),
    )
    assertFalse(
      "a single-shot CAS whose failure is returned verbatim is the stranding bug above",
      Regex("""return state\.compareAndSet""").containsMatchIn(normalized),
    )
  }

  // ═════════════ 4. the wiring: the primitive is worthless if the gate does not call it ═════════════

  @Test fun `onFilesChanged's gate IS the atomic admission, and still queues on the no branch`() {
    val body = normalize(onFilesChangedBody())
    assertTrue(
      "the gate must be `if (!enterReloading())` — a bare `isArmedForReload(state)` here is the " +
        "check-then-act verbatim, and every pure test above stays green while it is back",
      body.contains("if (!enterReloading()) {"),
    )
    assertFalse(
      "…and the bare isArmedForReload predicate must be gone from this body, not merely joined",
      body.contains("if (!isArmedForReload(state))"),
    )
    // The refusal branch must still queue. (Its notice-ordering contract, read the queue before the add,
    // is owned by `ReloadResponsivenessTest`, which pins the same call site.)
    assertTrue(
      "losing the race must add to the deferred queue, or the edit is silently dropped",
      body.contains("deferredChanges.addAll(changedFiles)"),
    )
  }

  @Test fun `RELOADING is published exactly once on the save path, at the gate`() {
    // Two publishes would hide the race: the gate would look like a pure predicate while the "real"
    // state change happened far below it, inside the coroutine, past an adb
    // screencap. Any `updateState(ReloadState.RELOADING)` back inside this body means the publish has
    // drifted out of the transition again, whether or not the gate still CASes.
    val body = onFilesChangedBody()
    assertEquals(
      "the reload coroutine must not re-publish RELOADING — `enterReloading` already did, atomically",
      0,
      Regex("""updateState\(ReloadState\.RELOADING\)""").findAll(body).count(),
    )
    assertEquals(
      "…and the gate must be the single admission point in this body",
      1,
      Regex("""enterReloading\(\)""").findAll(body).count(),
    )
  }

  @Test fun `enterReloading is the CAS plus the announcement, over the shared state ref`() {
    val src = pluginSource("HotSwanService.kt")
    val member = memberBody(src, "private fun enterReloading(): Boolean")
    assertTrue(
      "it must delegate to the CAS — an `if (!isArmedForReload(state)) return false` here would compile, " +
        "pass every behavioural test, and restore the race: `$member`",
      normalize(member).contains("if (!admitReload(stateRef)) return false"),
    )
    assertTrue(
      "the badge must flip at the gate, or the user watches a stale WATCHING through the whole " +
        "screencap — and the fan-out must be `runCatching`-guarded PER LISTENER. This is the " +
        "one publish that happens on the caller's thread between the state becoming RELOADING and the " +
        "launch that will park it: a listener throwing here unwinds past `scope.launch`, leaving " +
        "RELOADING published with no coroutine and no `finally`, i.e. every later save refused forever. " +
        "Pre-fix the same throw landed inside the coroutine, where the outer catch recovered.",
      normalize(member)
        .contains("listeners.forEach { runCatching { it.onStateChanged(ReloadState.RELOADING) } }"),
    )
  }

  @Test fun `the state is held in the AtomicReference the gate CASes, not beside it`() {
    val src = pluginSource("HotSwanService.kt")
    assertTrue(
      "the single source of truth must be the ref the CAS operates on",
      normalize(src).contains(
        "private val stateRef = java.util.concurrent.atomic.AtomicReference(ReloadState.IDLE)",
      ),
    )
    assertTrue(
      "the public read must go through it",
      normalize(src).contains("val state: ReloadState get() = stateRef.get()"),
    )
    assertFalse(
      "a second, plain copy of the state would make the CAS guard a field nobody reads — the shadowing " +
        "shape that kept `debounceDelayMs` dead for months",
      Regex("""@Volatile\s+var state: ReloadState""").containsMatchIn(src),
    )
    assertTrue(
      "…and every ordinary transition must write the same ref",
      normalize(memberBody(src, "private fun updateState(newState: ReloadState)")).contains("stateRef.set(newState)"),
    )
  }

  @Test fun `the launch is unreachable on the refused branch`() {
    // Structural, not stylistic: if `scope.launch` ever moved above the gate, or the gate's `return` were
    // dropped, the admission would be advisory and the whole file would be theatre.
    val body = normalize(onFilesChangedBody())
    val gate = body.indexOf("if (!enterReloading()) {")
    // `launch(`, not `launch {`: the launch carries the save watchdog's reload id as a context element.
    val launch = body.indexOf("reloadJob = scope.launch(")
    assertTrue("the gate must exist", gate >= 0)
    assertTrue("the launch must exist", launch > gate)
    val refusalBranch = body.substring(gate, launch)
    assertTrue(
      "the refused branch must return before reaching the launch: `$refusalBranch`",
      refusalBranch.contains("return }"),
    )
  }

  @Test fun `the resource path may not re-arm the gate underneath a live reload`() {
    // The back door into the corruption the CAS exists to prevent:
    //
    //   t0  resource save → onResourcesChanged is admitted (it claims no state until much later)
    //   t1  .kt save → enterReloading() CASes WATCHING→RELOADING, cancels the resource job, starts gradlew
    //   t2  the resource job runs on regardless (`runLiteralPatch` is a straight-line blocking socket
    //       call, so the cancel is as inert as it is for `process.waitFor`) and reaches its `finally`
    //   t3  a blind `updateState(WATCHING)` there re-arms the gate while the Gradle build is live
    //   t4  the next save is admitted → a second gradlew on the same Kotlin incremental caches
    //
    // The guard is ownership: the resource push takes the same admission, so no `.kt` save is admitted
    // while it pushes, and only the reload holding the state parks it. A job-identity guard fails the
    // other way: a Cancel or a Stop clears `reloadJob` and leaves RELOADING with nothing to park it.
    val body = normalize(onResourcesChangedBody())
    assertTrue("the resource push is admitted like a save", body.contains("if (!enterReloading()) {"))
    assertTrue(
      "the resource job must not park the state unless it still owns it — a bare " +
        "`if (state != ReloadState.IDLE) updateState(ReloadState.WATCHING)` here silently defeats the " +
        "CAS from outside `onFilesChanged`, with every other test in this file still green",
      body.contains(
        "if (reloadId != ReloadOwnership.NO_OWNER && releaseBusyState(reloadId) && state != ReloadState.IDLE) { " +
          "returnToWatchingAndProcessDeferred(ReloadState.WATCHING, announce = false) }",
      ),
    )
  }

  // ═════════════ 5. builds started outside the gate ═════════════

  @Test fun `a save after a cancel and a restart never builds beside the previous gradlew`() {
    // Save #2 after a cancel, a stop and a restart meets a legitimately armed WATCHING, and the CAS admits
    // it, correctly: nothing in the state tells it a Gradle process is still alive, and
    // `reloadJob?.cancel()` cannot stop a reload body that blocks in `process.waitFor` with no suspension
    // point. It is closed below the gate: every Gradle build, whoever starts it, takes one build permit
    // from just before its child starts until that child is gone, so save #2's build waits at the permit
    // until build A's client has exited. The permit ends at the client's exit; whether the Gradle daemon
    // stops a Kotlin/Native link along with it is outside what this test can observe.
    val state = AtomicReference(ReloadState.WATCHING)
    val permit = GradleBuildPermit()
    assertTrue("save #1 is admitted", admitReload(state))
    val buildA = permit.tryAcquire()
    assertTrue("build A holds the permit while its child is alive", buildA != null)
    // …the user cancels, then stops, then restarts. Each is a legitimate, deliberate state write.
    state.set(ReloadState.WATCHING) // cancelCurrentReload
    state.set(ReloadState.IDLE) // stop
    state.set(ReloadState.WATCHING) // start
    assertTrue("save #2 IS admitted: the gate cannot see a process, and need not", admitReload(state))
    // Save #2's build asks the real permit; it may not start while build A's child is alive.
    val started = java.util.concurrent.CountDownLatch(1)
    val waiting = java.util.concurrent.CountDownLatch(1)
    val build1 = Thread {
      permit.acquire(isCancelled = { false }, quietMs = 50L) { waiting.countDown() }?.let { started.countDown(); it.release() }
    }.apply { start() }
    // Proven to be in the wait, not merely slow to start: otherwise a stalled host reads as a working permit.
    assertTrue("build 1 never reached the permit", waiting.await(5, TimeUnit.SECONDS))
    assertFalse("build 1 started beside build A", started.await(300, TimeUnit.MILLISECONDS))
    buildA!!.release() // build A's client has exited
    assertTrue("build 1 starts once build A has gone", started.await(5, TimeUnit.SECONDS))
    build1.join(5_000)
    // …and the production spawn takes that permit before its child. Pinned here as well as in `ReloadOwnershipTest`.
    // An ordered search, not `memberBody`: the signature's `{ _, _ -> }` default argument ends a brace match there.
    val src = normalize(pluginSource("HotReloadService.kt"))
    val from = src.indexOf("private fun invokeGradleHotReload(")
    val acquired = src.indexOf("buildPermit = gradleBuildPermit.acquire(::invocationCancelled)", from)
    assertTrue(from >= 0 && acquired > from && acquired < src.indexOf("val process = startGradleBuild(pb,", from))
  }

  @Test fun `the manual action and a session never build at once`() {
    // A press inside a Kotlin file of the project routes through `HotSwanService`, and every other press,
    // which still builds on its own, goes through `invokeGradleHotReload` and so takes the same build
    // permit as a session's reload: the two wait for each other instead of sharing the incremental caches.
    // A session's Cancel, Stop or admission never kills the manual build either; its child is registered
    // as the user's. The product is single-build across the save path, the manual action and the pre-warms.
    val action = normalize(pluginSource("HotReloadAction.kt"))
    assertTrue(action.contains("if (sessionFile != null && manualReloadRoute(session.isRunning, sessionFile, project.basePath) == ManualReloadRoute.SESSION) {"))
    assertTrue("the standalone build is still there, and takes the permit below", action.contains("val result = service.run("))
    val registry = normalize(pluginSource("ReloadConcurrency.kt"))
    assertTrue(registry.contains("if (!activeIsSession) return@synchronized false"))
  }

  // ─── source-scan plumbing, same idiom as `ReloadVerdictWiringTest` / `ReloadResponsivenessTest` ───

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return stripComments(it.readText()) }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return stripComments(it.readText()) }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Line-wise, so a KDoc quoting the defect form neither satisfies nor trips a scan. */
  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private fun memberBody(src: String, signature: String): String {
    val from = src.indexOf(signature)
    assertTrue("`$signature` must still exist", from >= 0)
    var depth = 0
    var seen = false
    for (i in from until src.length) {
      when (src[i]) {
        '{' -> { depth++; seen = true }
        '}' -> { depth--; if (seen && depth == 0) return src.substring(from, i + 1) }
      }
    }
    fail("unbalanced braces after `$signature`")
    error("unreachable")
  }

  private fun onFilesChangedBody(): String = sliceBetween("onFilesChanged(", "onResourcesChanged(")

  private fun onResourcesChangedBody(): String = sliceBetween("onResourcesChanged(", "onBuildConfigChanged(")

  /**
   * Line-wise comment stripping (via [pluginSource]), not a block-comment regex: `onResourcesChanged`'s
   * own comments contain an `xml` glob, which opens such a regex and swallows 140 lines including the
   * region under test. A negative assertion over a swallowed region passes for the wrong reason.
   */
  private fun sliceBetween(from: String, to: String): String {
    val src = pluginSource("HotSwanService.kt")
    val start = src.indexOf("private fun $from")
    assertTrue("$from must still exist", start > 0)
    val end = src.indexOf("private fun $to", start)
    assertTrue("$to must still follow it", end > start)
    return src.substring(start, end)
  }
}
