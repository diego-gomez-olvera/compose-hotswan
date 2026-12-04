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
package com.skydoves.compose.hotswan.testbench.fastpath

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The in-process fast path, driven from a real compiled delta.
 *
 * `HotSwanBlocks.installBlock` is driven from the compiler's output, not from a hand-written lambda: the
 * fixture is a file on disk, compiled by the real compiler with the real Compose plugin and the real hotswan
 * plugin, `DeltaInstallEntryInjector` builds the install entry out of the recompiled bodies, and the only
 * thing this test calls is the generated `hotswanInstallDeltaV1()`.
 *
 * Unlike `RealComposeTestbenchGateTest` (where the "new" body is a second declaration in the same
 * compilation and the swap is a hand-written `installBlock(from, to)`), the delta here is a separate
 * compilation of an edited file, loaded by its own classloader, installing under the funKey the base compile
 * already published: the shape a save actually has.
 */
class FastPathCycleTest {

  @get:Rule val tmp = TemporaryFolder()

  private var session: ReloadSession? = null

  @After fun tearDown() {
    session?.dispose()
    System.clearProperty(UNSTATIC_PROPERTY)
  }

  /**
   * Compiles every base and delta of this test without the unstatic rewrite (the injector reads the property
   * in this JVM, since [InProcessCompiler] runs kotlinc in-process). The off arms keep an edit only phase 2
   * can deliver, which is what the forced pass needs to be tested at all.
   */
  private fun unstaticOff() {
    System.setProperty(UNSTATIC_PROPERTY, "false")
  }

  private companion object {
    /** `ReloadableAdapterInjector`'s unstatic kill switch (a private constant there, mirrored here). */
    const val UNSTATIC_PROPERTY = "hotswan.test.unstaticChanged"
  }

  // ── The fixture, as two versions of one file ────────────────────────────────────────────────────

  private fun fixture(headerText: String, rows: String, title: String = "Testbench", spin: Boolean = false) = """
    package cycle

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.testbench.Node
    import com.skydoves.compose.hotswan.testbench.fastpath.FixtureSink

    @Composable
    fun Root() {
      FixtureSink.line = "root|" + title
      Node("Root", mapOf("title" to title)) {
        Header()
        Items()
      }
    }

    @Composable
    fun Header() {
      ${if (spin) SPIN else ""}
      Node("Header", mapOf("text" to "$headerText"))
    }

    @Composable
    fun Items() {
      for (label in listOf($rows)) {
        key(label) { Row(label) }
      }
    }

    @Composable
    fun Row(label: String) {
      val badge = remember(label) { label.length }
      Node("Row", mapOf("label" to label, "badge" to badge))
    }

    val title: String = "$title"
  """.trimIndent()

  private val ROWS = "\"alpha\", \"bravo\""

  private val ITEMS_DECL = "@Composable\nfun Items() {\n  for (label in listOf(" + ROWS + ")) {\n    key(label) { Row(label) }\n  }\n}\n"

  private val HEADER_DECL = "@Composable\nfun Header() {\n  \n  Node(\"Header\", mapOf(\"text\" to \"hello\"))\n}\n"

  /** A body that writes the snapshot state it reads: the composition can never reach a fixed point. */
  private val SPIN = "val spin = androidx.compose.runtime.remember { " +
    "androidx.compose.runtime.mutableStateOf(0) }\n      spin.value = spin.value + 1"

  private fun start(text: String): Pair<ReloadSession, CycleResult> {
    val dir = tmp.newFolder("fixtures")
    File(dir, "Fixture.kt").writeText(text)
    val s = ReloadSession(dir, tmp.newFolder("work"))
    session = s
    return s to s.start()
  }

  private fun ReloadSession.edit(text: String) {
    File(fixtureDir, "Fixture.kt").writeText(text)
  }

  private val baseTree =
    """
    Root(title="Testbench")
      Header(text="hello")
      Row(badge=5, label="alpha")
      Row(badge=5, label="bravo")
    """.trimIndent()

  // ── a real delta into a live composition ────────────────────────────────────────────────────────

  /**
   * An edit to a file, compiled as a separate delta, reaches a live composition through the generated entry,
   * and the tree names what moved, and only what moved.
   */
  @Test fun `a separately compiled delta installs into the live composition and the tree names what moved`() {
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue("the base compile must succeed: ${first.errors}", first.ok)
    assertEquals(baseTree, first.treeAfter)
    assertTrue(
      "arrange: the composition must be running ADAPTED code, or every claim below is about nothing. " +
        "The adapter emits `recordComposition` at the top of every shell; an empty list means the " +
        "compiled bodies ran unadapted.",
      s.shellsThatRan().isNotEmpty(),
    )
    assertTrue("arrange: the adapter must have published subjects: ${s.subjectKeys}", s.subjectKeys.size >= 4)

    s.edit(fixture(headerText = "reloaded", rows = """"alpha", "bravo""""))
    val cycle = s.reload()

    assertTrue("the delta compile must succeed: ${cycle.errors}", cycle.ok)
    assertTrue(
      "the GENERATED entry must have installed the compiled blocks — nothing here hands over a " +
        "hand-written lambda. installed=${cycle.installed} of ${cycle.requested}. ${cycle.refusals}",
      cycle.installed >= 4,
    )
    assertEquals(
      "oracle 1 must name the changed line, and ONLY it. ${cycle.report}",
      listOf("-   Header(text=\"hello\")", "+   Header(text=\"reloaded\")"),
      cycle.treeChanges,
    )
    assertEquals(
      "…and the shape must be untouched by a same-shape edit. ${cycle.report}",
      0,
      cycle.groupDelta,
    )
    assertEquals(
      "…and the BLOCK SWAP alone put it there (the unstatic rewrite). `mapOf(\"text\" to \"…\")` is an " +
        "argument Compose proves Static, and without the rewrite the library `Node` trusts that and skips " +
        "until the forced pass (the OFF arm below keeps that behaviour). The relocated body claims no " +
        "Static argument, so `Node` compares the map and re-runs. iOS has no forced pass by default, so " +
        "there this would be a silent stale. ${cycle.report}",
      cycle.treeChanges,
      cycle.swapTreeChanges,
    )
    assertEquals(
      "arrange: the force must actually have armed. A degraded `FAILED` would make the phase-2 verdict " +
        "a plain `invalidateAll`, which skippable scopes with unchanged arguments ignore.",
      "FIRST",
      cycle.forceVerdict,
    )
    assertTrue(
      "…and the install must have gone through `installNative`, i.e. through the delta entry the " +
        "compiler generated, not through a test calling `installBlock`. installs=${s.nativeInstalls()}",
      s.nativeInstalls().contains("cycle.Header()".hashCode()),
    )
  }

  /**
   * Off arm: without the unstatic rewrite the same edit reaches the screen only after the forced
   * recomposition. The swap installs and runs bodies and moves nothing, because the library `Node` trusts the
   * caller's Static claim for the map. A testbench that only ran phase 1 would report a working Android
   * product as broken; on iOS, which has no forced pass by default, the badge would never change.
   */
  @Test fun `OFF ARM - without the unstatic rewrite a Static argument's change needs the forced pass`() {
    unstaticOff()
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue("the base compile must succeed: ${first.errors}", first.ok)

    s.edit(fixture(headerText = "reloaded", rows = """"alpha", "bravo""""))
    val cycle = s.reload()

    assertTrue("the delta compile must succeed: ${cycle.errors}", cycle.ok)
    assertEquals(
      "the edit lands by the end of the cycle. ${cycle.report}",
      listOf("-   Header(text=\"hello\")", "+   Header(text=\"reloaded\")"),
      cycle.treeChanges,
    )
    assertTrue(
      "…but only through the force: the swap ran bodies (swapBodyRuns=${cycle.swapBodyRuns}) and moved " +
        "${cycle.swapTreeChanges.size} line(s). force=${cycle.forceVerdict}",
      cycle.neededInvalidation,
    )
  }

  /**
   * A structural edit reaches the tree too: rows added inside `Items`'s own body, which is where a named
   * composable's shell can see them.
   */
  @Test fun `adding a row through a named composable's own body reflects`() {
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue(first.errors.toString(), first.ok)

    s.edit(fixture(headerText = "hello", rows = """"alpha", "bravo", "charlie""""))
    val cycle = s.reload()

    assertTrue(cycle.errors.toString(), cycle.ok)
    assertEquals(
      "a row appears, and nothing else moves. ${cycle.report}",
      listOf("+   Row(badge=7, label=\"charlie\")"),
      cycle.treeChanges,
    )
    assertTrue(
      "…and the group count grew, because a row is groups. ${cycle.report}",
      cycle.groupDelta > 0,
    )
    assertEquals(
      "…and unlike a literal change, a STRUCTURAL edit inside a named composable's own body reaches " +
        "the screen from the block swap ALONE — no forced recomposition needed, because a new call is " +
        "a new group rather than an argument a skip check can dismiss. ${cycle.report}",
      listOf("+   Row(badge=7, label=\"charlie\")"),
      cycle.swapTreeChanges,
    )
  }

  /**
   * The two phases, separated by one edit, reproduced without a device and without a screenshot.
   *
   * `Root`'s children live inside `Node(…)`'s content lambda. That lambda is non-capturing, so Compose
   * hoists it into a `ComposableSingletons` field and passes it with static `${'$'}changed` bits; with
   * `Root`'s other `Node` arguments unchanged, the wrapper calls `skipToGroupEnd()` and never invokes the
   * new content. So a call added there is invisible to a block swap, while the same edit inside a named
   * composable's own body ([`adding a row…`][adding a row through a named composable's own body reflects])
   * lands immediately. Here that shows as two lists: `swapTreeChanges` empty, `treeChanges` not.
   *
   * The shipped runtime's forced recomposition reaches it, so the product delivers the edit, and the
   * testbench says which half did.
   *
   * This is the kill switch's arm: with the unstatic rewrite the relocated body no longer claims Static for
   * the content lambda, so the wrapper compares the delta's new singleton and invokes it (pinned by the next
   * test). This arm proves the force can deliver.
   */
  @Test fun `OFF ARM - a structural edit behind a skipping wrapper is invisible to the swap and delivered by the force`() {
    unstaticOff()
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue(first.errors.toString(), first.ok)

    val withSecondHeader = fixture(headerText = "hello", rows = """"alpha", "bravo"""")
      .replace("    Items()\n", "    Items()\n    Header()\n")
    s.edit(withSecondHeader)
    val cycle = s.reload()

    assertTrue(cycle.errors.toString(), cycle.ok)
    assertTrue(
      "arrange: the install DID happen and bodies DID run in phase 1 — that is the trap. " +
        "swapBodyRuns=${cycle.swapBodyRuns}. ${cycle.report}",
      cycle.installed >= 4 && cycle.swapBodyRuns > 0,
    )
    assertEquals(
      "PHASE 1: the block swap moved the tree by nothing, because the wrapper skipped its new " +
        "content. An assertion written against `happened` would be a green check over a change that " +
        "could never land. ${cycle.report}",
      emptyList<String>(),
      cycle.swapTreeChanges,
    )
    assertEquals(
      "PHASE 2: the forced recomposition delivers it. ${cycle.report}",
      listOf("+   Header(text=\"hello\")"),
      cycle.treeChanges,
    )
    assertTrue(
      "…and the pair is named, so a reader does not have to subtract two lists. ${cycle.report}",
      cycle.neededInvalidation,
    )
  }

  /**
   * The same edit reaches the tree from the swap alone: the wrapper compares the delta's content singleton
   * instead of trusting Static, re-runs and invokes it. The forced pass then has nothing left to do.
   */
  @Test fun `with the unstatic rewrite a structural edit behind a skipping wrapper reaches the tree from the swap alone`() {
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue(first.errors.toString(), first.ok)

    s.edit(
      fixture(headerText = "hello", rows = """"alpha", "bravo"""").replace("    Items()\n", "    Items()\n    Header()\n"),
    )
    val cycle = s.reload()

    assertTrue(cycle.errors.toString(), cycle.ok)
    assertEquals(
      "PHASE 1 delivers it. ${cycle.report}",
      listOf("+   Header(text=\"hello\")"),
      cycle.swapTreeChanges,
    )
    assertEquals(
      "…and nothing else moves by the end. ${cycle.report}",
      listOf("+   Header(text=\"hello\")"),
      cycle.treeChanges,
    )
  }

  // ── negative control, at the fast path's own seam ──────────────────────────────────────────────

  /** A save that changes nothing must report nothing: the oracles have to be able to stay silent. */
  @Test fun `a cycle over an unchanged fixture reports no tree change`() {
    val text = fixture(headerText = "hello", rows = """"alpha", "bravo"""")
    val (s, first) = start(text)
    assertTrue(first.errors.toString(), first.ok)

    s.edit(text)
    val cycle = s.reload()

    assertTrue(cycle.errors.toString(), cycle.ok)
    assertTrue(
      "arrange: the delta was installed all the same — this is a cycle that ran, not one that was " +
        "skipped. ${cycle.report}",
      cycle.installed >= 4,
    )
    assertEquals("no tree change. ${cycle.report}", emptyList<String>(), cycle.treeChanges)
    assertEquals("no shape change. ${cycle.report}", 0, cycle.groupDelta)
    assertEquals("no state removed. ${cycle.report}", 0, cycle.stateRemoved)
    assertEquals(baseTree, cycle.treeAfter)
    assertEquals(
      "…and oracle 2 must be silent about REAL state. It is not silent about `replaced` overall, and " +
        "that is correct rather than a bug to hide: a delta is a separate image, so its " +
        "`ComposableSingletons\$…` holder is a different class and the hoisted `@Composable` lambda the " +
        "new body passes is genuinely a new `ComposableLambdaImpl`. Those slots are SUPPOSED to change; " +
        "a replaced `remember`ed value or `MutableState` is not, and that is what this asserts. " +
        "replaced=${cycle.stateReplacedTypes}. ${cycle.report}",
      setOf("ComposableLambdaImpl"),
      cycle.stateReplacedTypes.toSet(),
    )
    assertEquals(
      "…and no SNAPSHOT STATE was replaced, which is what \"the screen kept its state\" means.",
      emptyList<String>(),
      cycle.replacedStates,
    )
  }

  // ── surviving a bad save ───────────────────────────────────────────────────────────────────────

  /**
   * A watch loop that dies on a typo is not a dev loop. The failing save must cost a message and nothing
   * else: the composition stays live, on its last good tree, and the next good save reloads it.
   */
  @Test fun `a save that does not compile is reported and the session survives it`() {
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue(first.errors.toString(), first.ok)

    s.edit(fixture(headerText = "hello", rows = """"alpha", "bravo"""") + "\nfun broken(: Int = }\n")
    val failed = s.reload()

    assertFalse("the compile must be reported as failed", failed.ok)
    assertTrue("…with the compiler's own diagnostics: ${failed.errors}", failed.errors.isNotEmpty())
    assertTrue(
      "…blamed on the FIXTURE's real path, not on a staged copy nobody can open: ${failed.errors}",
      failed.errors.any { File(s.fixtureDir, "Fixture.kt").absolutePath in it },
    )
    assertTrue("the session must still be live", s.started)
    assertEquals("…and still showing the last good tree", baseTree, s.treeDump())

    s.edit(fixture(headerText = "fixed", rows = """"alpha", "bravo""""))
    val recovered = s.reload()
    assertTrue("…and the next good save must reload it: ${recovered.errors}", recovered.ok)
    assertEquals(
      "${recovered.report}",
      listOf("-   Header(text=\"hello\")", "+   Header(text=\"fixed\")"),
      recovered.treeChanges,
    )
  }

  /** A fixture broken at startup is also survivable: the first good save boots the session. */
  @Test fun `a fixture that does not compile at startup is retried on the next save`() {
    val (s, first) = start("package cycle\nfun broken(: Int = }\n")
    assertFalse("the base compile must be reported as failed", first.ok)
    assertFalse("…and the session must not claim to be started", s.started)

    s.edit(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    val booted = s.reload()
    assertTrue("the next save must boot it: ${booted.errors}", booted.ok)
    assertTrue(s.started)
    assertEquals(baseTree, booted.treeAfter)
  }

  /**
   * A composition that cannot settle fails loudly here: `settle()` throwing is a finding, not a timeout to
   * raise, and the fast path must not soften it into a `CycleResult` nobody reads.
   *
   * The watch loop has the opposite contract and catches this at its own edge (`Watch.kt`'s `cycle`), so a
   * fixture that recomposes forever costs the save rather than the session. Swallowing it in
   * `ReloadSession` instead would make a runaway composition look like a reload that changed nothing.
   */
  @Test fun `a fixture that recomposes forever fails loudly rather than hanging`() {
    val (s, first) = start(fixture(headerText = "hello", rows = """"alpha", "bravo""""))
    assertTrue(first.errors.toString(), first.ok)

    // `Header` writes the snapshot state it reads, so every recomposition schedules the next one.
    s.edit(fixture(headerText = "hello", rows = """"alpha", "bravo"""", spin = true))

    val thrown = try {
      s.reload()
      null
    } catch (e: IllegalStateException) {
      e
    }
    assertTrue(
      "the cycle must THROW rather than return a verdict about a composition that never settled. " +
        "got: ${thrown?.message}",
      thrown != null && "did not settle" in (thrown.message ?: ""),
    )
    assertFalse(
      "…and the session must DROP the composition. A `settle()` that gave up abandoned a " +
        "recomposition mid-flight, and the next cycle over that slot table reads a slot as one type and " +
        "finds another (for example `SingletonMap cannot be cast to Function0`) on a save " +
        "that was perfectly fine. A loop that merely kept going would then fail forever.",
      s.started,
    )

    s.edit(fixture(headerText = "recovered", rows = ROWS))
    val rebooted = s.reload()
    assertTrue("the next good save must re-boot the session: ${rebooted.errors}", rebooted.ok)
    assertTrue(
      "…and it must SAY it booted rather than reloaded. Every reload oracle is silent on a boot by " +
        "construction — no `before` to diff, nothing installed — so a re-boot rendered as a reload reads " +
        "`installed 0/4 · (no tree change)` over a composition that was rebuilt from the user's edit.",
      rebooted.booted,
    )
    assertEquals(
      "…from source, with the composition the new sources describe — and NOT with the poisoned image's " +
        "blocks still published under the keys the new shells consult, which is why a re-boot takes a " +
        "fresh runtime classloader too.",
      baseTree.replace("hello", "recovered"),
      rebooted.treeAfter,
    )
  }

  /**
   * A save that deletes a composable carries nothing, and the loop takes its full leg.
   *
   * The plugin's refusal policy is all-or-nothing by design (`DeltaInstallEntryInjector`: "a dropped key is
   * invisible to everything downstream, which is what makes dropping it unsafe"), and the requested set
   * comes from the base compile, so one unmatched key empties the whole entry. The running composition's
   * shells are keyed to the old signature and no install could reach them.
   *
   * The product falls back to the full leg (a rebuild and a restart); the loop's version of that is a
   * re-boot, and this pins that the user ends up looking at their edit rather than at a session reporting
   * `0/4` until they restart it.
   */
  @Test fun `a save that deletes a composable carries nothing and falls back to a re-boot`() {
    val (s, first) = start(fixture(headerText = "hello", rows = ROWS))
    assertTrue(first.errors.toString(), first.ok)
    assertTrue("arrange: `Items` must be one of the requested subjects", "cycle.Items()" in s.subjectKeys)

    // `Items` is deleted; its rows move into `Root`. The base compile still asked for `cycle.Items()`.
    s.edit(
      fixture(headerText = "hello", rows = ROWS)
        .replace("    Items()\n", "    Row(\"solo\")\n")
        .replace(ITEMS_DECL, ""),
    )
    val cycle = s.reload()

    assertTrue("the delta must still COMPILE — this is a refusal, not a build failure: ${cycle.errors}", cycle.ok)
    assertTrue(
      "…and the plugin's own reason must reach the report, so nobody has to guess why a save did " +
        "nothing. refusals=${cycle.refusals}",
      cycle.refusals.any { "cycle.Items()" in it && "reload delta cannot carry" in it },
    )
    assertTrue(
      "…and the cycle must fall back to a RE-BOOT rather than report a reload that installed 0/4. " +
        "${cycle.refusals}",
      cycle.booted,
    )
    assertEquals(
      "…so the user is looking at their edit, not at the old composition. ${cycle.treeAfter}",
      """
      Root(title="Testbench")
        Header(text="hello")
        Row(badge=4, label="solo")
      """.trimIndent(),
      cycle.treeAfter,
    )
    assertEquals(
      "…and the new subject set replaces the old one, so the NEXT save is judged against what exists now.",
      listOf("cycle.Header()", "cycle.Root()", "cycle.Row(kotlin.String)"),
      s.subjectKeys.sorted(),
    )
  }

  /**
   * The `REARMED` path, which is the one the watch loop actually lives in.
   *
   * `forceRecomposeScopes` is a one-shot guard per composer: the first call arms it and returns `true`, every
   * later call returns `false`, and the force then depends on re-arming the private `forciblyRecompose`
   * field (the shipped runtime's own fallback). So a session's first reload verdict is `FIRST` and every
   * reload after it is `REARMED`. If the re-arm stopped working, the loop would silently degrade to a plain
   * `invalidateAll` (which skippable scopes with unchanged arguments ignore) from the second save onward.
   *
   * Runs without the unstatic rewrite: with it, the swap alone delivers this edit and a broken re-arm would
   * go unnoticed. The forced pass is still product code (Android's `ComposeInvalidator`), so it keeps an
   * edit only it can deliver.
   */
  @Test fun `the second forced pass of a session goes through the REARM fallback and still lands`() {
    unstaticOff()
    val (s, first) = start(fixture(headerText = "hello", rows = ROWS))
    assertTrue(first.errors.toString(), first.ok)

    // Both edits add a call inside `Root`'s skipping wrapper, which is the shape only the force reaches.
    s.edit(fixture(headerText = "hello", rows = ROWS).replace("    Items()\n", "    Items()\n    Header()\n"))
    val one = s.reload()
    assertEquals("arrange: the first forced pass arms the guard. ${one.report}", "FIRST", one.forceVerdict)
    assertEquals(listOf("+   Header(text=\"hello\")"), one.treeChanges)

    s.edit(
      fixture(headerText = "hello", rows = ROWS)
        .replace("    Items()\n", "    Items()\n    Header()\n    Header()\n"),
    )
    val two = s.reload()

    assertEquals(
      "the guard is consumed, so this pass depends on the private-field re-arm. ${two.report}",
      "REARMED",
      two.forceVerdict,
    )
    assertEquals(
      "…and the edit must STILL land. If the re-arm ever stopped working this is the only assertion " +
        "in the suite that would notice, and the watch loop is in this regime for its entire life after " +
        "the first save. ${two.report}",
      listOf("+   Header(text=\"hello\")"),
      two.treeChanges,
    )
    assertTrue("…through the force, not the swap. ${two.report}", two.neededInvalidation)
  }

  /**
   * Two re-boots in one session must not resurrect the first one's compile.
   *
   * The delta entry's JVM name is deterministic (`…reload.delta.HotswanInstallDeltaV1Kt`, with no module
   * discriminator) and a compile that refuses a delta emits no entry at all. So a work directory re-used
   * across cycles would leave the previous entry findable, loadable and invokable, and the cycle would report
   * `installed 4/4` while installing the previous save's bodies. The staged sources have the mirror-image
   * failure: a deleted fixture compiled from a stale copy, forever, with a diagnostic naming a path the user
   * cannot clear.
   *
   * Both are closed twice over: every compile gets a directory that has never been used, and
   * `InProcessCompiler` empties the one it is given anyway. This drives the sequence that needs both.
   *
   * `refusals` is broad because the plugin has several ways to say "this delta carries nothing", depending
   * on which declaration went missing. `FirDeltaEntryGenerationExtension.entryOwnerOf` elects the canonical
   * minimum of the requested names as the single fragment that may generate the entry, so deleting the
   * alphabetically first requested subject means no entry exists at all ("this module declares none of
   * them", over a module that declares two of the three), while deleting any other subject takes the
   * per-key "reload delta cannot carry …" path. Both fail closed; only the wording differs, so the loop
   * matches every delta-related diagnostic rather than one phrasing.
   */
  @Test fun `two refused saves in a row each re-boot honestly rather than replaying a stale entry`() {
    val (s, first) = start(fixture(headerText = "hello", rows = ROWS))
    assertTrue(first.errors.toString(), first.ok)

    s.edit(fixture(headerText = "hello", rows = ROWS).replace("    Items()\n", "    Row(\"solo\")\n").replace(ITEMS_DECL, ""))
    val one = s.reload()
    assertTrue("arrange: the first refusal must re-boot. ${one.refusals}", one.booted)

    // …and now a second declaration goes, against a session that has already re-booted once.
    s.edit(
      fixture(headerText = "hello", rows = ROWS)
        .replace("    Items()\n", "    Row(\"solo\")\n")
        .replace(ITEMS_DECL, "")
        .replace("    Header()\n", "")
        .replace(HEADER_DECL, ""),
    )
    val two = s.reload()

    assertTrue("the second refusal must ALSO be reported, not silently replayed: ${two.errors}", two.ok)
    assertTrue(
      "…and it must be a re-boot with the plugin's own reason, not an `installed 4/4` over a stale " +
        "entry from the first boot's output directory. installed=${two.installed} refusals=${two.refusals}",
      two.booted && two.refusals.any { "cycle.Header()" in it },
    )

    assertEquals(
      "…and the composition must be the one the CURRENT sources describe.",
      """
      Root(title="Testbench")
        Row(badge=4, label="solo")
      """.trimIndent(),
      two.treeAfter,
    )
    assertEquals(
      "…and the re-boot still owes the user a diff of what their edit did.",
      listOf("-   Header(text=\"hello\")"),
      two.treeChanges,
    )
  }

  /**
   * Fixtures may live in sub-directories, and a deleted file must stay deleted.
   *
   * The staging area is re-created per compile, so a file the user removed cannot be compiled from a copy
   * they cannot see, which would otherwise be a permanent failure with a diagnostic naming a path that does
   * not exist.
   */
  @Test fun `a fixture in a sub-directory is compiled, and deleting it does not resurrect it`() {
    val dir = tmp.newFolder("fixtures")
    File(dir, "Fixture.kt").writeText(
      fixture(headerText = "hello", rows = ROWS).replace("    Items()\n", "    Items()\n    Extra()\n"),
    )
    val sub = File(dir, "sub").apply { mkdirs() }
    File(sub, "Extra.kt").writeText(
      """
      package cycle

      import androidx.compose.runtime.Composable
      import com.skydoves.compose.hotswan.testbench.Node

      @Composable
      fun Extra() {
        Node("Extra", mapOf("from" to "sub"))
      }
      """.trimIndent(),
    )
    val s = ReloadSession(dir, tmp.newFolder("work"))
    session = s
    val booted = s.start()

    assertTrue("a sub-directory fixture must compile: ${booted.errors}", booted.ok)
    assertTrue("…and be reachable as a reload subject: ${s.subjectKeys}", "cycle.Extra()" in s.subjectKeys)
    assertEquals(
      baseTree + "\n  Extra(from=\"sub\")",
      booted.treeAfter,
    )

    File(sub, "Extra.kt").delete()
    File(dir, "Fixture.kt").writeText(fixture(headerText = "hello", rows = ROWS))
    val after = s.reload()

    assertTrue(
      "deleting the file must not leave a staged copy behind to compile forever: ${after.errors}",
      after.ok,
    )
    assertEquals("…and the tree must lose it. ${after.treeAfter}", baseTree, after.treeAfter)
  }

  /** Two packages produce a generated host the user cannot open, so the loop refuses up front. */
  @Test fun `fixtures declaring two packages are refused with both packages named`() {
    val dir = tmp.newFolder("fixtures")
    File(dir, "A.kt").writeText(fixture(headerText = "hello", rows = ROWS))
    File(dir, "B.kt").writeText("package other\n\nval unused: Int = 1\n")
    val s = ReloadSession(dir, tmp.newFolder("work"))
    session = s
    val booted = s.start()

    assertFalse("the boot must be refused", booted.ok)
    assertTrue(
      "…naming both packages, because the failure would otherwise appear inside a GENERATED file the " +
        "user cannot open: ${booted.errors}",
      booted.errors.single().let { "package cycle" in it && "package other" in it },
    )
  }

  // ── The checked-in fixture the `watch` task actually drives ─────────────────────────────────────

  /**
   * `testbench/fixtures/` is what `./gradlew :testbench:watch` compiles, so a broken one is a broken command,
   * and nothing else in this suite would notice. Copied into a temp directory rather than edited in place: a
   * test that mutates a checked-in file can leave the repository dirty when it fails.
   */
  @Test fun `the checked-in watch fixture boots and reloads`() {
    val projectDir = File(
      requireNotNull(System.getProperty("hotswan.testbench.projectDir")) {
        "-Dhotswan.testbench.projectDir was not set; see testbench/build.gradle.kts"
      },
    )
    val shipped = File(projectDir, "fixtures")
    assertTrue("the watch fixture directory must exist at ${shipped.absolutePath}", shipped.isDirectory)

    val dir = tmp.newFolder("shipped-fixtures")
    shipped.listFiles()!!.filter { it.extension == "kt" }.forEach { it.copyTo(File(dir, it.name)) }

    val s = ReloadSession(dir, tmp.newFolder("shipped-work"))
    session = s
    val first = s.start()
    assertTrue("the shipped fixture must compile: ${first.errors}", first.ok)
    assertEquals(
      """
      Root(title="Testbench")
        Header(text="Compose HotSwan testbench")
        Row(badge=5, label="alpha")
        Row(badge=5, label="bravo")
        Row(badge=7, label="charlie")
      """.trimIndent(),
      first.treeAfter,
    )

    val f = File(dir, "WatchFixture.kt")
    f.writeText(f.readText().replace("Compose HotSwan testbench", "edited"))
    val cycle = s.reload()
    assertTrue(cycle.errors.toString(), cycle.ok)
    assertEquals(
      "the shipped fixture must be able to REFLECT an edit — a watch loop over a fixture that cannot " +
        "is exactly the false green this testbench exists to prevent. ${cycle.report}",
      listOf("-   Header(text=\"Compose HotSwan testbench\")", "+   Header(text=\"edited\")"),
      cycle.treeChanges,
    )
  }
}
