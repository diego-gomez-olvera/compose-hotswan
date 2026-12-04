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

import com.skydoves.compose.hotswan.receipt.ReloadReceiptContract
import com.skydoves.compose.hotswan.receipt.parseReloadReceipt
import com.skydoves.compose.hotswan.receipt.reloadResultFromReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The receipt and the prose must decide the same reload the same way.**
 *
 * `HotSwanSettings.reloadReceiptEnabled` swaps one outcome pipeline for another in `HotReloadService`:
 * with a receipt the IDE calls `reloadResultFromReceipt`, without one it calls `composeReloadResult` on
 * the task's prose stdout. A flag that silently changed the verdict would be worse than the parsing it
 * replaces: a user would enable it and get different reloads.
 *
 * So every scenario below is stated twice (once as the stdout the Gradle task prints, once as the
 * receipt the Gradle task writes for that same run) and both are pushed through the real production
 * entry points ([composeReloadResult] is the exact call the IDE makes). The decision fields must be
 * identical; the two places they deliberately are not are pinned as such, with the reason.
 *
 * **Message wording is compared separately and exactly.** The receipt path composes its own sentence
 * from typed fields, so where the wording differs it is pinned here verbatim rather than waved through:
 * a message delta is a real user-visible change and must never appear by accident. The systematic
 * difference is that the receipt names the leg (`:app (android): …`), which the prose channel cannot,
 * because by the time the IDE sees the prose the legs are one interleaved stream.
 *
 * The receipt JSON here is hand-built to mirror `ReloadReceiptWriter.kt`. `:plugin` cannot depend on
 * `:interpreter-compiler-gradle`, so that mirror is pinned by reading the writer's source, the same
 * idiom `ProtocolMirrorParityTest` and `NoClassesRefusalHonestyTest` already use for the marker strings.
 */
class ReloadReceiptParityTest {

  // ── the two channels, for one and the same reload ──────────────────────────────────────────────

  /** What the IDE does with the task's stdout. `composeReloadResult` is the production router. */
  private fun fromProse(
    vararg lines: String,
    exit: Int = 0,
    why: String = "",
    androidInvolved: Boolean = true,
    desktopInvolved: Boolean = false,
    iosInvolved: Boolean = false,
    multiLeg: Boolean = false,
  ): HotReloadService.Result = composeReloadResult(
    output = lines.joinToString("\n", postfix = "\n"),
    exit = exit,
    why = why,
    multiLeg = multiLeg,
    iosInvolved = iosInvolved,
    androidInvolved = androidInvolved,
    desktopInvolved = desktopInvolved,
  )

  /** What the IDE does with the receipt the same run wrote. */
  private fun fromReceipt(vararg legs: String, exitCode: Int = 0): HotReloadService.Result {
    val json = """
      {
        "schema": ${ReloadReceiptContract.SCHEMA},
        "invocationId": "00000000-0000-0000-0000-000000000001",
        "exitCode": $exitCode,
        "startedAtMs": 1000,
        "finishedAtMs": 2000,
        "legs": [${legs.joinToString(",")}]
      }
    """.trimIndent()
    val receipt = requireNotNull(parseReloadReceipt(json)) { "the writer's own document must parse" }
    return requireNotNull(reloadResultFromReceipt(receipt)) { "a legged, restart-free receipt decides" }
  }

  /** One leg, in exactly the shape `renderReloadReceipt` emits it. */
  private fun leg(
    leg: String = "android",
    outcome: String,
    module: String = ":app",
    task: String = ":app:hotReloadDebug",
    pushed: Int = 0,
    accepted: Int = 0,
    declined: Int = 0,
    reverted: Boolean = false,
    reachedScreen: String = "null",
    renderedClasses: String = "null",
    renderCaveat: String = "null",
    message: String = "",
    failure: String = "null",
  ): String = """
    {
      "leg": "$leg", "outcome": "$outcome", "module": "$module", "task": "$task",
      "pushedClasses": $pushed, "acceptedClasses": $accepted, "declinedClasses": $declined,
      "revertedPrevious": $reverted, "reachedScreen": $reachedScreen,
      "renderedClasses": $renderedClasses, "renderCaveat": $renderCaveat,
      "message": "$message", "failure": $failure
    }
  """.trimIndent()

  /**
   * Everything the IDE branches on. `message` is excluded on purpose and compared verbatim, per
   * scenario, in the message-delta test below: lumping it in here would let a wording change hide
   * behind a flag comparison, or a flag change hide behind a wording assertion.
   */
  private fun assertSameDecision(
    scenario: String,
    prose: HotReloadService.Result,
    receipt: HotReloadService.Result,
  ) {
    assertEquals("$scenario — ok", prose.ok, receipt.ok)
    assertEquals("$scenario — reloadedCount", prose.reloadedCount, receipt.reloadedCount)
    assertEquals("$scenario — nothingApplied", prose.nothingApplied, receipt.nothingApplied)
    assertEquals("$scenario — partial", prose.partial, receipt.partial)
    assertEquals("$scenario — iosFastMissed", prose.iosFastMissed, receipt.iosFastMissed)
    assertEquals("$scenario — restartRequired", prose.restartRequired, receipt.restartRequired)
    assertEquals("$scenario — legSkipped", prose.legSkipped, receipt.legSkipped)
  }

  /**
   * [assertSameDecision] for an iOS instant reload that installed updates, less `reloadedCount`: the pure-iOS
   * prose path reports 0 there (it counts `hotReload: applied` classes, and iOS prints none), while the receipt
   * reports the accepted count. That delta is asserted, so it cannot move unnoticed.
   */
  private fun assertSameIosSuccessDecision(
    scenario: String,
    prose: HotReloadService.Result,
    receipt: HotReloadService.Result,
  ) {
    assertEquals("$scenario — ok", prose.ok, receipt.ok)
    assertEquals("$scenario — nothingApplied", prose.nothingApplied, receipt.nothingApplied)
    assertEquals("$scenario — partial", prose.partial, receipt.partial)
    assertEquals("$scenario — iosFastMissed", prose.iosFastMissed, receipt.iosFastMissed)
    assertEquals("$scenario — restartRequired", prose.restartRequired, receipt.restartRequired)
    assertEquals("$scenario — legSkipped", prose.legSkipped, receipt.legSkipped)
    assertEquals("$scenario — the prose count (the known delta)", 0, prose.reloadedCount)
    assertEquals("$scenario — the receipt count (the known delta)", 1, receipt.reloadedCount)
  }

  // ── the scenarios ──────────────────────────────────────────────────────────────────────────────

  @Test fun `a clean applied reload decides identically — and reads identically`() {
    val prose = fromProse(CAPABILITY, "hotReload: applied — reloadedCount=7 leg=android")
    val receipt = fromReceipt(leg(outcome = "APPLIED", pushed = 7, accepted = 7))
    assertSameDecision("applied", prose, receipt)
    // The flagship case is not merely equivalent, it is byte-identical.
    assertEquals("reloaded (7 class(es))", prose.message)
    assertEquals(prose.message, receipt.message)
  }

  @Test fun `an R-skip partial decides identically`() {
    val prose = fromProse(
      CAPABILITY,
      "hotReload: applied — reloadedCount=7 leg=android",
      "hotReload: partial — skipped 2 R-referencing class(es)",
    )
    val receipt = fromReceipt(
      leg(outcome = "PARTIAL", pushed = 7, accepted = 7, declined = 2, message = "skipped 2 R-referencing class(es)"),
    )
    assertSameDecision("partial", prose, receipt)
    assertTrue(prose.partial)
  }

  @Test fun `nothing-applied decides identically — the edit did not take effect on either channel`() {
    val prose = fromProse(CAPABILITY, "hotReload: nothing-applied — reinstall the APK to pick up: com.x.Foo")
    val receipt = fromReceipt(
      leg(outcome = "NOTHING_APPLIED", message = "reinstall the APK to pick up: com.x.Foo"),
    )
    assertSameDecision("nothing-applied", prose, receipt)
    assertTrue("this is the misleading-green case; it must stay red on both", receipt.nothingApplied)
  }

  @Test fun `no-classes decides identically — a comment-only edit is benign on both channels`() {
    val prose = fromProse(CAPABILITY, "hotReload: no-classes — nothing to do: no changed classes")
    val receipt = fromReceipt(leg(outcome = "NO_CLASSES"))
    assertSameDecision("no-classes", prose, receipt)
    assertTrue(receipt.ok)
    assertEquals(0, receipt.reloadedCount)
  }

  @Test fun `a composition that threw is stale on both channels`() {
    // Prose says it with a `not-rendered` line; the receipt says it with `reachedScreen: false`.
    // `receiptReachedScreen` in the writer mirrors `renderConfirmation`'s branch order so the two
    // cannot drift apart.
    val prose = fromProse(
      CAPABILITY,
      "hotReload: applied — reloadedCount=7 leg=android",
      "hotReload: not-rendered — the app's composition THREW while re-composing them: Boom",
    )
    val receipt = fromReceipt(
      leg(outcome = "APPLIED", pushed = 7, accepted = 7, reachedScreen = "false", message = "the app's composition THREW"),
    )
    assertSameDecision("not-rendered", prose, receipt)
    assertTrue("applied but not on screen is a PARTIAL, never a clean green", receipt.partial)
    assertTrue(receipt.ok)
  }

  @Test fun `an all-refused push is a partial on both channels`() {
    val note = "the app refused to install all 12 class(es) this push carried"
    val prose = fromProse(
      CAPABILITY,
      "hotReload: applied — reloadedCount=12 leg=android",
      "hotReload: partial — $note",
    )
    val receipt = fromReceipt(
      leg(outcome = "APPLIED", pushed = 12, accepted = 12, reachedScreen = "false", message = note),
    )
    assertSameDecision("nothing-installed", prose, receipt)
    assertEquals(12, receipt.reloadedCount)
  }

  @Test fun `a leg that failed under --continue while another applied decides identically`() {
    // The `--continue` shape the IDE passes for every multi-leg reload: one leg applies, one throws.
    val why = "hotReload: server replied FAILED — boom"
    val prose = fromProse(
      CAPABILITY,
      "hotReload: applied — reloadedCount=7 leg=android",
      exit = 1,
      why = why,
      desktopInvolved = true,
      multiLeg = true,
    )
    val receipt = fromReceipt(
      leg(outcome = "APPLIED", pushed = 7, accepted = 7),
      leg(
        leg = "desktop",
        outcome = "FAILED",
        module = ":shared",
        task = ":shared:hotswanReloadJvmMain",
        failure = "\"$why\"",
      ),
      exitCode = 1,
    )
    assertSameDecision("continue-partial", prose, receipt)
    assertEquals("partial reload — 7 class(es) applied, but a leg FAILED: $why", prose.message)
    assertEquals("the failure reason must survive verbatim", prose.message, receipt.message)
  }

  @Test fun `two legs applying the same edit report the MAX, never the sum, on both channels`() {
    val prose = fromProse(
      CAPABILITY,
      "hotReload: applied — reloadedCount=7 leg=android",
      "hotReload: applied — reloadedCount=7 leg=desktop",
      desktopInvolved = true,
      multiLeg = true,
    )
    val receipt = fromReceipt(
      leg(outcome = "APPLIED", pushed = 7, accepted = 7),
      leg(
        leg = "desktop",
        outcome = "APPLIED",
        module = ":shared",
        task = ":shared:hotswanReloadJvmMain",
        pushed = 7,
        accepted = 7,
      ),
    )
    assertSameDecision("two-legs", prose, receipt)
    assertEquals("one 7-class edit pushed to two runtimes is 7, not 14", 7, receipt.reloadedCount)
  }

  // ── the deliberate deltas, pinned so they can never grow silently ───────────────────────────────

  /**
   * `reloadedCount` is `null` on the prose path and `0` on the receipt path for a failure.
   *
   * This is the reader's one documented, intentional improvement (see `ReloadReceipt.kt`): `null` means
   * "no leg ran at all" and arms the IDE's ambiguous-variant recovery, and a receipt with legs is
   * positive proof that the task graph built and tasks executed, so that recovery must not fire. It is
   * a strictly better answer, not a drift, and it is asserted here so it stays the only one.
   */
  @Test fun `a hard failure differs ONLY in reloadedCount null vs zero`() {
    val why = "hotReload: server replied FAILED — boom"
    val prose = fromProse(CAPABILITY, why, exit = 1, why = why)
    val receipt = fromReceipt(leg(outcome = "FAILED", failure = "\"$why\""), exitCode = 1)

    assertEquals(prose.ok, receipt.ok)
    assertEquals(prose.nothingApplied, receipt.nothingApplied)
    assertEquals(prose.partial, receipt.partial)
    assertNull("prose cannot prove a leg ran", prose.reloadedCount)
    assertEquals("the receipt can: legs are positive proof", 0, receipt.reloadedCount)
    assertEquals(why, prose.message)
    assertEquals(why, receipt.message)
  }

  /** Same delta, same reason, for the version-skew answer. */
  @Test fun `an unrecognized response differs ONLY in reloadedCount null vs zero`() {
    val prose = fromProse(CAPABILITY, "hotReload: unrecognized server response: {\"weird\":1}")
    val receipt = fromReceipt(leg(outcome = "UNRECOGNIZED", message = "{\\\"weird\\\":1}"))
    assertEquals(prose.ok, receipt.ok)
    assertEquals(prose.partial, receipt.partial)
    assertNull(prose.reloadedCount)
    assertEquals(0, receipt.reloadedCount)
  }

  /**
   * The message deltas, verbatim. Every one of them is the receipt naming the leg, or naming the fact
   * the prose could only imply. If a future change alters any of these strings this test fails, which
   * is the point: enabling the setting must never change what the user reads by accident.
   */
  /**
   * **The iOS outcome a developer meets most.**
   *
   * The socket declines most edits, so `FAST_MISS` is the ordinary iOS result: the fast leg refuses by
   * name and `HotReloadService.run` launches the phase-2 full reload off `iosFastMissed`. It is neither
   * green (nothing applied here) nor stale (nothing was even attempted on the device). Classified as
   * silence it would become `ok = false` + `nothingApplied`, i.e. the `nothing_applied` verdict in
   * [ReloadOutcome] and in the HTTP/MCP bridge, on a save whose edit the very next invocation puts on
   * screen, and `mergeIosFallback` would then render the successful phase-2 reload as
   * `iOS reloaded (full reload), but another leg FAILED: …`.
   *
   * The merge is asserted too, because the phase-1 verdict is not what the developer reads; the merged
   * one is.
   */
  @Test fun `an iOS fast miss decides identically — and the merged verdict stays green`() {
    val reason = "the app has already warm-restarted onto a delivered framework (0x117780d0@hotswanreload84)"
    val prose = fromProse(
      "hotswan-ios: markers=1",
      "hotswan-ios: note — no reload delta was used ($reason).",
      "hotswan-ios: instant reload unavailable — the full reload will run next.",
      androidInvolved = false,
      iosInvolved = true,
    )
    val receipt = fromReceipt(
      leg(
        leg = "ios", outcome = "FAST_MISS", module = ":app:shared",
        task = ":app:shared:hotswanReloadIosSimulatorArm64Fast", message = reason,
      ),
    )
    assertSameDecision("ios fast miss", prose, receipt)
    assertTrue("the fast leg refusing is what ARMS phase 2 — it must survive on both", receipt.iosFastMissed)
    assertTrue("a named refusal that hands off is not a failure", receipt.ok)
    assertFalse("the edit lands in phase 2; `nothing_applied` would be a false red", receipt.nothingApplied)

    // What the developer actually reads: phase 1 merged with a successful phase-2 full reload.
    val full = HotReloadService.Result(ok = true, reloadedCount = 0, message = "reloaded (iOS framework)")
    for ((channel, phase1) in listOf("prose" to prose, "receipt" to receipt)) {
      val merged = mergeIosFallback(phase1, full)
      assertTrue("$channel — a successful fallback must not read as a failed leg", merged.ok)
      assertEquals("$channel — merged message", "reloaded (iOS via full reload)", merged.message)
      assertFalse("$channel — nothing is partial about a full reload that worked", merged.partial)
    }
  }

  /**
   * **An accepted push that installed nothing is not green, on either channel.**
   *
   * `hotswan-ios: reloaded … instantly (0 update(s))` means the push was accepted and installed nothing,
   * i.e. the edit is not on screen. The prose channel answers `ok = false` + `nothingApplied`, and the
   * receipt reader must too, never `reloaded (iOS instant reload (0 update(s)))`.
   */
  @Test fun `an accepted push that installed nothing is a red on both channels`() {
    val prose = fromProse(
      "hotswan-ios: markers=1",
      "hotswan-ios: reloaded base instantly (0 update(s), no rebuild needed)",
      androidInvolved = false,
      iosInvolved = true,
    )
    val receipt = fromReceipt(
      leg(leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 0),
    )
    assertSameDecision("ios instant, zero installed", prose, receipt)
    assertFalse("an accepted push that installed nothing is not a success", receipt.ok)
    assertTrue(receipt.nothingApplied)
    // …and the ordinary case is untouched.
    val applied = fromReceipt(
      leg(leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 1),
    )
    assertTrue(applied.ok)
    assertEquals("reloaded (iOS instant reload (1 update(s)))", applied.message)
  }

  /**
   * **The iOS socket arm reports what the app's composition did with the push, and the two channels
   * must still decide identically.**
   *
   * The device's render confirm answers three things this reader can see: `reachedScreen` (its tri-state
   * verdict), `renderedClasses` (how many accepted updates the composition provably re-ran) and, on the
   * prose side, a `hotswan-ios: note` line. This scenario makes the field a parity subject rather than a
   * field the writer emits and no test exercises: the per-scenario comparison is the only thing that
   * catches a field the two hand-maintained copies disagree about.
   *
   * The two states that matter to the reader:
   *  - a push whose composition never re-ran (`reachedScreen: false`) is stale on the receipt, exactly as
   *    the prose channel's `not-rendered` line makes it stale on the Android leg;
   *  - a fully re-run push is green, and `renderedClasses` rides along without changing the message:
   *    the reload line's wording is a separate, deliberate decision (see the message-delta test below),
   *    so a new fact may not silently rewrite it.
   */
  @Test fun `the iOS render verdict decides the same on both channels`() {
    // Both channels run: the prose channel (the default) must not read the verdict as a neutral note and
    // stay green.
    val notRerun = "the app installed 1 update(s) and its composition did NOT re-run any of them within 1500ms, " +
      "so your edit is not on screen"
    assertSameIosSuccessDecision(
      "not re-run",
      fromProse(
        "hotswan-ios: markers=1",
        "hotswan-ios: reloaded base instantly (1 update(s), no rebuild needed)",
        "hotswan-ios: render check — $notRerun",
        androidInvolved = false,
        iosInvolved = true,
      ),
      fromReceipt(
        leg(
          leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 1,
          reachedScreen = "false", renderedClasses = "0", renderCaveat = "\"$notRerun\"",
        ),
      ),
    )
    val unanswered = "the update(s) were installed, but the app did not answer the render confirm"
    assertSameIosSuccessDecision(
      "unanswered",
      fromProse(
        "hotswan-ios: markers=1",
        "hotswan-ios: reloaded base instantly (1 update(s), no rebuild needed)",
        "hotswan-ios: render check — $unanswered",
        androidInvolved = false,
        iosInvolved = true,
      ),
      fromReceipt(
        leg(
          leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 1,
          renderCaveat = "\"$unanswered\"",
        ),
      ),
    )
    assertSameIosSuccessDecision(
      "re-ran everything",
      fromProse(
        "hotswan-ios: markers=1",
        "hotswan-ios: reloaded base instantly (1 update(s), no rebuild needed)",
        "hotswan-ios: note — the app's composition re-ran the new body for all 1 installed update(s)",
        androidInvolved = false,
        iosInvolved = true,
      ),
      fromReceipt(
        leg(
          leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 1,
          reachedScreen = "true", renderedClasses = "1",
        ),
      ),
    )

    val notRendered = fromReceipt(
      leg(
        leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t",
        pushed = 1, accepted = 1, reachedScreen = "false", renderedClasses = "0",
      ),
    )
    assertTrue(
      "a push whose composition never re-ran is a PARTIAL, never a clean green — the same verdict the " +
        "Android leg's `not-rendered` line already produces",
      notRendered.partial,
    )
    assertFalse("…and it is not reported as a plain reload", notRendered.message == "reloaded (iOS instant reload (1 update(s)))")

    val rendered = fromReceipt(
      leg(
        leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t",
        pushed = 1, accepted = 1, reachedScreen = "true", renderedClasses = "1",
      ),
    )
    assertTrue(rendered.ok)
    assertEquals(
      "the rendered fact may not rewrite the reload line by accident",
      "reloaded (iOS instant reload (1 update(s)))",
      rendered.message,
    )

    // …and a leg that measured nothing renders exactly as a leg without the field.
    val unmeasured = fromReceipt(
      leg(leg = "ios", outcome = "INSTANT", module = ":app:shared", task = ":t", pushed = 1, accepted = 1),
    )
    assertTrue(unmeasured.ok)
    assertEquals("reloaded (iOS instant reload (1 update(s)))", unmeasured.message)
  }

  @Test fun `the message deltas are exactly these and no others`() {
    assertEquals(
      "reloaded (7 class(es)) — partial: :app (android): skipped 2 R-referencing class(es)",
      fromReceipt(
        leg(outcome = "PARTIAL", pushed = 7, accepted = 7, declined = 2, message = "skipped 2 R-referencing class(es)"),
      ).message,
    )
    assertEquals(
      "reloaded (7 class(es)) — partial: skipped 2 R-referencing class(es)",
      fromProse(
        CAPABILITY,
        "hotReload: applied — reloadedCount=7 leg=android",
        "hotReload: partial — skipped 2 R-referencing class(es)",
      ).message,
    )

    assertEquals(
      "nothing applied — :app (android) did NOT reach the screen: reinstall for: com.x.Foo",
      fromReceipt(leg(outcome = "NOTHING_APPLIED", message = "reinstall for: com.x.Foo")).message,
    )
    assertEquals(
      "nothing applied — reinstall for: com.x.Foo",
      fromProse(CAPABILITY, "hotReload: nothing-applied — reinstall for: com.x.Foo").message,
    )

    // The iOS fast miss: same decision on both channels (asserted above), deliberately different words.
    // The receipt is the only channel that carries why the fast leg refused, and a refusal that cannot
    // name itself is a defect, so the receipt spends it, while the prose channel can only report the
    // count it has.
    assertEquals(
      "the iOS instant reload did not apply — :app:shared (ios): no eligible declaration changed",
      fromReceipt(
        leg(
          leg = "ios", outcome = "FAST_MISS", module = ":app:shared",
          task = ":app:shared:hotswanReloadIosSimulatorArm64Fast",
          message = "no eligible declaration changed",
        ),
      ).message,
    )
    assertEquals(
      "reloaded (0 class(es))",
      fromProse(
        "hotswan-ios: markers=1",
        "hotswan-ios: instant reload unavailable — the full reload will run next.",
        androidInvolved = false,
        iosInvolved = true,
      ).message,
    )

    // The one delta that is not an improvement: for a comment-only edit the prose explains itself and
    // the receipt reports the bare count. Both are ok=true with 0 classes, so nothing branches on it.
    assertEquals("reloaded (0 class(es))", fromReceipt(leg(outcome = "NO_CLASSES")).message)
    assertTrue(
      fromProse(CAPABILITY, "hotReload: no-classes — nothing to do").message
        .startsWith("no changed classes to push"),
    )
  }

  // ── the cross-module mirror: this test's JSON must be the writer's JSON ─────────────────────────

  /**
   * `:plugin` cannot depend on `:interpreter-compiler-gradle`, so the receipt schema exists twice: once
   * in the reader, once in the writer. Everything above would pass just as happily against a JSON shape
   * the writer never emits, so read the writer's source and pin that it emits exactly the keys this
   * reader reads, and the outcome tokens this test names.
   */
  @Test fun `the Gradle-side writer emits exactly the keys and tokens the IDE reads`() {
    val writer = writerSource()
    for (key in READER_KEYS) {
      assertTrue("the writer must emit the `$key` field the reader parses", writer.contains("\\\"$key\\\""))
    }
    for (token in OUTCOME_TOKENS) {
      assertTrue("the writer must be able to emit the `$token` outcome", writer.contains(token))
    }
    // The path and schema are constants on both sides; a drift in either silently disables the feature.
    assertTrue(
      "the writer must target the path the reader reads",
      writer.contains("\"${ReloadReceiptContract.RELATIVE_PATH}\""),
    )
    assertTrue(
      "the writer must emit the schema the reader accepts",
      writer.contains("const val SCHEMA: Int = ${ReloadReceiptContract.SCHEMA}"),
    )
  }

  /**
   * The receipt must never become a declared Gradle task output.
   *
   * It is written to the root project's `build/` by tasks that usually live in a subproject, several
   * tasks contribute to the one file, and declaring it would enrol it in Gradle's stale-output cleanup,
   * which would wipe the receipt at the start of the very build about to write it. `HotswanSideEffectOutputsTest`
   * keeps `op-stream-baseline.json` undeclared for exactly the third reason.
   */
  @Test fun `the receipt is never declared as a task output`() {
    for (source in listOf(writerSource(), taskSource("HotReloadTask.kt"), taskSource("HotReloadIosTask.kt"))) {
      for (declaration in listOf("@get:OutputFile", "@get:OutputDirectory", "outputs.file(", "outputs.dir(")) {
        val at = source.indexOf(declaration)
        if (at < 0) continue
        val window = source.substring(at, minOf(source.length, at + 400))
        assertTrue(
          "the reload receipt must stay an undeclared side effect. Offending declaration:\n$window",
          !window.contains("reload-receipt") && !window.contains("RELATIVE_PATH"),
        )
      }
    }
  }

  private companion object {
    const val CAPABILITY = "hotReload: markers=1"

    /** Every field `parseReloadReceipt` reads, root + leg. */
    val READER_KEYS = listOf(
      "schema", "invocationId", "exitCode", "startedAtMs", "finishedAtMs", "legs",
      "leg", "outcome", "module", "task", "pushedClasses", "acceptedClasses", "declinedClasses",
      "revertedPrevious", "reachedScreen", "renderedClasses", "message", "failure",
    )

    val OUTCOME_TOKENS = listOf(
      "APPLIED", "NOTHING_APPLIED", "PARTIAL", "NO_CLASSES", "DELIVERED", "UNCONSUMED",
      "INSTANT", "FAST_MISS", "RESTART_REQUIRED", "FAILED", "UNRECOGNIZED", "UNKNOWN",
    )

    private const val GRADLE_SRC =
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle"

    /** Walk up from the working dir: Gradle runs tests in the project dir, an IDE may use the root. */
    fun repoFile(relative: String): File {
      var dir: File? = File(System.getProperty("user.dir")).absoluteFile
      while (dir != null) {
        File(dir, relative).takeIf { it.isFile }?.let { return it }
        dir = dir.parentFile
      }
      throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }

    fun writerSource(): String = repoFile("$GRADLE_SRC/ReloadReceiptWriter.kt").readText().also {
      assertNotNull("a skipped mirror check is indistinguishable from a passing one", it)
      assertTrue("the writer source must be non-trivial", it.length > 1000)
    }

    fun taskSource(name: String): String = repoFile("$GRADLE_SRC/$name").readText()
  }
}
