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

/**
 * **The standing pin on a deleted popup, and on the log line that replaced it.**
 *
 * A routine, recoverable failure (for example `hotReload: connected to 127.0.0.1:8641 but the app closed
 * the connection without replying`) rendered as a red banner reads as *something is badly wrong*. So the
 * tool window's status label never says `ERROR`, and a reload failure does not balloon at all.
 *
 * Two things must hold, and a test of an *absence* is worthless unless it bites when the absence ends, so
 * both are asserted against the real sources, and the detectors that do the asserting are themselves
 * mutation-tested below against synthetic sources of the exact shape they must catch.
 *
 *  1. **Nothing pops on a reload failure.** Neither a balloon in `HotSwanToolWindow.onLogEntry` for every
 *     `LogEntry.isError` nor a terminal-failure notifier in `HotSwanService` may exist.
 *  2. **…because the failure is still said, in red.** That is the whole basis for silencing them, and it
 *     is structural rather than a hope: a tool-window balloon is a listener callback on an entry that has
 *     already been logged (every `isError` in the product is a named argument of a `LogEntry(...)`
 *     construction, pinned below), and `isError` ⇒ [LogColor.ERROR] ⇒ a red row.
 *
 * The counter-case is pinned too. [HotReloadAction] keeps its balloons, and this file fails if they are
 * "cleaned up" for consistency: that path answers a keypress, reports through the progress indicator
 * rather than the log, and already balloons on success, so removing only the failure balloon would make
 * silence mean success. See its KDoc.
 */
class ReloadFailureBalloonContractTest {

  // ═════════════ 1. the absence ═════════════

  @Test fun `the tool window's log listener raises NO notification of any kind`() {
    val body = methodBody(source("HotSwanToolWindow.kt"), "override fun onLogEntry(")
    // Anti-vacuity: if the extractor ever stops finding the real body, this fails instead of the pin
    // silently passing on an empty string.
    assertTrue("the extractor must have found the real body: $body", body.contains("logListModel.addElement"))
    for (forbidden in NOTIFICATION_SHAPES) {
      assertFalse(
        "`onLogEntry` must never raise a balloon — it is a LOG listener, and the entry it is handed " +
          "has already been logged. Found `$forbidden` in:\n$body",
        body.contains(forbidden),
      )
    }
  }

  @Test fun `the tool window never reads isError — the balloon flag is not its business`() {
    val src = stripComments(source("HotSwanToolWindow.kt"))
    assertFalse(
      "reading `isError` here can only mean one thing coming back. Severity reaches the renderer " +
        "through `LogEntry.color`, which is the flag-agnostic accessor.",
      src.contains("isError"),
    )
  }

  @Test fun `the reload path raises no red balloon — HotSwanService may not call HotSwanNotifier error`() {
    val src = stripComments(source("HotSwanService.kt"))
    assertFalse(
      "a reload failure is a red LOG LINE, not a popup. If a new failure class needs to interrupt, " +
        "justify it the way `restartRequiredNotice` does — it is a state change, not a failure report.",
      src.contains("HotSwanNotifier.error("),
    )
    // …and the direct-to-platform escape hatch is not an escape hatch either.
    assertFalse(
      "NotificationType.ERROR must not reappear in the service by the back door",
      src.contains("NotificationType.ERROR"),
    )
  }

  @Test fun `no file but HotReloadAction may call HotSwanNotifier error`() {
    // Scoped to the notifier deliberately. Three files still raise `NotificationType.ERROR` straight at
    // the platform (the log exporter, the snapshot exporter and `PreviewLauncher`), and none of them
    // reports a hot reload; widening this to every red balloon in the plugin would fail on those and
    // say nothing about the rule that matters.
    val callers = productionSources()
      .filterValues { stripComments(it).contains("HotSwanNotifier.error(") }
      .keys.map { File(it).name }.sorted()
    assertEquals(
      "a new red balloon is a decision, not a formality: every reload failure is already a red line " +
        "in the log, and only `HotReloadAction` reports somewhere the log cannot reach.",
      listOf("HotReloadAction.kt"),
      callers,
    )
  }

  // ═════════════ 2. the substitute: the failure is still said, in red ═════════════

  @Test fun `EVERY isError in the product is a LogEntry — so nothing the balloon fired on can go quiet`() {
    // A tool-window balloon would fire on `entry.isError` and nothing else, and the only caller of
    // `onLogEntry` is `HotSwanService.addLogEntry`, which mirrors to `idea.log` and the agent bridge
    // before it notifies listeners. So if every assignment of the flag is a named argument of a
    // `LogEntry(...)` construction, every path such a balloon fires on already produces a log line: the
    // balloon is strictly downstream of the log, never an alternative to it. That is the whole safety
    // argument, mechanised. (`HttpBridgeServer` also builds `isError` entries, into its own ring buffer;
    // those never reach a listener.)
    val offenders = mutableListOf<String>()
    var found = 0
    for ((path, src) in productionSources()) {
      for (m in ISERROR_ARG.findAll(stripComments(src))) {
        found++
        val window = stripComments(src).substring(maxOf(0, m.range.first - 300), m.range.first)
        if (!window.contains("LogEntry(")) offenders += "${File(path).name}: …${m.value.trim()}"
      }
    }
    assertTrue("the scan must actually find the flag — it is set in ~10 places", found >= 8)
    assertEquals("an `isError` that is not a log entry would be a failure with no red line", emptyList<String>(), offenders)
  }

  @Test fun `isError still paints the row RED — the substitute is only real while this holds`() {
    assertEquals(LogColor.ERROR, LogEntry(message = "adb devices failed: no devices", isError = true).color)
    assertEquals(
      "the reported example must be a red line, since it is not a red banner",
      LogColor.ERROR,
      LogEntry(
        message = "hotReload: connected to 127.0.0.1:8641 but the app closed the connection without replying",
        isError = true,
      ).color,
    )
  }

  // ═════════════ 3. the counter-case: the manual action must not be silenced ═════════════

  @Test fun `a path that balloons on SUCCESS must balloon on FAILURE — silence may not mean success`() {
    val src = stripComments(source("HotReloadAction.kt"))
    assertTrue("precondition: this action announces its successes", src.contains("HotSwanNotifier.info("))
    // Per-branch, not per-file. This action has two red balloons, so a bare
    // `src.contains("HotSwanNotifier.error(")` would stay satisfied by the other one after the
    // reload-failure balloon was deleted, precisely the deletion a "make it consistent" cleanup performs.
    // Each branch is pinned where it lives.
    val outcomeElse = src.substringAfter("else ->", "")
    assertTrue("precondition: the outcome dispatch must still have an `else` arm", outcomeElse.isNotEmpty())
    assertTrue(
      "Ctrl+Shift+F11 reports through `indicator.text2`, which the progress bar erases — this path " +
        "never reaches the log the user reads, so removing the FAILURE balloon makes it fail in " +
        "silence while still congratulating itself on success:\n${outcomeElse.take(200)}",
      outcomeElse.take(200).contains("HotSwanNotifier.error("),
    )
    // Split on the call, not the token: `ProgressManager` also appears in the import list at the top of
    // the file, and splitting there would leave a prefix of nothing but imports.
    val preFlight = src.substringBefore("ProgressManager.getInstance()")
    assertTrue("precondition: the split must land on the call, not the import", preFlight.contains("fun actionPerformed"))
    // The refusal is one helper since the Gradle discovery fallback (#37) reaches it from a background
    // task too; the pre-flight must call it, and it must balloon.
    val refusal = src.substringAfter("private fun notifyNoModule(", "").substringBefore("private fun ")
    assertTrue(
      "…and the pre-flight refusal (no hot-reload-enabled module for this file) must also speak: it " +
        "aborts before any reload runs, so nothing else in the product will ever mention it.",
      preFlight.contains("notifyNoModule(project)") && refusal.contains("HotSwanNotifier.error("),
    )
    // …and every one of them stays suppressible, by the IDE's own *Notifications* settings (the platform
    // enforces them inside `Notification.notify`, so they govern a direct `NotificationGroupManager` call
    // too). This assertion is kept anyway: routing every balloon through the one funnel keeps the group id
    // in a single place and the null-guard universal.
    assertFalse(
      "the surviving balloons must stay on the one funnel, `HotSwanNotifier`",
      src.contains("NotificationGroupManager"),
    )
  }

  @Test fun `the manual path's log sink really is the progress bar — the reason above, verified`() {
    // Pinned because the justification for keeping these balloons rests on it. `HotReloadService.run`
    // takes an `onLog` callback; auto-on-save passes `{ log(it) }` (→ `addLogEntry` → panel, idea.log,
    // agent bridge), this action passes the indicator. If that ever changes, reason 1 in
    // `HotReloadAction`'s KDoc expires and the balloons should be revisited.
    val src = stripComments(source("HotReloadAction.kt"))
    assertTrue(
      "the action must still route reload output to the indicator (or this test's premise is stale)",
      src.contains("indicator.text2 = it"),
    )
    assertFalse("…and must still NOT be wired into the tool-window log", src.contains("addLogEntry("))
  }

  // ═════════════ the detectors are not vacuous ═════════════

  @Test fun `re-adding the balloon in ANY of its shapes is caught`() {
    // The deleted shape, plus the shapes a "restore" would plausibly take: the raw platform call, the
    // notifier, and a helper. Each must be seen by the same scan the real file goes through.
    val restored = listOf(
      """
      override fun onLogEntry(entry: LogEntry) {
        logListModel.addElement(entry)
        if (entry.isError) {
          NotificationGroupManager.getInstance()
            .getNotificationGroup("Compose HotSwan")
            .createNotification(entry.message, NotificationType.ERROR)
            .notify(project)
        }
      }
      override fun onWarmUpChanged(warming: Boolean) { }
      """.trimIndent(),
      """
      override fun onLogEntry(entry: LogEntry) {
        logListModel.addElement(entry)
        if (entry.isError) HotSwanNotifier.error(project, entry.message)
      }
      override fun onWarmUpChanged(warming: Boolean) { }
      """.trimIndent(),
      """
      override fun onLogEntry(entry: LogEntry) {
        logListModel.addElement(entry)
        if (entry.color == LogColor.ERROR) {
          group.createNotification(entry.message, NotificationType.ERROR).notify(project)
        }
      }
      override fun onWarmUpChanged(warming: Boolean) { }
      """.trimIndent(),
    )
    for (src in restored) {
      val body = methodBody(src, "override fun onLogEntry(")
      assertTrue("the extractor must find this body too", body.contains("logListModel.addElement"))
      assertTrue(
        "a restored balloon must be caught, whatever shape it takes:\n$body",
        NOTIFICATION_SHAPES.any { body.contains(it) },
      )
    }
  }

  @Test fun `the body extractor stops at the method, not at the file`() {
    // If it ran to EOF it would pass today (nothing later in the file balloons on a log entry) and
    // fail spuriously the day an unrelated notification is added below: an unreliable pin is worse
    // than none. Braces are matched, so a sibling method's balloon is not attributed here.
    val src = """
      override fun onLogEntry(entry: LogEntry) {
        if (true) { logListModel.addElement(entry) }
      }

      private fun exportLogs() {
        group.createNotification("Logs exported", NotificationType.INFORMATION).notify(project)
      }
    """.trimIndent()
    val body = methodBody(src, "override fun onLogEntry(")
    assertTrue(body.contains("logListModel.addElement"))
    assertFalse("a sibling method's notification must not be attributed to onLogEntry: $body", body.contains("createNotification"))
  }

  @Test fun `an isError that is NOT a log entry is caught, and prose is not`() {
    // The failure mode this guards: a future `balloonIfError(isError = true)`, the flag set somewhere
    // that produces no log line, i.e. a failure with no red row.
    val detached = "fun f() { alerter.raise(isError = true, text = m) }"
    val m = ISERROR_ARG.find(stripComments(detached))
    assertTrue("the detector must see a bare named argument", m != null)
    assertFalse(
      "…and must NOT find a LogEntry before it",
      stripComments(detached).substring(0, m!!.range.first).contains("LogEntry("),
    )
    // A local val of the same name is not an assignment of the flag: the shadowing-constant shape.
    assertEquals(0, ISERROR_ARG.findAll(stripComments("val isError = m.contains(\"failed\")")).count())
    // KDoc naming the flag is documentation, not code.
    assertEquals(0, ISERROR_ARG.findAll(stripComments(" * gated on [LogEntry.isError] = true, once")).count())
    // …and the real shape still reads as a log entry.
    val real = "onLog(LogEntry(message = \"APK install failed\", isError = true))"
    val r = ISERROR_ARG.find(stripComments(real))!!
    assertTrue(stripComments(real).substring(0, r.range.first).contains("LogEntry("))
  }

  @Test fun `the production scan sees the real tree and excludes the test tree`() {
    val scanned = productionSources().keys
    assertTrue("the scan must actually see the production tree", scanned.size > 20)
    assertTrue(scanned.any { it.endsWith("HotSwanToolWindow.kt") })
    assertTrue(scanned.any { it.endsWith("HotReloadAction.kt") })
    assertFalse("a test asserting the string must never satisfy these pins", scanned.any { it.contains("/src/test/") })
  }

  // ─── the detectors ───

  companion object {
    /** Every way this codebase knows of to put a balloon on screen. */
    private val NOTIFICATION_SHAPES = listOf(
      "createNotification",
      "NotificationGroupManager",
      "NotificationType",
      "HotSwanNotifier.",
      "showBalloon(",
    )

    /**
     * `isError` as a named argument (`(`/`,` then the name then `=`), never `val isError = …`, which is
     * the local in `classifyLogColor`: the same-name-different-thing shape that lets a dead field hide
     * from every grep.
     */
    private val ISERROR_ARG = Regex("""[(,]\s*isError\s*=\s*""")
  }

  /** The body of `signature`, brace-matched, so a sibling method is never attributed to it. */
  private fun methodBody(src: String, signature: String): String {
    val at = src.indexOf(signature)
    assertTrue("`$signature` must exist", at >= 0)
    val open = src.indexOf('{', at)
    assertTrue("`$signature` must have a body", open >= 0)
    var depth = 0
    for (i in open until src.length) {
      when (src[i]) {
        '{' -> depth++
        '}' -> if (--depth == 0) return src.substring(open, i + 1)
      }
    }
    fail("unbalanced braces after `$signature`")
    error("unreachable")
  }

  private fun source(name: String): String = File(sourceRoot(), name).readText()

  private fun productionSources(): Map<String, String> =
    sourceRoot().walkTopDown()
      .filter { it.isFile && it.extension == "kt" }
      .associate { it.path to it.readText() }

  private fun sourceRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan").takeIf { it.isDirectory }?.let { return it }
      }
      dir = dir.parentFile
    }
    fail("plugin sources not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }
}
