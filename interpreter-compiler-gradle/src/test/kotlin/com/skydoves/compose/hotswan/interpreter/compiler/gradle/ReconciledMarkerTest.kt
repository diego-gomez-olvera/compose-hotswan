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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * A reconciliation is reported, and it is not reported as a partial failure.
 *
 * A reconciled method (a `$dirty` short circuit re-routed through a discarded copy of the same call, so
 * the pushed body walks the slot table exactly as the installed APK's does) is live and did render.
 * Reporting it through `Ok.message` would render as `hotReload: partial`, i.e. amber, inverting the
 * signal. It has its own channel instead: a defaulted `Ok.reconciledMethods` wire field and a
 * `hotReload: reconciled` marker outside the IDE's outcome family. The three things that can silently
 * break are pinned here:
 *  1. the marker must not look like an outcome (that would change the IDE's verdict on a green push);
 *  2. it must not read as a failure or a warning to `classifyLogColor` (the words are the API);
 *  3. the Gradle side must actually be able to parse the key the runtime serializes: the two live in
 *    modules that do not depend on each other, one hand-rolling JSON and the other using
 *    kotlinx.serialization, so a rename on either side is invisible to both compilers.
 */
class ReconciledMarkerTest {

  private val one = listOf("com/x/AKt.ForYouScreen")
  private val two = listOf("com/x/AKt.ForYouScreen", "com/x/AKt.TopicSelection")

  @Test fun `the reconciled line names the methods and says they are live`() {
    val msg = HotReloadMarkers.reconciled(two)
    assertTrue(msg.startsWith("hotReload: reconciled — 2 method(s)"))
    assertTrue("names each method: $msg", two.all { msg.contains(it) })
    assertTrue("must say the edit is NOT stale, or it reads as a failure: $msg", msg.contains("nothing is stale"))
    assertTrue("names the cause the user can act on: $msg", msg.contains("compiled incrementally"))
    // The tool window renders each entry as a JLabel and truncates the end, and this line can fire on
    // every push for the whole session once the compile modes are skewed. So the count, the reassurance
    // and the cause must all precede the method names.
    assertTrue(
      "the reassurance must not sit behind the (unbounded) method list: $msg",
      msg.indexOf("nothing is stale") < msg.indexOf(two[0]),
    )
    assertTrue("and neither must the cause: $msg", msg.indexOf("compiled incrementally") < msg.indexOf(two[0]))
  }

  /**
   * `hotReload: partial` is the head the IDE maps to its amber `partial` health; routing a successful
   * reconciliation there would paint a clean push as a partial failure.
   */
  @Test fun `the reconciled line is not an outcome and never the partial head`() {
    val msg = HotReloadMarkers.reconciled(one)
    for (head in listOf(
      "hotReload: partial",
      "hotReload: applied",
      "hotReload: nothing-applied",
      "hotReload: no-classes",
      "hotReload: not-rendered",
      "hotReload: withheld",
      "hotReload: unrecognized",
      "reloadedCount=",
    )) {
      assertFalse("a reconciliation must not look like `$head`: $msg", msg.contains(head))
    }
  }

  /**
   * `HotSwanService.classifyLogColor` classifies by substring, so the prose is a contract. A word
   * like "failed", "skipped" or "partial" would paint a successful, rendered reload red or amber in
   * the tool window, and this line is meant to ride alongside the green.
   */
  @Test fun `no word in it can be mistaken for a failure or a warning`() {
    val m = HotReloadMarkers.reconciled(two).lowercase()
    for (word in listOf("failed", "error", "partial", "skipped", " ignored", "timed out", "not found", "nothing applied", "falling back", "unresolvable")) {
      assertFalse("`$word` would re-colour a green push: $m", m.contains(word))
    }
  }

  @Test fun `an empty list is never rendered`() {
    // The builder is only ever reached under an `isNotEmpty()` guard; the guard is asserted below,
    // in source, because the ordinary push must print nothing extra: a line on every healthy reload is
    // worse than the silence it replaces.
    val code = hotReloadTaskSource()
    val at = code.indexOf("HotReloadMarkers.reconciled(")
    assertTrue("the marker has no call site — it would never reach a user", at > 0)
    val lead = code.substring(maxOf(0, at - 240), at)
    assertTrue(
      "the reconciled line must be emitted only when the device reported at least one method:\n$lead",
      lead.contains("reconciledMethods.isNotEmpty()"),
    )
    assertTrue("and at `quiet`, or the IDE's `-q` drops it:\n$lead", lead.contains("logger.quiet("))
  }

  // ── the cross-module wire seam ─────────────────────────────────────────────────────────────────

  /**
   * The cross-module wire seam: the one contract no compiler can check.
   *
   * The runtime serializes `Ok` with kotlinx.serialization; this module parses it with a hand-rolled
   * regex, and the two modules do not depend on each other. A rename or a typo on either side is
   * invisible to both compilers and would surface only as a line that silently never prints. So this
   * asserts the parser against the exact bytes `Protocol.json` emits; the producer half (that it
   * really emits this key, and that an old runtime's omission decodes to the default) is pinned in
   * `interpreter-runtime-core`'s `InterpreterReloadResponseWireCompatTest`.
   *
   * It is a parse test rather than an end-to-end `push()` test on purpose: the wire shape is what
   * a rename on either side would break, and only a parse test isolates it.
   *
   * `logger.quiet` output is capturable under `ProjectBuilder` with [QuietLogCapture]; prefer it over
   * grepping the source wherever a call site's only output is a log line.
   */
  @Test fun `the Gradle side parses the exact wire shape the runtime emits`() {
    val wire = """{"type":"ok","reloadedCount":3,"skippedRClasses":[],"message":"","appliedCount":3,""" +
      """"structuralKeyCount":0,"bodyChangedKeyCount":1,"rememberReinitCount":0,"processSessionId":"s1",""" +
      """"reloadGeneration":7,"reconciledMethods":["com/x/AKt.ForYouScreen","com/x/AKt.TopicSelection"]}"""
    assertEquals(two, HotReloadTask.extractJsonStringArray(wire, "reconciledMethods"))
    // An older runtime omits the key entirely; that must read as "none", never as a
    // parse failure, and must print nothing.
    val old = """{"type":"ok","reloadedCount":3,"skippedRClasses":[],"message":""}"""
    assertEquals(emptyList<String>(), HotReloadTask.extractJsonStringArray(old, "reconciledMethods"))
    // ...and the empty list an up-to-date runtime sends on every ordinary push reads the same.
    val clean = """{"type":"ok","reloadedCount":3,"reconciledMethods":[]}"""
    assertEquals(emptyList<String>(), HotReloadTask.extractJsonStringArray(clean, "reconciledMethods"))
    // The neighbouring string field must not be swept up by a greedy match: `message` sits right
    // beside it on the wire and is the channel this line must not use.
    assertEquals(emptyList<String>(), HotReloadTask.extractJsonStringArray(wire, "message"))
  }

  private companion object {
    private const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/HotReloadTask.kt"

    /** Fails when not found, because a skipped policy check is indistinguishable from a passing one. */
    fun hotReloadTaskSource(): String {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, TASK_SOURCE_REL).takeIf { it.isFile }?.let { return it.readText() }
        File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }?.let { return it.readText() }
        dir = dir.parentFile
      }
      fail("HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")}")
      error("unreachable")
    }
  }
}
