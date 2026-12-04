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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The save watchdog is only as good as its intake and its exits: a pure ledger nobody feeds is green and
 * useless. Each pin below is one call `SaveWatchdogTest` assumes the service makes, in the place that makes the
 * ledger's phases true.
 */
class SaveWatchdogWiringTest {

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return normalize(stripComments(it.readText())) }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return normalize(stripComments(it.readText())) }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Line-wise, so a KDoc quoting a call neither satisfies nor trips a pin. */
  private fun stripComments(src: String): String =
    src.lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  private fun between(src: String, from: String, to: String): String {
    val start = src.indexOf(from)
    assertTrue("`$from` must still exist", start >= 0)
    val end = src.indexOf(to, start + from.length)
    assertTrue("`$to` must still follow `$from`", end > start)
    return src.substring(start, end)
  }

  private val service by lazy { pluginSource("HotSwanService.kt") }
  private val watcher by lazy { pluginSource("watcher/FileChangeWatcher.kt") }
  private val reloadCoroutine by lazy { between(service, "private fun onFilesChanged(", "private fun onResourcesChanged(") }

  @Test fun `the watcher reports what it drops before dropping it`() {
    // Only the files an agent's own reload covers are dropped, and they are reported first.
    val head = between(watcher, "val droppedKotlin = ", "val contentChanges")
    assertTrue("only the agent's files are dropped: `$head`", head.contains("filter { it.file.path in suppressedPaths }"))
    assertTrue(
      "a save dropped during an agent's reload must still reach the watchdog: `$head`",
      head.contains("onKotlinSeen(writesOf(droppedKotlin), true)"),
    )
  }

  @Test fun `the watcher reports every save it forwards, from the definition it forwards`() {
    val intake = between(watcher, "val kotlinChanges = ", "scheduleFlush()")
    assertTrue(
      intake,
      intake.startsWith(
        "val kotlinChanges = watchedKotlinChanges(events).filter { it.file.path !in suppressedPaths } " +
          "val ktChanges = kotlinChanges.map { it.file.path }",
      ),
    )
    assertTrue(
      "the seen report must precede the forward, or a flush can admit a save the ledger never saw: `$intake`",
      intake.indexOf("onKotlinSeen(writesOf(kotlinChanges), false)") in 0 until intake.indexOf("pendingChanges.addAll(ktChanges)"),
    )
  }

  @Test fun `the service feeds the watcher's intake to the ledger`() {
    assertTrue(
      service.contains("onKotlinSeen = { writes, dropped -> saveWatchdog.seen(writes, saveWatchdogNowMs(), dropped) }"),
    )
  }

  @Test fun `a refused save is queued in the ledger, an admitted one is admitted before its coroutine starts`() {
    val refused = between(reloadCoroutine, "if (!enterReloading()) {", "return }")
    assertTrue(refused, refused.contains("saveWatchdog.queued(saveLedgerPaths(changedFiles, project.basePath), saveWatchdogNowMs())"))
    val admitted = between(reloadCoroutine, "return }", "reloadJob = scope.launch(")
    assertTrue(
      "paths normalized as the watcher's are, the monotonic clock, and the wall clock a file's mtime is compared on",
      admitted.contains(
        "val reloadId = saveWatchdog.admitted( saveLedgerPaths(changedFiles, project.basePath), saveWatchdogNowMs(), System.currentTimeMillis(), )",
      ),
    )
    assertTrue(
      "the coroutine must carry its id, or the outcome setter cannot tell whose saves it ends",
      reloadCoroutine.contains("reloadJob = scope.launch(reloadIdOfCoroutine.asContextElement(reloadId) + ReloadJobOfThread) {"),
    )
  }

  @Test fun `every recorded outcome ends the recording reload's saves`() {
    val declaration = between(service, "@Volatile var lastReloadResult: ReloadOutcome? = null", "internal val saveWatchdog")
    assertTrue(
      declaration,
      declaration.contains("set(value) { field = value if (value != null) reloadIdOfCoroutine.get()?.let { saveWatchdog.outcome(it) } }"),
    )
  }

  @Test fun `the job's completion reports what it admitted and never ended, even if it never ran`() {
    // Not the coroutine's `finally`, which a job cancelled before its first dispatch never runs.
    // The busy-state release sits in the same handler, after the report, which is contained so it cannot skip it.
    val completion = reloadCoroutine.substringAfter("}.also { job ->").substringAfter("job.invokeOnCompletion {")
    assertTrue(
      "the completion's first act is the report: `${completion.take(300)}`",
      completion.trimStart().startsWith(
        "runCatching { reportSaveAlerts(saveWatchdog.reloadEnded(reloadId, saveWatchdogNowMs())) } " +
          ".onFailure { HotSwanPluginLog.warn(\"reload \$reloadId: the save report at its end failed\", it) } " +
          "releaseAtCompletion(reloadId)",
      ),
    )
    assertEquals(
      "the end is reported once, from the completion",
      1,
      Regex(Regex.escape("saveWatchdog.reloadEnded(")).findAll(reloadCoroutine).count(),
    )
  }

  @Test fun `a user's cancel and stop discard their saves before cancelling, so the completion names nothing of theirs`() {
    val cancel = between(service, "fun cancelCurrentReload() {", "fun triggerReload(")
    val discard = cancel.indexOf("saveWatchdog.discardInFlight()")
    assertTrue(cancel, discard >= 0 && discard < cancel.indexOf("reloadJob?.cancel()"))
    val stop = between(service, "log(\"Stopping HotSwan...\")", "HotSwan stopped.")
    val discardAll = stop.indexOf("val unreloadedSaves = saveWatchdog.discardAll()")
    assertTrue(stop, discardAll >= 0 && discardAll < stop.indexOf("reloadJob?.cancel()"))
    assertTrue(
      "the stop names the saves only the watchdog knew about",
      stop.contains("unreloadedAtStopNotice(unreloadedSaves)?.let { addLogEntry(LogEntry(message = it, severity = LogColor.WARN)) }"),
    )
    assertTrue(stop, stop.contains("saveWatchdogJob?.cancel() saveWatchdogJob = null"))
  }

  @Test fun `a session starts with an empty ledger and sweeps it on the monotonic clock`() {
    val start = between(service, "fileWatcher?.start()", "Watching for changes...")
    assertTrue(start, start.contains("saveWatchdog.discardAll() saveWatchdogJob?.cancel()"))
    assertTrue(start, start.contains("delay(SAVE_WATCHDOG_TICK_MS) reportSaveAlerts(saveWatchdog.sweep(saveWatchdogNowMs()))"))
  }

  @Test fun `a named save is amber, stated, and never through the colour-guessing log()`() {
    val report = between(service, "private fun reportSaveAlerts(", "private fun onResourcesChanged(")
    assertTrue(report, report.contains("addLogEntry(LogEntry(message = saveAlertLine(alert), severity = LogColor.WARN))"))
  }
}
