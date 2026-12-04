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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A failure must leave a durable record.
 *
 * The tool window's Swing model and the HTTP bridge's in-memory ring both die with the session, so a
 * user who hits a failure needs `idea.log` to attach to a support request. HotSwan collects no
 * analytics, so `idea.log` is the only field signal there is.
 *
 * Writing to `idea.log` is a side effect on a platform singleton; the platform test fixture can be
 * made to observe it, but the thing that actually rots is the wiring: one deleted line in
 * `addLogEntry` and the durable record silently stops without a single test going red. So this is a
 * source-policy scan, the same technique `HotReloadMarkerContractTest` uses on the Gradle side for
 * the log-level invariant. The content of the record is pinned separately and purely, by
 * `KotlinCompileErrorSurfaceTest`.
 */
class DurableLogContractTest {

  private fun pluginSource(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }?.let { return it }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
        ?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private fun pluginMainRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, "src/main/kotlin/com/skydoves/compose/hotswan").takeIf { it.isDirectory }?.let { return it }
      File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan").takeIf { it.isDirectory }?.let { return it }
      dir = dir.parentFile
    }
    fail("plugin main source root not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Strip line/block comments so a KDoc mentioning `Logger.error` cannot satisfy or trip a scan. */
  private fun stripComments(src: String): String =
    src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
      .lines().joinToString("\n") { it.substringBefore("//") }

  @Test fun `the plugin has a real IntelliJ Logger`() {
    val src = stripComments(pluginSource("HotSwanPluginLog.kt").readText())
    assertTrue(
      "HotSwanPluginLog must obtain a platform Logger — without it nothing reaches idea.log",
      src.contains("Logger.getInstance("),
    )
    assertTrue("both levels must be used: warn for errors, info for the rest", src.contains("LOG.warn("))
    assertTrue(src.contains("LOG.info("))
  }

  @Test fun `the plugin never calls Logger-error — that raises an IDE Fatal Error dialog`() {
    // `LOG.error(...)` in the IntelliJ platform pops the red "IDE internal error" report dialog. A
    // user's own compile error is not an IDE fault; popping that on a typo would be strictly worse
    // than no record at all. Scan every plugin source file, not just HotSwanPluginLog.
    val offenders = pluginMainRoot().walkTopDown().filter { it.extension == "kt" }
      .filter { f -> Regex("""\bLOG\.error\(|\bLogger\.getInstance\([^)]*\)\.error\(""").containsMatchIn(stripComments(f.readText())) }
      .map { it.name }.toList()
    assertEquals("Logger.error is forbidden in this plugin", emptyList<String>(), offenders)
  }

  @Test fun `every tool-window entry is mirrored, at the ONE funnel they all pass through`() {
    val src = stripComments(pluginSource("HotSwanService.kt").readText())
    val idx = src.indexOf("internal fun addLogEntry(")
    assertTrue("addLogEntry must still be the single funnel", idx > 0)
    val body = src.substring(idx, minOf(src.length, idx + 400))
    assertTrue(
      "addLogEntry must mirror to HotSwanPluginLog — this one line IS the durable record",
      body.contains("HotSwanPluginLog.mirror("),
    )
    // …and it must happen for every entry, i.e. not nested under a condition inside the funnel.
    val prologue = body.substringAfter("{").substringBefore("HotSwanPluginLog.mirror(")
    assertTrue(
      "the mirror must be unconditional — a gated mirror is a silently-missing record: `$prologue`",
      !prologue.contains("if (") && !prologue.contains("when ") && !prologue.contains("{"),
    )
  }

  @Test fun `a failed Gradle invocation writes its raw stdout to idea-log`() {
    val src = stripComments(pluginSource("HotReloadService.kt").readText())
    assertTrue(
      "the failure path must write the durable Gradle record",
      src.contains("HotSwanPluginLog.gradleFailure(buildGradleFailureLogRecord("),
    )
    // …and only on failure: a green reload must not dump a build log into idea.log on every save.
    val call = src.substringBefore("HotSwanPluginLog.gradleFailure(").takeLast(60)
    assertTrue("the record must be gated on a non-zero exit, got context: $call", call.contains("if (exit != 0)"))
  }
}
