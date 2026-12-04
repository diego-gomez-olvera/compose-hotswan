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
 * **The iOS failure-reason subsystem must have a production caller.**
 *
 * [resolveIosGradleFailureReason] is wired at `invokeGradleHotReload`'s `val why =` as
 * `if (iosInvolved) resolveIosGradleFailureReason(…) else resolveGradleFailureReason(…)`. If that one
 * line kept only the `else` half, every remaining reference would be a KDoc `[link]`, and five iOS
 * remedies (boot-a-simulator, set-the-bundle-id, install-and-launch-the-app, `xcode-select --install`,
 * and lifting the `hotswan-ios:` cause to the head of the reason) would silently stop reaching any user,
 * on the leg where a Gradle failure is least self-explanatory.
 *
 * `IosGradleFailureReasonTest` would stay green through all of it, because its cases call the pure
 * function directly. That is the defect class `ReloadVerdictWiringTest` was written for (*"the pure
 * function is pinned, the wiring is not"*), so this file pins the wiring the same way: the call site is
 * inside a private, process-spawning method no unit test can reach, so it is pinned by a
 * comment-stripped source scan.
 *
 * **What each half proves.**
 *  - The behavioural half proves the branch has an observable consequence: the same Gradle output must
 *    produce a reason with the iOS remedy when `iosInvolved`, and without it when not. Without this a
 *    wiring pin would only prove a token is present, not that it matters.
 *  - The wiring half proves production actually takes that branch. Revert the call site to
 *    `resolveGradleFailureReason(output, exit, basePath)` and
 *    `the call site routes the failure reason through the iOS-aware resolver` fails, while every
 *    behavioural test in this file and in `IosGradleFailureReasonTest` stays green.
 *
 * This proves the reason-producing call site is iOS-aware and that being iOS-aware changes the reason;
 * it does not run a real IDE or a real Gradle failure.
 */
class IosFailureReasonWiringTest {

  // ════════════════════════════════ fixtures ════════════════════════════════

  /** A realistic `* What went wrong:` block wrapping a thrown `hotswan-ios: …` GradleException. */
  private fun iosFailureOutput(message: String, task: String = ":shared:hotswanReloadIosSimulatorArm64") = """
    FAILURE: Build failed with an exception.

    * What went wrong:
    Execution failed for task '$task'.
    > $message

    * Try:
    > Run with --stacktrace option to get the stack trace.
    BUILD FAILED in 4s
  """.trimIndent()

  // ═══════════════ 1. the branch must have an observable consequence ═══════════════

  @Test fun `an iOS-involved failure carries the hotswan-ios cause at the HEAD plus its remedy`() {
    val output = iosFailureOutput(
      "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>`.",
    )
    val reason = resolveReloadFailureReason(output, exit = 1, basePath = null, iosInvolved = true)
    assertTrue(
      "the hotswan-ios cause must be LIFTED to the head of the reason, not buried in the Gradle block:\n$reason",
      reason.startsWith("hotswan-ios: no simulator UDID"),
    )
    assertTrue(
      "remedy 1/5 — boot-a-simulator — must reach the user:\n$reason",
      reason.contains("[HotSwan] Boot an iOS simulator and select it"),
    )
  }

  @Test fun `the SAME output on a non-iOS invocation gets neither the lift nor the remedy`() {
    val output = iosFailureOutput(
      "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>`.",
    )
    val reason = resolveReloadFailureReason(output, exit = 1, basePath = null, iosInvolved = false)
    assertFalse(
      "an Android/Desktop-only reload must not be handed iOS advice — this is the direction that " +
        "makes the branch load-bearing rather than cosmetic:\n$reason",
      reason.contains("[HotSwan] Boot an iOS simulator"),
    )
    assertTrue(
      "…and it still gets the generic Gradle body it always got:\n$reason",
      reason.startsWith("Execution failed for task"),
    )
  }

  @Test fun `all five iOS remedies are reachable through the production dispatcher`() {
    // Each pair is (the `hotswan-ios:` cause the iOS task throws, the remedy the user must end up with).
    val cases = listOf(
      "hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>`."
        to "[HotSwan] Boot an iOS simulator and select it (`iossim:<UDID>`)",
      "hotswan-ios: no app bundle id — pass `-PhotswanIosBundleId=<id>`."
        to "Settings → Tools → Compose HotSwan → iOS Bundle ID",
      "hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-1`."
        to "[HotSwan] The simulator must be booted AND the app installed/launched",
      "hotswan-ios: linked framework not found at /build/bin/hotswanreload7.framework."
        to "[HotSwan] The iOS build failed; check the Gradle output above.",
      "hotswan-ios: failed to generate stub framework `FirebaseMessaging` (clang exit 1)."
        to "run `xcode-select --install`",
    )
    for ((cause, remedy) in cases) {
      val output = iosFailureOutput(cause)
      val withIos = resolveReloadFailureReason(output, exit = 1, iosInvolved = true)
      val withoutIos = resolveReloadFailureReason(output, exit = 1, iosInvolved = false)
      assertTrue("iOS leg must surface: $remedy\ngot:\n$withIos", withIos.contains(remedy))
      assertFalse("non-iOS leg must NOT surface: $remedy\ngot:\n$withoutIos", withoutIos.contains(remedy))
    }
  }

  @Test fun `a cross-leg server message still wins over the iOS line - the restart signal survives`() {
    // Exclusion 2 of [resolveIosGradleFailureReason]: a `hotReload:` server message keeps precedence,
    // because the caller keys the adb restart off `RESTART_REQUIRED` in the reason.
    val output = iosFailureOutput("hotswan-ios: no simulator UDID.") +
      "\nhotReload: server replied RESTART_REQUIRED — schema change"
    val reason = resolveReloadFailureReason(output, exit = 1, iosInvolved = true)
    assertTrue("the restart signal must survive the iOS branch:\n$reason", reason.contains("RESTART_REQUIRED"))
  }

  // ═══════════ 2. basePath must survive the iOS branch's fallthrough ═══════════

  @Test fun `basePath still relativises compile errors on an iOS-involved failure`() {
    // No `hotswan-ios:` line at all (an ordinary shared-module compile error, the common iOS failure), so
    // the iOS resolver falls through to the generic one. That fallthrough is where a signature without
    // `basePath` would silently give iOS reloads absolute paths while an Android reload printed relative
    // ones.
    val output = """
      > Task :shared:compileKotlinIosSimulatorArm64 FAILED
      e: file:///Users/dev/proj/shared/src/commonMain/kotlin/Home.kt:42:11 unresolved reference: teamName

      FAILURE: Build failed with an exception.

      * What went wrong:
      Execution failed for task ':shared:compileKotlinIosSimulatorArm64'.
    """.trimIndent()
    val relative = resolveReloadFailureReason(output, exit = 1, basePath = "/Users/dev/proj", iosInvolved = true)
    assertTrue(
      "the iOS branch must forward basePath to the generic resolver it falls through to:\n$relative",
      relative.contains("shared/src/commonMain/kotlin/Home.kt:42:11 unresolved reference: teamName"),
    )
    assertFalse(
      "…and therefore must NOT print the absolute path:\n$relative",
      relative.contains("/Users/dev/proj/shared/src"),
    )
    assertEquals(
      "with basePath forwarded, the iOS fallthrough is byte-for-byte the non-iOS reason",
      resolveReloadFailureReason(output, exit = 1, basePath = "/Users/dev/proj", iosInvolved = false),
      relative,
    )
  }

  @Test fun `an iOS-led failure still carries the user's own compile errors and the KN-cache remedy`() {
    // `kotlinCompileErrorNoteOrEmpty` and `nativeIncrementalCacheRemedyOrEmpty` must also reach an iOS
    // failure. An iOS branch without them would trade the user's own `e: file:line:col` diagnostics for
    // the iOS remedies, a silent withdrawal that makes the fix net-harmful. Reachable case: a
    // `--continue` Android+iOS reload.
    val output = listOf(
      "> Task :app:hotReloadDebug FAILED",
      "e: file:///Users/dev/proj/app/src/main/kotlin/Home.kt:12:34 unresolved reference: teamName",
      "Failed to build cache for /Users/dev/proj/shared/build/klib/shared",
      "",
      "FAILURE: Build failed with an exception.",
      "",
      "* What went wrong:",
      "Execution failed for task ':shared:hotswanReloadIosSimulatorArm64'.",
      "> hotswan-ios: could not resolve the app container for bundle `com.x.app` on simulator `SIM-1`.",
    ).joinToString("\n")
    val reason = resolveReloadFailureReason(output, exit = 1, basePath = "/Users/dev/proj", iosInvolved = true)
    assertTrue("the iOS cause still leads:\n$reason", reason.startsWith("hotswan-ios: could not resolve the app"))
    assertTrue("…with its remedy:\n$reason", reason.contains("must be booted AND the app installed/launched"))
    assertTrue(
      "…and the user's own compile error must survive the iOS branch, project-relative:\n$reason",
      reason.contains("app/src/main/kotlin/Home.kt:12:34 unresolved reference: teamName"),
    )
    assertTrue(
      "…and the Kotlin/Native cache-builder remedy, which is MORE relevant on the iOS leg, not less:\n$reason",
      reason.contains("Kotlin/Native compilation-CACHE failure"),
    )
  }

  @Test fun `an informational iOS head never DISPLACES the real cause`() {
    // The resolver picks the first non-excluded `hotswan-ios:` line, so a benign head printed before the
    // failure does not add noise, it replaces the cause. Each head below precedes every reload failure in
    // the same invocation (the stub task is a `dependsOn` of the framework link; the promote note runs
    // earlier still), and each reports work that succeeded: the documented admission rule for the
    // exclusion list.
    val benignHeads = listOf(
      "hotswan-ios: could not resolve the iOS-simulator SDK frameworks dir (xcrun unavailable?) — " +
        "every referenced framework will be stubbed. This is link-safe (dynamic_lookup).",
      "hotswan-ios: promoting shard-3.bin WITHOUT the cross-process lock (IOException: nope). " +
        "The promote still ran; your app and this reload are unaffected.",
    )
    for (head in benignHeads) {
      val output = "> Task :shared:hotswanGenerateIosStubsIosSimulatorArm64\n$head\n" +
        iosFailureOutput("hotswan-ios: no simulator UDID — pass `-PhotswanIosUdid=<booted-udid>`.")
      val reason = resolveReloadFailureReason(output, exit = 1, iosInvolved = true)
      assertTrue(
        "a benign head must not become THE reason — the user would be shown a note about work that " +
          "SUCCEEDED instead of the cause they have to fix.\nhead: $head\nreason: $reason",
        reason.startsWith("hotswan-ios: no simulator UDID"),
      )
      assertTrue("…and the real remedy still lands:\n$reason", reason.contains("Boot an iOS simulator"))
    }
  }

  // ═══════════════ 3. the wiring: the half that rots ═══════════════

  @Test fun `the call site routes the failure reason through the iOS-aware resolver`() {
    val why = whyStatement()
    assertTrue(
      "`invokeGradleHotReload` must compute `why` through the iOS-aware [resolveReloadFailureReason]. " +
        "A call shaped like " +
        "`resolveGradleFailureReason(output, exit, basePath)` here routes EVERY reload — iOS " +
        "included — through the non-iOS resolver and makes the iOS subsystem dead code.\nfound: $why",
      why.contains("resolveReloadFailureReason("),
    )
    assertFalse(
      "…and it must not ALSO call the non-iOS resolver directly here.\nfound: $why",
      why.contains("resolveGradleFailureReason("),
    )
    // Pinning a token is not pinning a wiring: `iosInvolved = false`, `iosInvolved = true`, a dropped
    // `basePath` and an inverted `exit` guard all satisfy "the line names the dispatcher and the word
    // iosInvolved". The four assertions below rule each of them out.
    assertTrue(
      "…and the argument must be the VARIABLE `iosInvolved`, not a literal.\nfound: $why",
      Regex("""\biosInvolved\s*=\s*iosInvolved\b""").containsMatchIn(why) ||
        Regex("""resolveReloadFailureReason\([^)]*\biosInvolved\s*[,)]""").containsMatchIn(why),
    )
    assertFalse(
      "…and it must not pin the branch to a constant: `iosInvolved = false` sends every iOS reload " +
        "to the non-iOS resolver, and `= true` hands iOS advice to " +
        "Android/Desktop failures.\nfound: $why",
      Regex("""\biosInvolved\s*=\s*(true|false)\b""").containsMatchIn(why),
    )
    assertTrue(
      "…and it must still forward `basePath`. An argument lost at THIS call site still " +
        "compiles, and dropping this one silently reverts every " +
        "reload's compile errors to absolute paths.\nfound: $why",
      why.contains("basePath"),
    )
    assertTrue(
      "…and it must stay gated on a FAILING build (`exit != 0`); inverting the guard empties `why` for " +
        "every failure on all three legs, so no reason reaches `routeRestartRequired` or " +
        "`composeReloadResult`.\nfound: $why",
      Regex("""\bexit\s*!=\s*0\b""").containsMatchIn(why),
    )
  }

  @Test fun `the caller passes iosInvolved — the parameter has no default to fall back on`() {
    // Deleting `iosInvolved = iosInvolved,` at the caller would compile silently and reintroduce the whole
    // defect one stack frame above where the scan looks. The parameter has no `= false` default, so that
    // is a compile error, and this pins the structural guarantee so a future edit cannot restore the
    // default without noticing what it is for.
    val signature = sliceBetween(
      lineStripped("HotReloadService.kt"),
      "private fun invokeGradleHotReload(",
      "): Result {",
    )
    assertFalse(
      "`invokeGradleHotReload`'s `iosInvolved` must NOT be defaulted — with `= false` a merge that " +
        "reflows the argument list and drops it still compiles and routes every iOS reload through the " +
        "non-iOS resolver.\n$signature",
      Regex("""\biosInvolved\s*:\s*Boolean\s*=""").containsMatchIn(signature),
    )
    assertTrue(
      "…and it must still be a parameter of that function.\n$signature",
      Regex("""\biosInvolved\s*:\s*Boolean\b""").containsMatchIn(signature),
    )
  }

  @Test fun `the iOS failure resolver has a production call site outside its own declaration`() {
    val src = lineStripped("HotReloadService.kt")
    val calls = Regex("""\bresolveIosGradleFailureReason\s*\(""").findAll(src).count()
    val declarations = Regex("""fun\s+resolveIosGradleFailureReason\s*\(""").findAll(src).count()
    assertEquals("exactly one declaration", 1, declarations)
    assertTrue(
      "[resolveIosGradleFailureReason] must have at least one CALL in comment-stripped production " +
        "source. A reference that survives only as a KDoc `[link]` is one " +
        "no compiler warning and no test could see: found $calls occurrence(s) including the declaration.",
      calls - declarations >= 1,
    )
  }

  @Test fun `the dispatcher is the only producer of the reload failure reason`() {
    // The defect is one un-branched call site. A second, un-branched one would reintroduce it silently,
    // so the generic resolver may only be reached through [resolveReloadFailureReason] / the iOS resolver
    // / a default argument, never from a fresh statement inside the reload path.
    val src = lineStripped("HotReloadService.kt")
    val genericCalls = Regex("""\bresolveGradleFailureReason\s*\(""").findAll(src).count()
    assertEquals(
      "expected exactly 4 mentions of `resolveGradleFailureReason(` in production source — its own " +
        "declaration, the dispatcher's else-branch, the iOS resolver's fallthrough, and " +
        "`parseReloadOutcome`'s default argument. A 5th is a new un-branched producer and must be " +
        "routed through [resolveReloadFailureReason] instead.",
      4,
      genericCalls,
    )
  }

  @Test fun `resolveGradleFailureReason has a single reachable return`() {
    // The generic resolver has a single `return base + …`; an unreachable second one would be dead code
    // whose trailing comment reads as if it documented the live statement.
    val body = sliceBetween(lineStripped("HotReloadService.kt"), "fun resolveGradleFailureReason(", "\n}\n")
    val returns = Regex("""\breturn\s+base\s*\+""").findAll(body).count()
    assertEquals("exactly one reachable `return base + …`; a second one is dead code\n$body", 1, returns)
  }

  // ─────────────── source-scan plumbing (same idiom as `ReloadVerdictWiringTest`) ───────────────

  /**
   * `invokeGradleHotReload`'s single `val why = …` statement, comment-stripped.
   *
   * Matched as a whole token and asserted unique. Taking the first line merely containing `val why`
   * would be satisfied by a decoy (`val whyIosDiagnostic = <the correct call>` sitting above a real
   * `val why` that bypasses the dispatcher) while production was broken.
   */
  private fun whyStatement(): String {
    val body = sliceBetween(
      lineStripped("HotReloadService.kt"),
      "private fun invokeGradleHotReload(",
      "private fun adbForward(",
    )
    val lines = body.lines().filter { Regex("""\bval\s+why\s*=""").containsMatchIn(it) }
    assertEquals(
      "`invokeGradleHotReload` must compute exactly ONE `val why` — a second one is how a decoy " +
        "satisfies this pin while the reason the user actually sees comes from somewhere else\n$lines",
      1,
      lines.size,
    )
    return lines.single().trim()
  }

  private fun sliceBetween(src: String, from: String, to: String): String {
    val start = src.indexOf(from)
    assertTrue("anchor not found: $from", start >= 0)
    val end = src.indexOf(to, start + from.length)
    assertTrue("closing anchor not found: $to", end > start)
    return src.substring(start, end)
  }

  /**
   * The file, comment-stripped **line-wise**, never with a block-comment regex over raw bytes. This file
   * is full of URLs and `//`-containing prose inside KDoc, and `ReloadVerdictWiringTest` documents what a
   * regex-based stripper does to it: a stray slash-star opens a span that swallows whole members, and a
   * scan over the remains counts zero while reading green.
   */
  private fun lineStripped(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }?.let { file ->
          return file.readText().lines()
            .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
            .joinToString("\n") { it.substringBefore("//") }
        }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }
}
