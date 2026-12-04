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
import org.junit.Test
import java.io.File

/**
 * Trigger-truth scenarios, the IDE half: scenarios over the real outcome deciders the plugin shows the developer,
 * judged by TI-2 against what the simulator is known to show.
 *
 * Shares `testdata/trigger-scenarios.tsv` with the Gradle half (`:interpreter-compiler-gradle`), which cannot be on
 * this classpath. This class runs exactly the rows whose module is [MODULE]; a `violates` row whose fix lands
 * starts to hold, turns this test red, and must be flipped in the table in the same change.
 *
 * The Gradle side's lines are fixtures here, the shapes `ParseReloadResultTest` pins. When a fix changes what the
 * Gradle task prints (the zero-update marker, for example), the fixture below changes with it.
 */
class TriggerTruthTest {

  /** What the developer is shown, reduced to the three colours TI-2 is stated in. */
  private enum class Shown { GREEN, AMBER, RED }

  private fun shown(r: HotReloadService.Result): Shown = when {
    !r.ok -> Shown.RED
    r.partial -> Shown.AMBER
    else -> Shown.GREEN
  }

  /**
   * TI-2: APPLIED (green) only if the screen matches the source; RED only when it does not. Amber says "not
   * everything", which is never a lie about either state.
   */
  private fun ti2(shown: Shown, screenMatchesSource: Boolean): List<String> = when {
    shown == Shown.GREEN && !screenMatchesSource -> listOf("GREEN over a screen that does not show the edit")
    shown == Shown.RED && screenMatchesSource -> listOf("RED over a screen that already matches the source")
    else -> emptyList()
  }

  private fun parse(out: String) = parseReloadResult(out, 0, "", multiLeg = false, iosInvolved = true)

  private val scenarios: Map<String, () -> List<String>> = mapOf(
    // The phase-1 leg missed, and no full task resolves (an entry module whose target Gradle already said is absent).
    // Nothing reached the simulator, so the refusal and its remedy are shown instead of phase 1's own result.
    "phase2-cannot-run" to {
      val routing = IosFullLegRouting(listOf(":composeApp"), refusal = null, note = null)
      val final = iosOutcomeWithoutFullLeg(parse(FAST_MISS), iosFullLegCannotRunReason(routing, instantTried = true))
      ti2(shown(final), screenMatchesSource = false)
    },
    // The composable's body is instant-installed (interpreted), and interpreted bodies read raw constants, so a
    // literal patch would land in an overlay nothing reads. The literal gate knows the instant reload installed
    // that file, declines, and the structural reload re-pushes it.
    "literal-after-instant" to {
      val files = IosInterpretedFiles()
      files.record(listOf(SCREEN), ONE_UPDATE_ROUTED, nowMs = 1_000)
      val key = File(SCREEN).name + ":40"
      val declined = files.literalDecision(listOf(SCREEN to key), launchStampMs = 500) { null } is IosLiteralDecision.Decline
      val final = if (declined) {
        parse(ONE_UPDATE_ROUTED)
      } else {
        val evidence = literalPatchEvidence(IOS_CONFIRM_NOTHING_READ, 4)
        aggregateLiteralPatchResults(
          listOf("iOS(SIM-0001)" to LiteralLegPush(HotReloadService.Result(true, 1, "patched"), evidence)),
        )
      }
      ti2(shown(final), screenMatchesSource = declined)
    },
    // A comment-only save moves no iOS fingerprint; the screen already matches the source. The task proves the
    // zero is nothing to do (every shard it read proves the running launch) and prints `route=noop`.
    "comment-only-zero-update" to {
      ti2(shown(parse(ZERO_UPDATE)), screenMatchesSource = true)
    },
    // The control the no-op proof must not break: a zero the task could not prove (say a relaunch took the
    // promoted image away) keeps the zero-update red, which is the truth when the screen does not show the source.
    "zero-update-unproven" to {
      ti2(shown(parse(ZERO_UPDATE_UNPROVEN)), screenMatchesSource = false)
    },
    "instant-with-updates" to {
      ti2(shown(parse(ONE_UPDATE)), screenMatchesSource = true)
    },
    "fast-miss-then-full" to {
      ti2(shown(mergeIosFallback(parse(FAST_MISS), parse(DELIVERED))), screenMatchesSource = true)
    },
    // The device's render confirm answered, and what it said is not on screen. The composable is displayed and
    // its composition did not re-run the new body (a stalled main thread), or re-ran it and the gate put the
    // compiled body back.
    "render-not-rerun" to {
      ti2(shown(parse(ONE_UPDATE_ROUTED + RENDER_NOT_RERUN)), screenMatchesSource = false)
    },
    "render-reverted" to {
      ti2(shown(parse(ONE_UPDATE_ROUTED + RENDER_REVERTED)), screenMatchesSource = false)
    },
    // …and when nothing answered, nothing confirms the edit: the main thread stalled here, so it is not on screen.
    "render-unanswered" to {
      ti2(shown(parse(ONE_UPDATE_ROUTED + RENDER_UNANSWERED)), screenMatchesSource = false)
    },
    // The control the render verdict must not break: composables never on screen in this app run hold the new
    // body in the registry, so there is nothing stale to show.
    "render-off-screen" to {
      ti2(shown(parse(ONE_UPDATE_ROUTED + RENDER_OFF_SCREEN)), screenMatchesSource = true)
    },
  )

  @Test
  fun `this half runs exactly the scenarios the shared table assigns to it`() {
    assertEquals(rows().map { it[0] }.toSet(), scenarios.keys)
  }

  @Test
  fun `every scenario's invariant status matches the table at HEAD`() {
    val rows = rows()
    // No `violates` row is required: this half's last one is fixed. That it can still go red is proven by the
    // OFF-arm test below, which takes each fix away and must see its failure again.
    assertTrue("the table assigns this half no control", rows.any { it[4] == "holds" })
    val mismatches = rows.mapNotNull { row ->
      val violations = scenarios.getValue(row[0])()
      val observed = if (violations.isEmpty()) "holds" else "violates"
      when {
        observed == row[4] -> null
        observed == "holds" ->
          "${row[0]} (${row[1]}) now HOLDS, so its fix (${row[3]}) landed: flip status_at_head to `holds` in " +
            "testdata/trigger-scenarios.tsv in the same commit"
        else -> "${row[0]} (${row[1]}) VIOLATES: ${violations.joinToString("; ")}"
      }
    }
    assertTrue(mismatches.joinToString("\n"), mismatches.isEmpty())
  }

  /**
   * **The positive control this half keeps now that no row violates.** Each fix taken away, through the same
   * deciders, must violate again; a scenario that cannot is blind, and its `holds` above would mean nothing.
   */
  @Test
  fun `OFF ARMS - with each fix taken away its scenario violates, so this half can go red`() {
    // Render verdict off: the task prints the render verdict under the neutral note head.
    val noteHead = ONE_UPDATE_ROUTED + RENDER_NOT_RERUN.replace("hotswan-ios: render check — ", "hotswan-ios: note — ")
    assertTrue("render-unconfirmed must be seen", ti2(shown(parse(noteHead)), screenMatchesSource = false).isNotEmpty())
    // Phase-2 refusal off: phase 1's own result stands when no full task runs.
    assertTrue("missing-full-task must be seen", ti2(shown(parse(FAST_MISS)), screenMatchesSource = false).isNotEmpty())
    // Literal gate off: nothing recorded the instant install, so the gate lets the literal patch through and nothing reads it.
    assertTrue(
      IosInterpretedFiles().literalDecision(listOf(SCREEN to File(SCREEN).name + ":40"), launchStampMs = 500) { null }
        is IosLiteralDecision.Allow,
    )
    val literal = aggregateLiteralPatchResults(
      listOf(
        "iOS(SIM-0001)" to
          LiteralLegPush(HotReloadService.Result(true, 1, "patched"), literalPatchEvidence(IOS_CONFIRM_NOTHING_READ, 4)),
      ),
    )
    assertTrue("literal-in-interpreted must be seen", ti2(shown(literal), screenMatchesSource = false).isNotEmpty())
  }

  /** This module's rows of the shared table, as `[id, class, module, clears, status_at_head, …]`. */
  private fun rows(): List<List<String>> {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var table: File? = null
    while (dir != null && table == null) {
      table = File(dir, "testdata/trigger-scenarios.tsv").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val lines = (table ?: error("testdata/trigger-scenarios.tsv not found above ${System.getProperty("user.dir")}"))
      .readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    check(lines.first().startsWith("id\tclass\tmodule\tclears\tstatus_at_head")) { "unexpected scenario table header: ${lines.first()}" }
    return lines.drop(1).map { it.split('\t') }.filter { it.size >= 5 && it[2] == MODULE }
  }

  private companion object {
    const val MODULE = "plugin"
    const val FAST_MISS =
      "hotswan-ios: instant reload unavailable (connection refused) — falling back to the full reload\n"
    const val ZERO_UPDATE = "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed) " +
      "(udid=SIM-0001, bundle=com.example.app) route=noop\n"
    const val ZERO_UPDATE_UNPROVEN = "hotswan-ios: reloaded HotswanReload instantly (0 update(s), no rebuild needed) " +
      "(udid=SIM-0001, bundle=com.example.app) route=instant\n"
    const val ONE_UPDATE = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed)\n"
    const val DELIVERED = "hotswan-ios: delivered hotswanreload7.framework → /Users/x/Library/Documents\n"
    const val IOS_CONFIRM_NOTHING_READ =
      """{"generation":4,"settled":true,"literalKeysPatched":1,"literalKeysObserved":0}"""
    const val ONE_UPDATE_ROUTED = "hotswan-ios: reloaded HotswanReload instantly (1 update(s), no rebuild needed) " +
      "(udid=SIM-0001, bundle=com.example.app) route=instant\n"
    const val SCREEN = "/p/app/src/commonMain/kotlin/Screen.kt"

    // The render verdict's line, exactly as `HotReloadIosTask` prints it (`iosRenderNote`). The three verdicts that
    // must not read green use the `render check` head, not `note`.
    const val RENDER_NOT_RERUN = "hotswan-ios: render check — the app installed 1 update(s) and its composition did NOT " +
      "re-run any of them within 1500ms, so your edit is not on screen — that composable is not being displayed " +
      "(navigate to it), or the app's main thread is not running\n"
    const val RENDER_REVERTED = "hotswan-ios: render check — the app re-ran 1 of the installed update(s) and its " +
      "post-settle gate took them back, so your edit is not on screen; the app's log says why (HOTSWAN reload " +
      "REVERTED)\n"
    const val RENDER_UNANSWERED = "hotswan-ios: render check — the update(s) were installed, but the app did not answer the " +
      "render confirm, so nothing on the device has confirmed the composition re-ran them\n"
    const val RENDER_OFF_SCREEN = "hotswan-ios: note — the app installed 1 update(s), and none of those composables " +
      "has been on screen in this app run — so this reload confirms nothing either way about what you are " +
      "looking at\n"
  }
}
