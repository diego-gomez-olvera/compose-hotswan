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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **The reload surface during the 10–15 s a multi-platform reload takes.**
 *
 * The fast leg can land within seconds while the build does not exit for another 10 s or more, and
 * during that time (a) something must say which leg finished and (b) a queued save must be
 * acknowledged, or the IDE is indistinguishable from wedged.
 *
 * **(a)** A per-leg report keyed on the marker namespace cannot work: `hotReload:` is shared by Android
 * and Desktop, so it would fire only where attribution was already unambiguous and mute the three-leg
 * case. The Gradle emit site tags the line `leg=android` / `leg=desktop`; this file pins what the IDE
 * does with the tag and, just as importantly, that an untagged stream behaves exactly as it does without
 * the tag, since every consumer pins the IDE and the Gradle plugin independently.
 *
 * **(b)** [deferredSaveNotice] is the queued-save acknowledgement.
 *
 * Nothing here runs a real IDE, a Gradle process, or a device. The producer half of the tag lives in
 * `interpreter-compiler-gradle`; what is pinned below is the consumer's contract for a tag of that
 * spelling.
 */
class ReloadResponsivenessTest {

  /** A captured invocation: Android + Desktop + the iOS FULL warm restart. */
  private val threeLegTasks = listOf(
    ":app:androidApp:hotReloadDebug",
    ":app:shared:hotswanReloadJvmMain",
    ":app:shared:hotswanReloadIosSimulatorArm64",
  )

  private val applied = "hotReload: applied — reloadedCount=148"

  // ═════════════ the tag turns the muted three-leg reload into the line the user asked for ═════════════

  @Test fun `the three-leg marker that could not be attributed now names its own leg`() {
    val plan = reloadLegPlan(threeLegTasks)
    // Unchanged, and the reason the tag exists: with no tag the same marker is still unattributable.
    assertNull(perLegVerdict(applied, plan))

    val android = perLegVerdict("$applied leg=android", plan)!!
    assertEquals(ReloadLegTarget.ANDROID, android.leg)
    assertEquals("applied 148 class(es)", android.summary)
    assertEquals(
      "⚡ Android applied 148 class(es) — still running: Desktop, iOS simulator…",
      legProgressLine(android, listOf(ReloadLegTarget.DESKTOP, ReloadLegTarget.IOS_FULL)),
    )

    // …and the other leg of the shared namespace is nameable too, from the same stream.
    assertEquals(ReloadLegTarget.DESKTOP, perLegVerdict("$applied leg=desktop", plan)?.leg)
  }

  @Test fun `both legs of the shared namespace report, in stream order, off one invocation`() {
    val seen = mutableListOf<String>()
    val reader = ReloadLegProgressReader(reloadLegPlan(threeLegTasks)) { verdict, pending ->
      legProgressLine(verdict, pending)?.let { seen += it }
    }
    listOf(
      "hotReload: markers=1",
      "hotswan-ios: markers=1",
      "hotReload: applied — reloadedCount=204 leg=desktop",
      "hotReload: applied — reloadedCount=148 leg=android",
      "hotswan-ios: delivered hotswanreload6.framework → /tmp/x (udid=U, bundle=b)",
    ).forEach(reader::onLine)
    assertEquals(
      listOf(
        "⚡ Desktop applied 204 class(es) — still running: Android, iOS simulator…",
        "⚡ Android applied 148 class(es) — still running: iOS simulator…",
      ),
      seen,
    )
  }

  @Test fun `the three-leg run, replayed with the tag, says DESKTOP once, the leg that actually applied`() {
    // Pinned against a real run's output rather than a plausible sentence. In each of its three-leg
    // invocations the Android leg failed (a ConnectException on 8640, `:app:androidApp:hotReloadDebug`
    // among the failed tasks), so the surviving `applied` marker is the Desktop push to 8621, and with the
    // tag that is what the user is told, rather than "applied on the connected device" when the connected
    // device had just failed.
    val seen = mutableListOf<String>()
    val reader = ReloadLegProgressReader(reloadLegPlan(threeLegTasks)) { verdict, pending ->
      legProgressLine(verdict, pending)?.let { seen += it }
    }
    listOf(
      "hotReload: markers=1",
      "hotswan-ios: markers=1",
      "hotReload → 127.0.0.1:8601  209 class(es), 0 group key(s) [app-detected]",
      "hotReload → 127.0.0.1:8621  204 class(es), 0 group key(s) [app-detected]",
      "hotReload: applied — reloadedCount=148 leg=desktop",
      "hotReload: rendered — the app re-composed and its composition settled in 414ms",
      "hotswan-ios: delivered hotswanreload6.framework → /…/hotswanreload6.framework (udid=880C, bundle=b)",
      // …and the capture's second copy of the same marker (doubled output). One note, not two: the latch
      // is what makes the count honest.
      "hotReload: applied — reloadedCount=148 leg=desktop",
      "> hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8640 — is the app running…",
      "BUILD FAILED in 14s",
    ).forEach(reader::onLine)
    assertEquals(listOf("⚡ Desktop applied 148 class(es) — still running: Android, iOS simulator…"), seen)
  }

  @Test fun `a progress note produced via the tag is still not mistaken for a verdict`() {
    // Same guarantee `MultiPlatformReloadLegPlanTest` makes for the untagged shapes: `classifyLogColor`
    // reads prose, and a tag-produced line reaches the same renderer.
    val plan = reloadLegPlan(threeLegTasks)
    for (tag in listOf("android", "desktop")) {
      val verdict = perLegVerdict("$applied leg=$tag", plan)!!
      val line = legProgressLine(verdict, plan.map { it.target }.filterNot { it == verdict.leg })!!
      assertEquals(line, LogColor.NEUTRAL, classifyLogColor(line))
    }
  }

  // ═════════════ …without giving up either half of the soundness rule ═════════════

  @Test fun `the per-target soundness field is what the tag path obeys`() {
    // The tag settles attribution. Completion is still the plan's to prove, and `isSoleReporterForTarget`
    // is the field that proves it. Flip it by hand: the marker, the tag and the leg are all unchanged and
    // the verdict must vanish. This fails if the rule is ever re-derived inline at the read site.
    val nameable = reloadLegPlan(threeLegTasks)
    val muted = nameable.map { it.copy(isSoleReporterForTarget = false) }
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied leg=android", nameable)?.leg)
    assertNull(perLegVerdict("$applied leg=android", muted))
  }

  @Test fun `a leg spanning two modules is STILL muted, tag or no tag`() {
    // Two `hotReload<Variant>` tasks are two emitters of the same tag: the first `applied` would retire a
    // leg that is still pushing. The tag cannot fix that half and must not appear to.
    val plan = reloadLegPlan(
      listOf(":app:hotReloadDebug", ":feature:home:hotReloadDebug", ":app:shared:hotswanReloadJvmMain"),
    )
    val android = plan.single { it.target == ReloadLegTarget.ANDROID }
    assertEquals(2, android.tasks.size)
    assertFalse(android.isSoleReporterForTarget)
    assertNull(perLegVerdict("$applied leg=android", plan))
    // …while the single-task Desktop leg in the same invocation is nameable, which is the whole gain of
    // moving from per-namespace to per-target: per-namespace attribution mutes both.
    assertFalse("per-namespace still says no", plan.single { it.target == ReloadLegTarget.DESKTOP }.canReportIndependently)
    assertEquals(ReloadLegTarget.DESKTOP, perLegVerdict("$applied leg=desktop", plan)?.leg)
  }

  @Test fun `a tag naming a leg that is not in this invocation invents nothing`() {
    val androidOnly = reloadLegPlan(listOf(":app:hotReloadDebug"))
    assertNull(perLegVerdict("$applied leg=desktop", androidOnly))
    // …and the same line without the tag is the pre-tag answer, unchanged.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict(applied, androidOnly)?.leg)
  }

  @Test fun `a tag this build cannot map REFUSES — it does not fall back to guessing`() {
    // An unknown spelling is evidence against the untagged inference, not an absence of evidence: the
    // untagged rule would name Android here, and the line says it came from something else.
    val androidOnly = reloadLegPlan(listOf(":app:hotReloadDebug"))
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict(applied, androidOnly)?.leg)
    assertNull(perLegVerdict("$applied leg=jvm", androidOnly))
    assertNull(perLegVerdict("$applied leg=", androidOnly))
  }

  @Test fun `the tag is case-insensitive and position-independent`() {
    val plan = reloadLegPlan(threeLegTasks)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied leg=ANDROID", plan)?.leg)
    assertEquals(
      ReloadLegTarget.ANDROID,
      perLegVerdict("hotReload: applied leg=android — reloadedCount=148", plan)?.leg,
    )
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("> $applied leg=android", plan)?.leg)
  }

  @Test fun `only a whole-word leg= is a tag, so an embedded one cannot hijack the line`() {
    // The left boundary of the tag pattern (a lookbehind for whitespace-or-start; see the test below for
    // why not `\b`). Without one, any `…<word>leg=<x>…` in the line (a package or class name the marker
    // happens to carry) would be read as the producer naming a leg, and (per the refusal rule above) would
    // mute an otherwise nameable marker. Two legs are in the plan so the untagged fallback has an
    // unambiguous answer to fall back to.
    val plan = reloadLegPlan(listOf(":app:hotReloadDebug", ":app:shared:hotswanReloadIosSimulatorArm64"))
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied com.myleg=desktop", plan)?.leg)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied Xleg=", plan)?.leg)
    // …and a real tag in the same line still wins, from the same plan.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied leg=android", plan)?.leg)
  }

  /**
   * **`\b` is not a token boundary.**
   *
   * `\b` fires between any non-word and word character, so `/`, `:`, `.` and `-` would open a tag: a
   * file path, a Gradle path or a dotted name anywhere on the marker line would read as the producer
   * naming a leg. On [threeLegTasks] the untagged marker is unattributable, so the hijack would not add
   * noise to an existing answer; it would manufacture a platform name out of a path.
   *
   * The `\b` pattern is re-run inline on each shape, so the hazard is demonstrated rather than asserted:
   * if a future edit reverts the boundary, the `assertNull` above it is what fails.
   */
  @Test fun `a path on the line is not a leg tag — the boundary is whitespace, not a word boundary`() {
    val plan = reloadLegPlan(threeLegTasks)
    val wordBoundary = Regex("""\bleg=([A-Za-z0-9_.-]*)""")
    assertNull("the premise: untagged, this marker is unattributable on this plan", perLegVerdict(applied, plan))
    for (text in listOf(
      "$applied — /Users/x/leg=desktop",
      "$applied :app:leg=desktop",
      "$applied a.leg=desktop",
      "$applied a-leg=desktop",
    )) {
      assertEquals("the hazard is real, not hypothetical: $text", "desktop", wordBoundary.find(text)?.groupValues?.get(1))
      assertNull("a path is not the producer naming a leg: $text", perLegVerdict(text, plan))
    }
    // …and a real tag beside the very same path still reads, in either order. The boundary costs no note.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied /Users/x/leg=desktop leg=android", plan)?.leg)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied leg=android /Users/x/leg=desktop", plan)?.leg)
  }

  /**
   * **The other end of the same token: a value with a path glued onto it.**
   *
   * The left boundary stops `/Users/x/leg=desktop`; this is `leg=desktop/app`, the producer's own key,
   * with something the tag charset does not admit stuck to its value. It has to be refused, not ignored,
   * and the difference is only visible on a plan that can name a leg: ignoring the token drops through to
   * the untagged inference, which then names the single nameable leg, so a line saying `desktop` would be
   * reported as **Android**. That is the wrong-platform claim this file exists to prevent, reached from
   * the opposite direction, and the three-leg plan cannot see it (its answer is `null` either way).
   *
   * The rule that settles it is already written in [hotReloadLegTargetForTag]'s KDoc for the empty
   * `leg=` case: the producer wrote the key, so the line is making a claim about its origin, and a claim
   * this build cannot read is not licence to guess. A malformed value is exactly that claim.
   */
  @Test fun `a malformed tag value REFUSES — it never falls through to naming the only nameable leg`() {
    val nameable = reloadLegPlan(listOf(":app:hotReloadDebug"))
    // The premise: on this plan the untagged inference has an answer, so "ignored" and "refused" differ.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict(applied, nameable)?.leg)
    for (malformed in listOf(
      "$applied leg=desktop/app",
      "$applied leg=desktop:x",
      "$applied leg=desktop,",
      "$applied leg=/Users/x",
    )) {
      assertNull("a `leg=` the producer wrote but this build cannot map must refuse: $malformed", perLegVerdict(malformed, nameable))
    }
    // …and on the muted plan it is `null` for the ordinary reason, which is why that plan cannot see it.
    val threeLeg = reloadLegPlan(threeLegTasks)
    assertNull(perLegVerdict("$applied leg=desktop/app", threeLeg))
    assertNull(perLegVerdict("$applied leg=desktop:x", threeLeg))
    // The well-formed tags are untouched by the wider capture.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict("$applied leg=android", nameable)?.leg)
    assertNull("still refuses a spelling this build cannot map", perLegVerdict("$applied leg=jvm", nameable))
    assertNull("still refuses an empty value", perLegVerdict("$applied leg=", nameable))
  }

  /**
   * **The rejected remedy, pinned as rejected: anchoring the match to end-of-line.**
   *
   * It moves the hole instead of closing it. `find` is leftmost, so a bare `\b` is hijacked by free text
   * before the tag and a `$` anchor by free text after it: the two are complementary halves of one
   * hazard, and every path shape in the test above still reads `desktop` under `$` whenever the path ends
   * the line. It also makes the tag positional (the coupling `HOT_RELOAD_LEG_TAG`'s KDoc deliberately
   * refuses, across an artifact boundary the IDE does not control) and it loses two shapes that read
   * correctly. Whitespace-delimiting is strictly better on all three counts.
   */
  @Test fun `the REJECTED remedy — an end-of-line anchor moves the hole instead of closing it`() {
    val plan = reloadLegPlan(threeLegTasks)
    val wordBoundary = Regex("""\bleg=([A-Za-z0-9_.-]*)""")
    val endOfLine = Regex("""\bleg=([A-Za-z0-9_.-]*)$""")
    val pathBeforeTag = "$applied /Users/x/leg=desktop leg=android"
    val pathAfterTag = "$applied leg=android /Users/x/leg=desktop"

    // Complementary failures: neither candidate is a boundary rule.
    assertEquals("desktop", wordBoundary.find(pathBeforeTag)?.groupValues?.get(1))
    assertEquals("android", wordBoundary.find(pathAfterTag)?.groupValues?.get(1))
    assertEquals("android", endOfLine.find(pathBeforeTag)?.groupValues?.get(1))
    assertEquals("desktop", endOfLine.find(pathAfterTag)?.groupValues?.get(1))
    // …and `$` does not even close the shape it was proposed for: the path merely has to end the line.
    assertEquals("desktop", endOfLine.find("$applied — /Users/x/leg=desktop")?.groupValues?.get(1))

    // Production reads what the line says, in both orders.
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict(pathBeforeTag, plan)?.leg)
    assertEquals(ReloadLegTarget.ANDROID, perLegVerdict(pathAfterTag, plan)?.leg)

    // The two shapes an anchor would have cost, which production still reads.
    for (kept in listOf("hotReload: applied leg=android — reloadedCount=148", "$applied leg=android (8621)")) {
      assertNull("an anchored match would have gone silent here: $kept", endOfLine.find(kept))
      assertEquals(kept, ReloadLegTarget.ANDROID, perLegVerdict(kept, plan)?.leg)
    }
  }

  @Test fun `the iOS namespace ignores the tag entirely`() {
    // No Android or Desktop task prints `hotswan-ios:`, so that family never had an attribution problem;
    // a stray tag on one of its lines must not be able to change what it reports, in either direction.
    val plan = reloadLegPlan(listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadIosSimulatorArm64Fast"))
    val head = "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)"
    assertEquals(ReloadLegTarget.IOS_FAST, perLegVerdict(head, plan)?.leg)
    assertEquals(ReloadLegTarget.IOS_FAST, perLegVerdict("$head leg=android", plan)?.leg)
    assertEquals(ReloadLegTarget.IOS_FAST, perLegVerdict("$head leg=nonsense", plan)?.leg)
    // Two simulators ⇒ two reporters behind one task; the untagged rule still mutes it.
    val twoSims = reloadLegPlan(listOf(":app:shared:hotswanReloadIosSimulatorArm64Fast"), iosSimulatorCount = 2)
    assertNull(perLegVerdict("$head leg=ios", twoSims))
  }

  @Test fun `an untagged stream is byte-for-byte what it was before the tag existed`() {
    // The compatibility guarantee, stated as a loop over shapes rather than a sentence: every shape
    // `MultiPlatformReloadLegPlanTest` pins, re-checked here to be sure the tag branch is unreachable
    // without a tag. (A `leg=` appearing in a non-marker line is inert because `perLegVerdict` only
    // inspects the two accepted heads.)
    val plans = listOf(
      reloadLegPlan(threeLegTasks),
      reloadLegPlan(listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadIosSimulatorArm64")),
      reloadLegPlan(listOf(":app:hotReloadDebug")),
      reloadLegPlan(listOf(":app:shared:hotswanReloadJvmMain")),
      reloadLegPlan(listOf(":app:androidApp:hotReloadDebug", ":app:shared:hotswanReloadJvmMain")),
    )
    val expected = listOf(null, ReloadLegTarget.ANDROID, ReloadLegTarget.ANDROID, ReloadLegTarget.DESKTOP, null)
    plans.forEachIndexed { i, plan -> assertEquals("plan #$i", expected[i], perLegVerdict(applied, plan)?.leg) }
    assertNull(perLegVerdict("hotReload: delivering — 4 class(es) leg=android", plans[0]))
  }

  @Test fun `the plan's two soundness fields differ only where the tag can be used`() {
    // `isSoleReporterForTarget` is strictly weaker, and its default keeps every existing construction of
    // `ReloadLegSlot` sound: a slot built without it cannot become more nameable than it was.
    val three = reloadLegPlan(threeLegTasks)
    assertEquals(listOf(false, false, true), three.map { it.canReportIndependently })
    assertEquals(listOf(true, true, true), three.map { it.isSoleReporterForTarget })
    assertTrue(three.all { !it.canReportIndependently || it.isSoleReporterForTarget })
    val handBuilt = ReloadLegSlot(ReloadLegTarget.ANDROID, listOf(":a:hotReloadDebug"), canReportIndependently = false)
    assertFalse("the default must inherit the stricter field", handBuilt.isSoleReporterForTarget)
  }

  // ═════════════ the queued-save acknowledgement ═════════════

  @Test fun `the first save of a busy window is acknowledged, and the rest are silent`() {
    val first = deferredSaveNotice(listOf("/p/app/src/main/kotlin/Home.kt"), alreadyDeferred = false)
    assertEquals(
      "queued (Home.kt) — a reload is still running; this edit goes as soon as it finishes. " +
        "Keep editing: further saves join the same queue silently.",
      first,
    )
    assertNull("one line per busy window, not per save", deferredSaveNotice(listOf("/p/Home.kt"), true))
    assertNull(deferredSaveNotice(emptyList(), alreadyDeferred = false))
  }

  @Test fun `a batch is named and capped, deterministically`() {
    val many = (1..7).map { "/p/src/main/kotlin/F$it.kt" }
    assertTrue(deferredSaveNotice(many, false)!!.startsWith("queued (F1.kt, F2.kt, F3.kt, +4 more) — "))
    // Sorted + de-duplicated, so the same batch in a different order reads the same way.
    assertEquals(
      deferredSaveNotice(listOf("/a/B.kt", "/a/A.kt"), false),
      deferredSaveNotice(listOf("/x/A.kt", "/y/B.kt", "/z/B.kt"), false),
    )
  }

  @Test fun `the acknowledgement is a progress note, never a refusal`() {
    // It appears while a reload is mid-flight, next to the ⚡ lines. Its own wording must not read as an
    // outcome under `classifyLogColor`…
    val line = deferredSaveNotice(listOf("/p/Home.kt"), false)!!
    assertEquals(LogColor.NEUTRAL, classifyLogColor(line))
    listOf("failed", "error", "ignored", "skipped", "nothing applied", "not live")
      .forEach { assertFalse("must not contain `$it`", line.lowercase().contains(it)) }
  }

  @Test fun `the colour is STATED, because the line quotes the user's file names`() {
    // The half of the sentence nobody controls. `Error.kt` lowercased ends `error` at a `.` word
    // boundary, so the classifier paints a queued-save note hard red, and `LogColor.ERROR` is the one
    // severity `HotSwanPluginLog` mirrors at `warn`, so it would also write a warning into the support log
    // on every save of that file. The same trap the delivering marker is head-matched to escape.
    val userLine = deferredSaveNotice(listOf("/p/src/main/kotlin/Error.kt"), false)!!
    assertEquals("the hazard is real, not hypothetical", LogColor.ERROR, classifyLogColor(userLine))
    assertEquals(
      "…so the entry must carry its own severity",
      LogColor.NEUTRAL,
      LogEntry(message = userLine, severity = LogColor.NEUTRAL).color,
    )
    assertTrue(
      "the call site must state it — a plain `log(it)` re-opens the hazard above",
      Regex("""notice\?\.let \{ addLogEntry\(LogEntry\(message = it, severity = LogColor\.NEUTRAL\)\) }""")
        .containsMatchIn(normalize(onFilesChangedBody())),
    )
  }

  // ═════════════ the cross-side contract: the producer writes what this consumer reads ═════════════

  @Test fun `the tag spellings match the Gradle emit site, which is the other half of the wire`() {
    // `:plugin` cannot depend on `:interpreter-compiler-gradle`, so the two ends of the tag are
    // independent literals in independently-published artifacts and this file scan is the only
    // mechanical link, the same idiom `IosGradleFailureReasonTest` uses for the `hotswan-ios:` heads.
    //
    // Skips (loudly) rather than fails when the producer has no tag at all: an untagged producer is a
    // valid state of the tree, and one this file already pins the IDE's behaviour for. Once the tag is
    // there, a rename on the far side has to break something.
    val producer = hotReloadTaskSource()
    org.junit.Assume.assumeTrue(
      "the Gradle emit site does not tag `hotReload: applied` yet — the untagged contract is pinned above",
      producer.contains("leg="),
    )
    assertTrue(
      "the ANDROID token must stay the one `hotReloadLegTargetForTag` maps",
      producer.contains("""LEG_ANDROID: String = "android""""),
    )
    assertTrue(
      "the DESKTOP token must stay the one `hotReloadLegTargetForTag` maps",
      producer.contains("""LEG_DESKTOP: String = "desktop""""),
    )
    assertTrue(
      "the tag must be a TRAILING suffix — an infix would break `reloadedCount=(\\d+)` for every " +
        "consumer that predates it, including this one",
      producer.contains("""hotReload: applied — reloadedCount=${'$'}reloadedCount leg=${'$'}leg"""),
    )
    // …and the round trip: the producer's own format string, filled in, is read by the consumer.
    for ((token, expected) in listOf("android" to ReloadLegTarget.ANDROID, "desktop" to ReloadLegTarget.DESKTOP)) {
      val emitted = "hotReload: applied — reloadedCount=148 leg=$token"
      assertEquals(expected, perLegVerdict(emitted, reloadLegPlan(threeLegTasks))?.leg)
      assertEquals("applied 148 class(es)", perLegVerdict(emitted, reloadLegPlan(threeLegTasks))?.summary)
      // The aggregate parse must still read the count off the tagged line, unchanged.
      assertEquals(148, parseReloadOutcome("hotReload: markers=1\n$emitted", exit = 0).reloadedCount)
    }
  }

  private fun hotReloadTaskSource(): String {
    val rel = "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/" +
      "compiler/gradle/HotReloadTask.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError(
      "HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")} — the cross-module " +
        "tag pin cannot run, and an unrunnable pin is a false green.",
    )
  }

  // ═════════════ the wiring (the pure functions above are useless if nothing calls them) ═════════════

  @Test fun `the deferral branch actually emits the notice, from the pre-add queue state`() {
    val body = normalize(onFilesChangedBody())
    assertTrue(
      "the refused-admission branch must build the notice BEFORE `addAll` and log it — reading the " +
        "queue after the add makes `alreadyDeferred` always true, and dropping the `log` makes the whole " +
        "notice unreachable, in both cases with every pure test above still green",
      Regex(
        // The condition is the atomic admission (`enterReloading()` → `admitReload(stateRef)`), not a
        // bare `isArmedForReload(state)` read. That is what makes this branch reachable for a save that
        // lands mid-reload; such a save must queue, not start a rival Gradle build. Pinned in full in
        // `DuplicateReloadAdmissionTest`.
        """!enterReloading\(\)\) \{ """ +
          """val notice = deferredSaveNotice\(changedFiles, !deferredChanges\.isEmpty\(\)\) """ +
          """deferredChanges\.addAll\(changedFiles\) """ +
          """notice\?\.let \{ addLogEntry\(""",
      ).containsMatchIn(body),
    )
  }

  @Test fun `the reader thread still renders the leg verdict through legProgressLine`() {
    // `ReloadLegProgressReader(...) { verdict, pending -> legProgressLine(...)?.let(log) }` is the only
    // thing that puts a ⚡ on screen; dropping the render (or logging the raw verdict) removes the per-leg report.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the sink must render through legProgressLine and log the result",
      src.contains("val legProgress = ReloadLegProgressReader(legPlan) { verdict, stillPending -> " +
        "legProgressLine(verdict, stillPending)?.let(log) }"),
    )
    assertTrue(
      "the plan must be built from THIS invocation's task list and simulator count",
      src.contains("val legPlan = reloadLegPlan(tasks, iosSimulatorCountFromGradleArgs(extraArgs))"),
    )
    assertTrue("…and fed every line", src.contains("legProgress = legProgress,"))
  }

  // ─── source-scan plumbing, same idiom as `ReloadVerdictWiringTest` / `DurableLogContractTest` ───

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

  /**
   * A KDoc quoting the defect form must neither satisfy nor trip a scan.
   *
   * Line-wise rather than a block-comment regex: such a regex runs over the raw byte stream, so any
   * slash-star opens it, and a glob in a `//` comment is enough to swallow hundreds of lines. See the
   * same helper in `IdleAndPerSaveCostTest`.
   */
  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  /** Collapse formatting so a scan pins the call, not the line breaks ktlint happens to choose. */
  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private fun onFilesChangedBody(): String {
    val src = pluginSource("HotSwanService.kt")
    val from = src.indexOf("private fun onFilesChanged(")
    assertTrue("onFilesChanged must still exist", from > 0)
    val to = src.indexOf("private fun onResourcesChanged(", from)
    assertTrue("onResourcesChanged must still follow it", to > from)
    return src.substring(from, to)
  }
}
