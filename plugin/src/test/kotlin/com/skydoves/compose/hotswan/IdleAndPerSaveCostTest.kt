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

import com.skydoves.compose.hotswan.watcher.DEFAULT_DEBOUNCE_DELAY_MS
import com.skydoves.compose.hotswan.watcher.MAX_DEBOUNCE_DELAY_MS
import com.skydoves.compose.hotswan.watcher.effectiveDebounceDelayMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * **What HotSwan costs when the user is doing nothing, and per save.**
 *
 * Each claim below is a number produced by running the policy, not an adjective:
 *
 *  - **Memo windows.** An `adb devices` memo whose window is shorter than the connection poll misses
 *    every tick and saves nothing on its highest-frequency caller, and a second call site inside the
 *    same tick must not bypass it.
 *  - **Project-tree scans.** `findApplicationModuleDir` walks every module directory and asks
 *    `isApplicationModuleDir` about each, which falls through to a whole-of-`build-logic`
 *    `walkTopDown()` + `readText()` for every module that does not apply AGP directly. The routing path
 *    runs it several times per save, so both scans sit behind memos.
 *  - **Debounce.** `HotSwanSettings.debounceDelayMs` is persisted and defaulted, and must actually be read.
 *  - **Adapter chatter.** The compiler plugin's per-declaration adapter log must not reach the tool window
 *    through the echo rule's catch-all `contains("HotSwan")`: on invocations that recompile it is most of
 *    the Gradle output.
 *
 * No IDE, device, simulator, `adb` or Gradle process runs here. The fork counts are the counts of the
 * calls that spawn them, measured by driving the same policy the production code runs.
 */
class IdleAndPerSaveCostTest {

  @Before fun isolate() {
    // These memos are process-global by design (one project root, one answer). Other tests in this JVM
    // legitimately populate them, so a measurement has to start from a known state.
    appModuleDirMemo.clear()
    conventionAgpIdsMemo.clear()
  }

  // ═════════════ the memo window against the poll ═════════════

  @Test fun `raising the window above the poll halves the idle adb-devices forks`() {
    // The policy, run tick by tick over a minute of idle watching. Not `60_000 / ttl`: a hit does not
    // re-stamp the entry (a memo that re-armed on every read would never expire under a continuous
    // poll), so the steady state is hit/miss/hit/miss and the answer is exactly half the ticks.
    val ticksPerMinute = (60_000L / HotSwanService.CONNECTION_POLL_INTERVAL_MS).toInt()
    assertEquals(24, ticksPerMinute)
    assertEquals("1500ms missed EVERY tick", 24, connectedAndroidMemoMissesPerMinute(1_500L))
    assertEquals("3000ms misses every other tick", 12, connectedAndroidMemoMissesPerMinute(3_000L))
    assertEquals(12, connectedAndroidMemoMissesPerMinute(CONNECTED_ANDROID_MEMO_TTL_MS))

    // The composite, which is the number that matters: one tick of `isAppRunningOnDevice` asks for the
    // device list twice, once via `liveSelectedSerials` and once via `runningAndroidSerialOrNull`. A
    // 1500 ms window missed every tick, and a raw second call forked unconditionally. Both now share one
    // window, and the second ask lands microseconds after the first, so it is always a hit.
    val before = connectedAndroidMemoMissesPerMinute(1_500L) + ticksPerMinute
    val after = connectedAndroidMemoMissesPerMinute(CONNECTED_ANDROID_MEMO_TTL_MS)
    assertEquals("`adb devices` forks per idle minute, before", 48, before)
    assertEquals("…and after", 12, after)
  }

  @Test fun `a window at or below the poll period is worthless, and the constant is above it`() {
    // The relationship is the fix. Pinned as an inequality rather than as the literal 3000, so a future
    // change to either number cannot silently re-create the defect.
    assertTrue(
      "a memo whose TTL does not exceed the poll period can never hit on the poll",
      CONNECTED_ANDROID_MEMO_TTL_MS > HotSwanService.CONNECTION_POLL_INTERVAL_MS,
    )
    // …and the proof that the inequality is what matters: at the boundary the memo is useless again.
    assertEquals(24, connectedAndroidMemoMissesPerMinute(HotSwanService.CONNECTION_POLL_INTERVAL_MS - 1))
    assertEquals(24, connectedAndroidMemoMissesPerMinute(0L))
    // The iOS twin answers the same kind of question about the same poll and already cleared the bar.
    assertTrue(BOOTED_IOS_MEMO_TTL_MS > HotSwanService.CONNECTION_POLL_INTERVAL_MS)
  }

  @Test fun `memoIsFresh is the shared rule, and it rejects a stamp from the future`() {
    assertTrue(memoIsFresh(stampMs = 1_000L, nowMs = 1_000L, ttlMs = 3_000L))
    assertTrue(memoIsFresh(1_000L, 4_000L, 3_000L))
    assertFalse(memoIsFresh(1_000L, 4_001L, 3_000L))
    // A wall-clock adjustment can move `now` backwards. Without the lower bound the entry would be
    // pinned for as long as the skew lasts.
    assertFalse("a future stamp is not fresh, it is broken", memoIsFresh(9_000L, 1_000L, 3_000L))
  }

  // ═════════════ the wiring, which is where every one of these actually bites ═════════════

  @Test fun `the connection poll's second adb call goes through the cache, not around it`() {
    // `isAppRunningOnDevice` asks `liveSelectedSerials` (memoised) and then, microseconds later, for the
    // device list again; a raw `listAdbDeviceSerials(adb)` there is two `adb devices` spawns per tick for
    // one answer. Restoring the raw call leaves every pure test above green.
    val body = memberBody("HotReloadService.kt", "private fun runningAndroidSerialOrNull(")
    assertTrue(
      "the device list must come from the memo",
      body.contains("val online = connectedAndroidSerialsCached()"),
    )
    assertFalse(
      "a raw `listAdbDeviceSerials` here bypasses the memo the caller just filled",
      body.contains("listAdbDeviceSerials("),
    )
  }

  @Test fun `the memo reads the named TTL, and the poll reads the named period`() {
    val cached = memberBody("HotReloadService.kt", "private fun connectedAndroidSerialsCached(")
    assertTrue(
      "hard-coding the window here is how it drifted below the poll in the first place",
      cached.contains("memoIsFresh(t, now, CONNECTED_ANDROID_MEMO_TTL_MS)"),
    )
    val poll = memberBody("HotSwanService.kt", "private fun startConnectionPolling(")
    assertTrue(
      "an inline `delay(2500)` puts the period back out of reach of the inequality pinned above",
      poll.contains("delay(CONNECTION_POLL_INTERVAL_MS)"),
    )
    assertFalse(poll.contains("delay(2500)"))
  }

  // ═══ the other bypassers, and the two that are supposed to stay bypassers ═══

  /**
   * The members that may fork `adb devices` directly.
   *
   * A single save asks the same question at several places: the leg plan (memoised), then
   * [HotReloadService.adbForward] and both `ANDROID_SERIAL` derivations inside one
   * `invokeGradleHotReload`. Those three are pre-Gradle and land microseconds after the memo the plan
   * was built from, so a fresh list there cannot be truer than the plan; it can only contradict it.
   * `performAppRestart` / `detectForegroundPackage` are the deliberate opposite: they run after the
   * build, where a hit is nearly impossible (so routing saves nothing) and a hit would be a pre-build
   * snapshot spent on a force-stop or on a decision-changing single-device fan-out.
   */
  private val allowedRawAdbDevicesCallers = setOf(
    // the primitive's own declaration
    "listAdbDeviceSerials",
    // the memo: the one site that is supposed to fork
    "connectedAndroidSerialsCached",
    // the two post-Gradle exceptions, argued at their call sites
    "performAppRestart",
    "detectForegroundPackage",
  )

  @Test fun `only the memo and the two post-Gradle asks may fork adb devices`() {
    val owners = callSiteOwners("HotReloadService.kt", "listAdbDeviceSerials(")
    // (1) The budget, counted per occurrence: the one assertion here that does not depend on resolving
    // which member a call sits in. Asserting only the set of owning member names would miss a new fork
    // whose declaration the boundary regex does not recognise (absorbed into the preceding member,
    // inheriting its allowed name) and a second fork inside an already-allowed member. A count of
    // occurrences moves for a raw call added anywhere, in any declaration shape.
    assertEquals(
      "a raw `adb devices` fork was added or removed. Expected exactly four: the primitive's own " +
        "declaration, the memo that is supposed to fork, and the two POST-Gradle asks. Found: $owners",
      4,
      owners.size,
    )
    // (2) …and each occurrence must sit in an approved member. Named per occurrence, so the message
    // blames the member that actually holds the call.
    assertEquals(
      "a raw fork appeared in a member that may not have one — pre-Gradle asks go through " +
        "connectedAndroidSerialsCached; only performAppRestart/detectForegroundPackage may bypass it, " +
        "and only because they run after the build. See listAdbDeviceSerials' KDoc.",
      emptyList<String>(),
      owners.filterNot { it in allowedRawAdbDevicesCallers },
    )
    // (3) …and none of the four may quietly disappear (that would mean an exception got swept away).
    assertEquals(allowedRawAdbDevicesCallers, owners.toSet())
  }

  @Test fun `the three pre-Gradle asks read the memo instead of forking`() {
    // Each of these is independently revertible to `listAdbDeviceSerials(adb)` with every pure test in
    // this class still green.
    //
    // `primaryAndroidSerial` is not on this list by name: it is a one-line delegate onto
    // `androidReloadTargetSerials`, where the memo read lives, so that the Android reach notice
    // (`singleAndroidTargetNotice`) and the `ANDROID_SERIAL` exported onto Gradle are one derivation and
    // can never name different devices. The pin follows the read rather than the name, and the delegate
    // itself is pinned exactly below, so the hop cannot be re-expanded into an ask of its own.
    for (member in listOf(
      "private fun adbForward(",
      "internal fun androidReloadTargetSerials(",
      "private fun invokeGradleHotReload(",
    )) {
      val body = memberBody("HotReloadService.kt", member)
      assertTrue(
        "$member must ask the memo",
        body.contains("connectedAndroidSerialsCached()"),
      )
      assertFalse(
        "$member is pre-Gradle: a raw fork here only lets it disagree with the plan it serves",
        body.contains("listAdbDeviceSerials("),
      )
    }
    assertEquals(
      "primaryAndroidSerial must stay a PURE delegate — re-expanding it into an ask of its own is " +
        "exactly how the reach notice and the push would come to name different devices",
      normalize("private fun primaryAndroidSerial(): String? = androidReloadTargetSerials().firstOrNull()"),
      memberBody("HotReloadService.kt", "private fun primaryAndroidSerial(").trim(),
    )
    // …and `androidReloadTargetSerials` carries no `resolveAdbPath()` guard: the memo answers
    // `emptyList` when adb is unresolvable, which is what the guard would produce. Keeping the guard
    // would be a second un-memoised probe (it stats the SDK roots and can shell out to `which adb`).
    assertFalse(
      "the redundant adb probe must stay gone",
      memberBody("HotReloadService.kt", "internal fun androidReloadTargetSerials(").contains("resolveAdbPath()"),
    )
  }

  @Test fun `the two post-Gradle asks are still raw, on purpose`() {
    // The inverse pin. Routing the remaining call sites through the memo is the plausible next change,
    // and it would be wrong for exactly these two; this is the argument made executable.
    for (member in listOf(
      "private fun performAppRestart(",
      "private fun detectForegroundPackage(",
    )) {
      val body = memberBody("HotReloadService.kt", member)
      assertTrue(
        "$member runs AFTER Gradle — a ≤3s memo there is a pre-build snapshot, not a cache hit, and it " +
          "is spent on a force-stop / an ambiguity fan-out. It must observe the device directly.",
        body.contains("listAdbDeviceSerials("),
      )
      assertFalse("$member must not be routed through the memo", body.contains("connectedAndroidSerialsCached()"))
    }
  }

  // ═════════════ the project-tree scans ═════════════

  @Test fun `ProjectScanMemo computes once per key per window, and re-computes after it`() {
    val memo = ProjectScanMemo<String>(ttlMs = 10_000L)
    val a = File("/tmp/hotswan-memo-a")
    val b = File("/tmp/hotswan-memo-b")
    var runs = 0
    fun ask(key: File, now: Long) = memo.get(key, now) { runs++; "scan-$runs" }

    assertEquals("scan-1", ask(a, 0L))
    repeat(20) { assertEquals("scan-1", ask(a, 500L * it)) }
    assertEquals("20 further asks inside the window cost nothing", 1, runs)
    assertEquals(1, memo.computations)

    // A different project root is a different answer, never a shared one.
    assertEquals("scan-2", ask(b, 0L))
    assertEquals("scan-1", ask(a, 9_999L))

    // …and it is a TTL, not a session cache: a build-script edit heals.
    assertEquals("scan-3", ask(a, 10_001L))
    assertEquals(3, memo.computations)
    memo.clear()
    assertEquals(0, memo.computations)
  }

  @Test fun `ProjectScanMemo returns the SAME instance on a hit, and is bounded`() {
    val memo = ProjectScanMemo<List<String>>(ttlMs = 10_000L)
    val key = File("/tmp/hotswan-memo-identity")
    val first = memo.get(key, 0L) { listOf("x") }
    assertSame("a hit must not rebuild the answer", first, memo.get(key, 1L) { listOf("x") })
    // 40 distinct roots cannot grow the map without limit; the cap costs a recompute, never a wrong
    // answer, and the realistic population is one.
    repeat(40) { i -> memo.get(File("/tmp/hotswan-memo-bulk-$i"), 2L) { listOf("$i") } }
    assertEquals(listOf("y"), memo.get(File("/tmp/hotswan-memo-bulk-0"), 3L) { listOf("y") })
  }

  @Test fun `both scans are behind their memos, and the KDoc claims no phantom cache`() {
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "findApplicationModuleDir must delegate to the memo, not walk directly",
      src.contains("private fun findApplicationModuleDir(baseDir: File): File? = appModuleDirMemo.get(baseDir)"),
    )
    assertTrue(
      "conventionPluginsApplyingAndroidApplication must delegate to the memo",
      src.contains(
        "private fun conventionPluginsApplyingAndroidApplication(baseDir: File): Set<String> = " +
          "conventionAgpIdsMemo.get(baseDir) { scanConventionPluginsApplyingAndroidApplication(baseDir) }",
      ),
    )
    // The KDoc of `anyAppModuleAppliesPlugin` must not claim a cache that does not exist; "cached per
    // call" is not a property.
    val raw = rawPluginSource("HotReloadService.kt")
    assertFalse("the phantom-cache claim must be gone", raw.contains("Cached per call"))
  }

  @Test fun `the scan TTL is short enough to heal a build-script edit while the user watches`() {
    assertTrue(PROJECT_SCAN_MEMO_TTL_MS in 1_000L..30_000L)
    // A burst of saves is what it must absorb; a routing answer is more visible when wrong than a
    // mis-picked pre-warm, so it is deliberately far shorter than the iOS entry-module scan's minute.
    assertTrue(PROJECT_SCAN_MEMO_TTL_MS > HotSwanService.CONNECTION_POLL_INTERVAL_MS)
  }

  // ═════════════ the debounce setting ═════════════

  @Test fun `the four schedulers read the setting, not a private constant`() {
    val src = pluginSource("watcher/FileChangeWatcher.kt")
    assertEquals(
      "every debounce scheduler must call the setting-backed accessor",
      4,
      Regex("""^\s*debounceDelayMs\(\),$""", RegexOption.MULTILINE).findAll(src).count(),
    )
    assertFalse(
      "the hard-coded field is what made the persisted setting dead",
      Regex("""val debounceDelayMs = \d+L""").containsMatchIn(src),
    )
    assertTrue(
      "…and the accessor must actually read HotSwanSettings",
      normalize(src).contains("HotSwanSettings.getInstance(project).debounceDelayMs"),
    )
  }

  @Test fun `the configured window is honoured, and a value no timer can take cannot kill the watcher`() {
    assertEquals(300L, effectiveDebounceDelayMs(DEFAULT_DEBOUNCE_DELAY_MS))
    assertEquals("the value HotSwanSettingsTest round-trips", 500L, effectiveDebounceDelayMs(500L))
    assertEquals("no debounce is a legitimate ask", 0L, effectiveDebounceDelayMs(0L))
    // `Timer.schedule(task, negativeDelay)` throws, and a throw inside the VFS listener stops hot
    // reload with no diagnostic at all.
    assertEquals(DEFAULT_DEBOUNCE_DELAY_MS, effectiveDebounceDelayMs(-1L))
    assertEquals(DEFAULT_DEBOUNCE_DELAY_MS, effectiveDebounceDelayMs(Long.MIN_VALUE))
    assertEquals(MAX_DEBOUNCE_DELAY_MS, effectiveDebounceDelayMs(Long.MAX_VALUE))
    assertEquals(MAX_DEBOUNCE_DELAY_MS, effectiveDebounceDelayMs(MAX_DEBOUNCE_DELAY_MS + 1))
  }

  // ═════════════ the adapter chatter ═════════════

  private val chatter = listOf(
    "[HotSwan v2] generated reloadable adapter for `com.example.app.screens.ScheduleScreen` (funKey=7f2a)",
    "[HotSwan v2] generated VALUE-prologue adapter for `demo.Chip` (funKey=11)",
  )

  /** Everything the compiler plugin and the reload task say that the user still needs. */
  private val keep = listOf(
    "[HotSwan v2] reloadable adapters: 213/256 candidate @Composable(s) instrumented",
    "[HotSwan v2] value-adapter group balance check failed for `demo.Broken`: closed 2 exit(s)",
    "[HotSwan v2] 3 suspend lambda(s) found",
    "hotReload: applied — reloadedCount=148",
    "hotswan-ios: reloaded b instantly (3 update(s), no rebuild needed)",
  )

  /**
   * The subset of [keep] that [selectGradleLinesForToolWindow] itself can carry. Its marker filter is
   * `startsWith("hotReload") || contains("HotSwan")` (deliberately not extended here), so the
   * `hotswan-ios:` family only ever reaches the user through the live echo.
   */
  private val keepInDrainedPass = keep.filter { it.startsWith("hotReload") || it.contains("HotSwan") }

  @Test fun `the per-declaration adapter trace is dropped and every other HotSwan line survives`() {
    chatter.forEach { assertTrue("must be recognised: $it", isCompilerAdapterChatter(it)) }
    chatter.forEach { assertFalse("must not reach the tool window: $it", shouldEchoGradleLine(it)) }
    keep.forEach { assertFalse("must NOT be treated as chatter: $it", isCompilerAdapterChatter(it)) }
    keep.forEach { assertTrue("must still echo: $it", shouldEchoGradleLine(it)) }
    // Anchored on the emitter's prefix and the backtick that opens the FQN, so it cannot reach past the
    // two `info(…)` sites in `ReloadableAdapterInjector`.
    assertFalse(isCompilerAdapterChatter("generated reloadable adapter for `x.Y`"))
    assertFalse(isCompilerAdapterChatter("[HotSwan v2] generated adapters for 12 composables"))
  }

  @Test fun `dropping it from the live echo ALONE would move the chatter, not remove it`() {
    // The trap: the post-drain pass keeps whatever the echo rule refuses (that is what its `liveEchoed`
    // subtraction means), so a line silenced live reappears in one block after the build exits. Both
    // surfaces are checked here; deleting either `filterNot` fails this and nothing else.
    val output = (chatter + keep).joinToString("\n")
    for (liveEchoed in listOf(true, false)) {
      val lines = selectGradleLinesForToolWindow(output, buildFailed = false, liveEchoed = liveEchoed)
      chatter.forEach { assertFalse("liveEchoed=$liveEchoed leaked: $it", lines.contains(it)) }
    }
    // …and with the live echo off the useful lines are still all there.
    val cold = selectGradleLinesForToolWindow(output, buildFailed = false, liveEchoed = false)
    keepInDrainedPass.forEach { assertTrue("liveEchoed=false must keep: $it", cold.contains(it)) }
    assertEquals(keepInDrainedPass.size, cold.size)
    assertEquals(4, cold.size)
  }

  @Test fun `bulk chatter is removed wholesale, and only the chatter is`() {
    // A constructed fixture asserting the filter's arithmetic at scale, not a measurement: the two counts
    // below are chosen, not observed. The property it pins is that the filter scales linearly and takes
    // nothing else with it, whichever echo surface is active.
    val output = (
      (1..96).map { "[HotSwan v2] generated reloadable adapter for `demo.Screen$it` (funKey=$it)" } +
        (1..74).map { "hotReload: delivering — chunk $it" }
      ).joinToString("\n")
    val before = output.lineSequence().count { it.startsWith("hotReload") || it.contains("HotSwan") }
    val after = selectGradleLinesForToolWindow(output, buildFailed = false, liveEchoed = false).size
    assertEquals(170, before)
    assertEquals(74, after)
    assertTrue("every survivor must be a real marker", (1..74).all { "hotReload: delivering — chunk $it" in
      selectGradleLinesForToolWindow(output, buildFailed = false, liveEchoed = false) })
  }

  @Test fun `a failing build's compile diagnostics still come through verbatim`() {
    // The one thing the filter must never touch: the user's own `e:` lines are appended by
    // `selectGradleLinesForToolWindow` and never routed through the echo rule at all.
    val output = chatter.joinToString("\n") +
      "\ne: file:///p/app/src/main/kotlin/Foo.kt:12:34 unresolved reference: teamName\n"
    val lines = selectGradleLinesForToolWindow(output, buildFailed = true, basePath = "/p")
    assertTrue(lines.any { it.contains("unresolved reference: teamName") })
    chatter.forEach { assertFalse(lines.contains(it)) }
  }

  // ─── source-scan plumbing, same idiom as `ReloadVerdictWiringTest` / `DurableLogContractTest` ───

  private fun rawPluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it.readText() }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /**
   * A KDoc quoting the defect form must neither satisfy nor trip a scan, so comments are stripped
   * before every scan below.
   *
   * **Line-wise, not a block-comment regex.** Such a regex runs over the raw byte stream, before any
   * `//` handling, so its opener is any slash-star anywhere in the file: inside a line comment, inside a
   * string, inside a glob. A glob in a `//` comment (for example in `FileChangeWatcher.kt` or
   * `HotSwanService.kt`) opens it, and the lazy match swallows well over a hundred lines of code,
   * including debounce call sites this file pins. Whether such a scan then reads green or red depends on
   * whether the assertion is positive or negative, which is not a property to leave to luck.
   *
   * Every comment in this codebase is either a `//` line or a block whose continuation lines start with
   * `*`, so dropping those lines is exact here and cannot consume code.
   */
  private fun pluginSource(relative: String): String =
    rawPluginSource(relative).lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  /** Collapse formatting so a scan pins the call, not the line breaks ktlint happens to choose. */
  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  /** Where one member ends: the next declaration at class-member indent. Shared by the two scans below. */
  private val memberBoundary = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")

  /** The body of one member, from its signature to the start of the next top-level-ish declaration. */
  private fun memberBody(file: String, signature: String): String {
    val src = pluginSource(file)
    val from = src.indexOf(signature)
    assertNotEquals("$signature must still exist in $file", -1, from)
    val to = memberBoundary.find(src, from + signature.length)?.range?.first ?: src.length
    return normalize(src.substring(from, to))
  }

  /**
   * A Kotlin declaration head at class-member indent: any run of modifiers, then a declaration keyword.
   *
   * **Deliberately not [memberBoundary].** That one lists a handful of *leading tokens*
   * (`private|internal|public|fun|val|var|@|companion`), so a member declared `suspend fun …`,
   * `override fun …`, `protected val …` or `object …` (anything whose first word is off that short list)
   * is not a boundary at all. Its calls would be absorbed into the preceding member and attributed to it,
   * so a brand-new `adb devices` fork written after an approved member would inherit an approved name and
   * the scan would report nothing.
   *
   * [memberBoundary] is left as it is on purpose. It decides where a slice *ends*, and there recognising
   * too few boundaries makes a slice too big, which can only make a negative assertion stricter (a false
   * red, never a false green). Here the direction of the error is reversed, so the regex has to be too.
   */
  private val declarationHead = Regex(
    """\n {2}(?:@|(?:(?:private|internal|public|protected|open|final|abstract|sealed|override|suspend|""" +
      """inline|operator|infix|tailrec|external|expect|actual|lateinit|const|data|inner|annotation|""" +
      """enum|value|companion|noinline|crossinline)\s+)*(?:fun|val|var|object|class|interface|""" +
      """constructor)\s)""",
  )

  /**
   * The owning declaration of every occurrence of [needle] in [file]: one entry per call, not per
   * member, so a second call inside an already-approved member is still counted and still visible.
   */
  private fun callSiteOwners(file: String, needle: String): List<String> {
    val src = pluginSource(file)
    val heads = declarationHead.findAll(src).map { it.range.first }.toList()
    return Regex(Regex.escape(needle)).findAll(src).map { hit ->
      val base = heads.lastOrNull { it < hit.range.first } ?: 0
      val eol = src.indexOf('\n', base + 1).takeIf { it > 0 } ?: src.length
      val head = src.substring(base + 1, eol)
      Regex("""(?:fun|val|var|object|class)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        .find(head)?.groupValues?.get(1) ?: head.trim()
    }.toList()
  }
}
