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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A body the instant reload installed is interpreted from the op-stream, so a literal edit into it cannot be patched
 * through the compiled literal key. These tests pin which files are marked as interpreted and how a literal edit is
 * routed or declined.
 */
class IosInterpretedFilesTest {

  private val screen = "/p/app/src/commonMain/kotlin/Screen.kt"
  private val card = "/p/app/src/commonMain/kotlin/Card.kt"

  // The success lines exactly as a simulator run prints them.
  private val instant = "hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed) " +
    "(udid=AAAAAAAA-0000-4000-8000-000000000001, bundle=com.example.app) route=instant\n"
  private val delta = "hotswan-ios: reloaded hotswanfast instantly (1 update(s), no rebuild needed) " +
    "(udid=AAAAAAAA-0000-4000-8000-000000000001, bundle=com.example.app) route=delta\n"
  private val noop = "hotswan-ios: reloaded hotswanfast instantly (0 update(s), no rebuild needed) " +
    "(udid=AAAAAAAA-0000-4000-8000-000000000001, bundle=com.example.app) route=noop\n"
  private val delivered = "hotswan-ios: delivered hotswanreload7.framework → /Users/x/Library/Documents\n"

  @Test fun `an instant reload marks the files it installed, and only those`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant, nowMs = 1_000)
    assertEquals(listOf(screen), files.interpretedAmong(listOf(screen, card), launchStampMs = 500))
  }

  @Test fun `an instant push marks every file it names as installed, not only the saved one`() {
    // Card.kt was saved; Screen.kt differed from the install too (a literal edit earlier), so the push carried it.
    val files = IosInterpretedFiles()
    val output = instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n$IOS_INTERPRETED_SOURCE_HEAD$card\n"
    files.record(listOf(card), output, nowMs = 1_000, overlaid = { error("a task that names its files is believed") })
    assertEquals(listOf(screen, card), files.interpretedAmong(listOf(screen, card), launchStampMs = 500))
  }

  @Test fun `a task too old to name its files leaves the literal-moved files marked too`() {
    val files = IosInterpretedFiles()
    files.record(listOf(card), instant, nowMs = 1_000, overlaid = { listOf(screen) })
    assertEquals(listOf(screen, card), files.interpretedAmong(listOf(screen, card), launchStampMs = 500))
  }

  @Test fun `a named list is what was installed, so a literal-moved file it leaves out stays on the literal path`() {
    val files = IosInterpretedFiles()
    files.record(listOf(card), instant + "$IOS_INTERPRETED_SOURCE_HEAD$card\n", nowMs = 1_000, overlaid = { listOf(screen) })
    assertEquals(listOf(card), files.interpretedAmong(listOf(screen, card), launchStampMs = 500))
  }

  @Test fun `a delta of the file unmarks it, since the delta installs compiled bodies with their wrappers`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant, nowMs = 1_000)
    files.record(listOf(screen), delta, nowMs = 2_000)
    assertEquals(emptyList<String>(), files.interpretedAmong(listOf(screen), launchStampMs = 500))
  }

  @Test fun `a zero that changed nothing leaves the marks as they were`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant, nowMs = 1_000)
    files.record(listOf(screen), noop, nowMs = 2_000)
    assertEquals(listOf(screen), files.interpretedAmong(listOf(screen), launchStampMs = 500))
  }

  @Test fun `a delivered framework clears every mark, but not one set by the same output`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant, nowMs = 1_000)
    files.record(listOf(card), delivered, nowMs = 2_000)
    assertEquals(emptyList<String>(), files.interpretedAmong(listOf(screen, card), launchStampMs = 500))
    // Two simulators in one output: one warm-restarted, the other took the instant reload. The safe order keeps it.
    files.record(listOf(card), delivered + instant, nowMs = 3_000)
    assertEquals(listOf(card), files.interpretedAmong(listOf(card), launchStampMs = 500))
  }

  @Test fun `a launch after the mark drops it, and an unknown launch keeps it`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant, nowMs = 1_000)
    assertEquals("launched before the install", listOf(screen), files.interpretedAmong(listOf(screen), launchStampMs = 900))
    assertEquals("launch unknown", listOf(screen), files.interpretedAmong(listOf(screen), launchStampMs = 0))
    assertEquals("relaunched since", emptyList<String>(), files.interpretedAmong(listOf(screen), launchStampMs = 1_100))
    assertEquals("and the drop is kept", emptyList<String>(), files.interpretedAmong(listOf(screen), launchStampMs = 0))
  }

  @Test fun `an iOS leg whose output was not read marks every file it changed`() {
    val files = IosInterpretedFiles()
    files.markUnobserved(listOf(screen, card), nowMs = 1_000)
    assertEquals(listOf(screen, card), files.interpretedAmong(listOf(screen, card), launchStampMs = 0))
  }

  @Test fun `a route word outside a success line is not a route`() {
    val files = IosInterpretedFiles()
    files.record(listOf(screen), "hotswan-ios: note — a line quoting route=instant\n", nowMs = 1_000)
    assertEquals(emptyList<String>(), files.interpretedAmong(listOf(screen), launchStampMs = 0))
  }

  @Test fun `without a literal state a marked file declines as a whole, and names itself`() {
    val none = iosLiteralDecision(listOf(screen to "Screen.kt:40"), null, emptySet(), emptySet()) { null }
    assertEquals(IosLiteralDecision.Allow(emptyMap()), none)
    val decline = iosLiteralDecision(listOf(screen to "Screen.kt:40", card to "Card.kt:9"), null, emptySet(), setOf(screen, card)) { null }
    val reason = (decline as IosLiteralDecision.Decline).reason
    assertTrue(reason, reason.startsWith("interpreted-body: Screen.kt, Card.kt run(s) a body the instant reload"))
  }

  @Test fun `the mirrored wire words match what the reload task prints`() {
    val task = source("interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt")
    assertTrue("the socket arm's route", task.contains("route={}") && task.contains("IOS_ROUTE_NOOP else \"instant\""))
    assertTrue("the delta arm's route", task.contains("\"route=delta\""))
    assertTrue(task.contains("internal const val HOTSWAN_CONTAINER_MARKER_NAME: String = \"$IOS_CONTAINER_MARKER_NAME\""))
    // One line per installed file, at quiet (the IDE runs Gradle with `-q`).
    assertTrue(task.contains("internal const val IOS_INTERPRETED_SOURCE_HEAD: String = \"$IOS_INTERPRETED_SOURCE_HEAD\""))
    assertTrue(task.contains("iosInterpretedSourceLines(push).forEach { logger.quiet(it) }"))
    assertTrue("the head must never be a streamed or failure-reason line", "hotswan-ios:" !in IOS_INTERPRETED_SOURCE_HEAD)
    // The literal state and the interpreted namespace, in lockstep across the task, the producer and the runtime.
    assertTrue(task.contains("internal const val IOS_LITERAL_STATE_HEAD: String = \"$IOS_LITERAL_STATE_HEAD\""))
    assertTrue(task.contains("internal const val IOS_LITERAL_HOME_HEAD: String = \"$IOS_LITERAL_HOME_HEAD\""))
    assertTrue("hotswan-ios:" !in IOS_LITERAL_STATE_HEAD && "hotswan-ios:" !in IOS_LITERAL_HOME_HEAD)
    val producer = source("interpreter-compiler-pre/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/pre/OpStreamProducer.kt")
    assertTrue(producer.contains("internal const val INTERPRETED_LITERAL_KEY_PREFIX: String = \"$IOS_INTERPRETED_LITERAL_KEY_PREFIX\""))
    val runtime = source("hotswan-ios/interpreter-runtime-compose/src/commonMain/kotlin/com/skydoves/compose/hotswan/reload/OpStreamInterpreter.kt")
    assertTrue(runtime.contains("const val INTERPRETED_LITERAL_KEY_PREFIX: String = \"$IOS_INTERPRETED_LITERAL_KEY_PREFIX\""))
  }

  @Test fun `the compiled-source lines parse, match the reload task's head, and reach the analyzer from both sites`() {
    val out = delta + "hotswan-compiled: abc /p/A.kt\nhotswan-compiled: - /p/B.kt\nhotswan-compiled: - *\n"
    assertEquals(mapOf("/p/A.kt" to "abc", "/p/B.kt" to null, HOTSWAN_COMPILED_UNNAMED to null), compiledSourceClaims(out))
    assertEquals(emptyMap<String, String?>(), compiledSourceClaims(instant))
    assertTrue(iosDeltaLanded(delta))
    assertTrue("a route word outside a success line is not a route", !iosDeltaLanded("hotswan-ios: note — quoting route=delta\n"))
    assertTrue("a delta that names nothing is an older plugin", compiledSourcesUnnamed(emptyMap(), delta))
    assertTrue("a `*` line names carried bodies no manifest placed", compiledSourcesUnnamed(compiledSourceClaims(out), out))
    assertTrue("a named delta", !compiledSourcesUnnamed(mapOf("/p/A.kt" to "abc"), delta + "hotswan-compiled: abc /p/A.kt\n"))
    assertTrue("an instant push delivers no compiled body", !compiledSourcesUnnamed(emptyMap(), instant))
    val task = source("interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadIosTask.kt")
    assertTrue(task.contains("internal const val HOTSWAN_COMPILED_SOURCE_HEAD: String = \"$HOTSWAN_COMPILED_SOURCE_HEAD\""))
    assertTrue(task.contains("\"\$HOTSWAN_COMPILED_SOURCE_HEAD- $HOTSWAN_COMPILED_UNNAMED\""))
    assertTrue("the head must never be a streamed or failure-reason line", "hotswan-ios:" !in HOTSWAN_COMPILED_SOURCE_HEAD)
    val service = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt")
    assertEquals("phase 1 and the full leg", 2, Regex("recordCompiledSources\\((observed|it)\\)").findAll(service).count())
  }

  @Test fun `the reload flow records every route it reads, and the literal gate consults it`() {
    val service = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt")
    val overlaid = "com.skydoves.compose.hotswan.analyzer.LiteralDiffAnalyzer::overlaidFiles"
    assertTrue(service.contains("iosInterpretedFiles.record(changedFiles, observed, System.currentTimeMillis(), $overlaid)"))
    assertTrue(service.contains("iosInterpretedFiles.markUnobserved(changedFiles, System.currentTimeMillis())"))
    assertTrue(
      service.replace(Regex("""\s+"""), " ")
        .contains("fullIosOutput?.let { iosInterpretedFiles.record(changedFiles, it, System.currentTimeMillis(), $overlaid)"),
    )
    val gate = source("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotSwanService.kt")
    assertTrue(
      gate.contains(
        "hotReload.iosLiteralDecision(lr.changes.map { it.key }, changedFiles, literalPlan.iosUdids, settings.iosBundleId.trim())",
      ),
    )
    assertTrue(gate.contains("val interpretedBlocks = iosDecision is IosLiteralDecision.Decline"))
    assertTrue(gate.contains("if (lr.isLiteralOnly && lr.changes.isNotEmpty() && !interpretedBlocks && !relaunched) {"))
    assertTrue("the iOS leg sends each patch under its reader's key", gate.contains("declineAfterRelaunch = true, iosKeys = iosKeys"))
    assertTrue(service.contains(".mapKeys { (key, _) -> iosKeys[key] ?: key }"))
    assertTrue(
      "a landing drops the interpreted keys of the literals it put back, as it drops the compiled ones",
      gate.contains("val keys = patchedKeys + patchedKeys.map { IOS_INTERPRETED_LITERAL_KEY_PREFIX + it }"),
    )
  }

  // ── the literal state an instant push prints, and the decision it drives ────────────────────────────────────

  private val theme = "/p/app/src/commonMain/kotlin/Theme.kt"

  private fun home(base: String, path: String, read: String, own: String, blind: String, vararg foreign: String) =
    "$IOS_LITERAL_HOME_HEAD$base\t$path\t$read\t$own\t$blind" + foreign.joinToString("") { "\t$it" } + "\n"

  /**
   * Screen.kt: an installed body reads 40 and 55 (its own) and 70 (a same-file val), reads 90 as a constant, and reads
   * a literal of Theme.kt as a constant.
   */
  private val stateLines = "${IOS_LITERAL_STATE_HEAD}1\n" + home("h-screen", screen, "40,55,70", "40,55", "90", theme)

  private fun state(lines: String = stateLines) = parseIosLiteralState(lines, nowMs = 1_000)!!

  private fun decide(
    changes: List<Pair<String?, String>>,
    drift: Set<String> = setOf(screen),
    hashes: Map<String, String> = mapOf(screen to "h-screen"),
    state: IosLiteralState? = state(),
  ) = iosLiteralDecision(changes, state, drift, setOf(screen), hashes::get)

  private fun declined(d: IosLiteralDecision): String = (d as IosLiteralDecision.Decline).reason

  @Test fun `the literal state parses whole, and anything short of whole is no state`() {
    val parsed = state()
    assertEquals(setOf(screen), parsed.homes.keys)
    val h = parsed.homes.getValue(screen)
    assertEquals("h-screen", h.base)
    assertEquals(setOf(40, 55, 70), h.read)
    assertEquals(setOf(40, 55), h.own)
    assertEquals(setOf(90), h.blind)
    assertEquals(setOf(theme), h.foreign)
    assertEquals("no other file", emptySet<String>(), state("${IOS_LITERAL_STATE_HEAD}1\n" + home("h", screen, "", "", "")).homes.getValue(screen).foreign)
    assertEquals("an empty state is a state", emptyMap<String, IosLiteralHome>(), parseIosLiteralState("${IOS_LITERAL_STATE_HEAD}0\n", 1)!!.homes)
    assertNull("no head", parseIosLiteralState(home("h", screen, "", "", ""), 1))
    assertNull("a home short", parseIosLiteralState("${IOS_LITERAL_STATE_HEAD}2\n" + home("h", screen, "", "", ""), 1))
    assertNull("a bad offset", parseIosLiteralState("${IOS_LITERAL_STATE_HEAD}1\n" + home("h", screen, "4x", "", ""), 1))
    assertNull("a field missing", parseIosLiteralState("${IOS_LITERAL_STATE_HEAD}1\n$IOS_LITERAL_HOME_HEAD" + "h\t$screen\t1\t1\n", 1))
    assertEquals("two simulators that agree", setOf(screen), parseIosLiteralState(stateLines + stateLines, 1)!!.homes.keys)
    assertNull(
      "two simulators that disagree",
      parseIosLiteralState(stateLines + "${IOS_LITERAL_STATE_HEAD}1\n" + home("h-screen", screen, "40", "40", ""), 1),
    )
    assertEquals("a base of `-` is unknown", null, state("${IOS_LITERAL_STATE_HEAD}1\n" + home("-", screen, "", "", "")).homes.getValue(screen).base)
  }

  /** The truth table: one row per reader shape, each against the decision under test. */
  @Test fun `each changed literal goes where every reader of it reads, or the save declines`() {
    val i = IOS_INTERPRETED_LITERAL_KEY_PREFIX
    // An installed body's own literal: only that body reads it, under the interpreted key, in a re-based file too.
    assertEquals(IosLiteralDecision.Allow(mapOf("Screen.kt:40" to "${i}Screen.kt:40")), decide(listOf(screen to "Screen.kt:40")))
    assertEquals(
      "and outside a re-based file",
      IosLiteralDecision.Allow(mapOf("Screen.kt:55" to "${i}Screen.kt:55")),
      decide(listOf(screen to "Screen.kt:55"), drift = emptySet()),
    )
    // A literal an installed body reads and compiled code reads too (a same-file val): two keys from two texts.
    assertTrue(declined(decide(listOf(screen to "Screen.kt:70"))).contains("read both by a body the instant reload installed"))
    // A literal the installed body reads as a constant.
    assertTrue(declined(decide(listOf(screen to "Screen.kt:90"))).contains("read as a constant"))
    // A literal only compiled code reads, in a file an instant save re-based: its compiled key may be another offset.
    assertTrue(declined(decide(listOf(screen to "Screen.kt:120"))).contains("left on the offsets of their own build"))
    // ...and in a file no instant save re-based: the key it has.
    assertEquals(
      IosLiteralDecision.Allow(mapOf("Screen.kt:120" to "Screen.kt:120")),
      decide(listOf(screen to "Screen.kt:120"), drift = emptySet()),
    )
    // Installed bodies compiled from another text than the one the key is an offset into.
    assertTrue(
      declined(decide(listOf(screen to "Screen.kt:40"), hashes = mapOf(screen to "other"))).contains("compiled from a text other"),
    )
    assertTrue("no base at all", declined(decide(listOf(screen to "Screen.kt:40"), hashes = emptyMap())).contains("compiled from a text other"))
    // Another file whose literal an installed body reads as a constant: its offsets are of a text the IDE may not hold.
    assertTrue(declined(decide(listOf(theme to "Theme.kt:9"), drift = emptySet())).contains("reads a literal of Theme.kt as a constant"))
    // ...by path: a file with the same name elsewhere is not that file.
    val otherTheme = "/p/lib/src/commonMain/kotlin/Theme.kt"
    assertEquals(
      IosLiteralDecision.Allow(mapOf("Theme.kt:9" to "Theme.kt:9")),
      decide(listOf(otherTheme to "Theme.kt:9"), drift = emptySet()),
    )
    // A file with no installed stream: as before, unless an instant save re-based it.
    assertEquals(IosLiteralDecision.Allow(mapOf("Card.kt:7" to "Card.kt:7")), decide(listOf(card to "Card.kt:7")))
    assertTrue(declined(decide(listOf(card to "Card.kt:7"), drift = setOf(card))).contains("left on the offsets of their own build"))
    // A key no single saved file has.
    assertTrue(declined(decide(listOf(null to "Screen.kt:40"))).contains("names no single saved file"))
    // A batch is allowed only whole, each key mapped on its own.
    assertEquals(
      IosLiteralDecision.Allow(mapOf("Screen.kt:40" to "${i}Screen.kt:40", "Card.kt:7" to "Card.kt:7")),
      decide(listOf(screen to "Screen.kt:40", card to "Card.kt:7")),
    )
    assertTrue(declined(decide(listOf(screen to "Screen.kt:40", screen to "Screen.kt:90"))).contains("read as a constant"))
  }

  @Test fun `an instant push re-bases its saved files and replaces the state, and a delta forgets its files' streams`() {
    val files = IosInterpretedFiles()
    val hashes = mapOf(screen to "h-screen")
    files.record(listOf(screen), instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n" + stateLines, nowMs = 1_000)
    assertEquals(
      IosLiteralDecision.Allow(mapOf("Screen.kt:40" to "${IOS_INTERPRETED_LITERAL_KEY_PREFIX}Screen.kt:40")),
      files.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get),
    )
    assertTrue("re-based", files.literalDecision(listOf(screen to "Screen.kt:120"), 500, hashes::get) is IosLiteralDecision.Decline)
    // A later push that installed nothing in Screen.kt replaces the state: its own literal no longer has an installed reader.
    files.record(listOf(card), instant + "${IOS_LITERAL_STATE_HEAD}0\n", nowMs = 2_000)
    assertTrue(
      "still re-based, now with no installed body to patch",
      files.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get) is IosLiteralDecision.Decline,
    )
    // A delta of Screen.kt compiles every body of it with its wrappers: no longer re-based, and no streams there.
    files.record(listOf(screen), instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n" + stateLines, nowMs = 3_000)
    files.record(listOf(screen), delta + "hotswan-compiled: h-screen $screen\n", nowMs = 4_000)
    assertEquals(
      IosLiteralDecision.Allow(mapOf("Screen.kt:40" to "Screen.kt:40")),
      files.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get),
    )
  }

  @Test fun `a delta that compiled a file it did not save forgets that file's streams too`() {
    val hashes = mapOf(screen to "h-screen")
    val files = IosInterpretedFiles()
    files.record(listOf(screen), instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n" + stateLines, nowMs = 1_000)
    // Card.kt was saved; the delta also carried Screen.kt, which differs from the installed build, compiled over its stream.
    files.record(listOf(card), delta + "hotswan-compiled: x $card\nhotswan-compiled: h-screen $screen\n", nowMs = 2_000)
    val decision = files.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get)
    assertTrue(
      "no stream is left to take the interpreted key, and Screen.kt is still re-based: the structural reload",
      decision is IosLiteralDecision.Decline,
    )
    // A delta whose lines cannot name every file it compiled leaves no stream it can vouch for: the whole-file rule.
    val unnamed = IosInterpretedFiles()
    unnamed.record(listOf(screen), instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n" + stateLines, nowMs = 1_000)
    unnamed.record(listOf(card), delta + "hotswan-compiled: - *\n", nowMs = 2_000)
    assertTrue(unnamed.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get) is IosLiteralDecision.Decline)
    assertTrue(
      "the old rule's own words",
      (unnamed.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get) as IosLiteralDecision.Decline)
        .reason.contains("did not say which literals"),
    )
  }

  @Test fun `a push without a state, an unreadable leg, a delivery and a relaunch each put the whole-file rule back`() {
    val hashes = mapOf(screen to "h-screen")
    val known = instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n" + stateLines
    fun allowedOwn(files: IosInterpretedFiles, launch: Long = 500) =
      files.literalDecision(listOf(screen to "Screen.kt:40"), launch, hashes::get) is IosLiteralDecision.Allow

    val older = IosInterpretedFiles().apply {
      record(listOf(screen), known, nowMs = 1_000)
      record(listOf(screen), instant + "$IOS_INTERPRETED_SOURCE_HEAD$screen\n", nowMs = 2_000)
    }
    assertFalse("a push that printed no state: the old rule, and Screen.kt is marked", allowedOwn(older))

    val unread = IosInterpretedFiles().apply {
      record(listOf(screen), known, nowMs = 1_000)
      markUnobserved(listOf(screen), nowMs = 2_000)
    }
    assertFalse(allowedOwn(unread))

    val delivered = IosInterpretedFiles().apply {
      record(listOf(screen), known, nowMs = 1_000)
      record(listOf(card), this@IosInterpretedFilesTest.delivered, nowMs = 2_000)
    }
    assertEquals(
      "a fresh image: nothing installed, nothing re-based, every key as it is",
      IosLiteralDecision.Allow(emptyMap()),
      delivered.literalDecision(listOf(screen to "Screen.kt:40"), 500, hashes::get),
    )

    val relaunched = IosInterpretedFiles().apply { record(listOf(screen), known, nowMs = 1_000) }
    assertEquals(
      "launched after the push: its streams and its re-base are gone",
      IosLiteralDecision.Allow(emptyMap()),
      relaunched.literalDecision(listOf(screen to "Screen.kt:40"), launchStampMs = 1_100, hashes::get),
    )
  }

  private fun source(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
