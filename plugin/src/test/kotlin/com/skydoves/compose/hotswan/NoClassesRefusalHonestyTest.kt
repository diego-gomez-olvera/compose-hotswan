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
import org.junit.Test

/**
 * A `no-classes` result must never claim "the app is unchanged" when the gather was empty only
 * because refused classes were thinned out of it.
 *
 * The refusal memo stops re-sending classes this app process already refused, so a duplicate save
 * where only those classes remain is a `no-classes` outcome rather than a `nothing applied` error.
 * Summarising it as `…; the app is unchanged` would trade a false red for a false green: the pusher's
 * own sentence says those classes are not in the app and prescribes rebuild + reinstall, so it must
 * reach the user.
 *
 * The clause is a duplicated literal: `:plugin` cannot depend on `:interpreter-compiler-gradle`, so the
 * last test here pins the IDE's copy against the Gradle task read off disk, the same way
 * `IosGradleFailureReasonTest` pins the `hotswan-ios:` heads.
 */
class NoClassesRefusalHonestyTest {

  // The production entry point, not the leaf: `composeReloadResult` is what the reload path calls, and
  // for an Android-only session it dispatches to `parseReloadOutcome`, which builds the `no-classes`
  // summary. Driving the dispatcher means a future re-route cannot leave this pin passing while the
  // user sees a different sentence.
  private fun parse(output: String) = composeReloadResult(
    output,
    exit = 0,
    why = "",
    multiLeg = false,
    iosInvolved = false,
    androidInvolved = true,
    desktopInvolved = false,
  )

  private val benign =
    "hotReload: no-classes — nothing to do: the running app already holds all 12 class(es) this push " +
      "would have carried (byte-identical, and confirmed delivered to THIS app process), so there was " +
      "no edit left to send"

  private val withRefusal =
    "hotReload: no-classes — nothing to do: 66 class(es) are unchanged since this app process refused " +
      "them, so re-sending them could only earn the same refusal (rebuild + reinstall to apply those)"

  @Test fun `a genuinely unchanged app still gets the benign sentence`() {
    val r = parse(benign)
    assertTrue("nothing failed", r.ok)
    assertEquals(0, r.reloadedCount)
    assertTrue(
      "the benign case is the one sentence that may claim this, and it must keep claiming it: ${r.message}",
      r.message.contains("the app is unchanged"),
    )
  }

  @Test fun `a refusal-thinned gather must not be summarised as unchanged`() {
    val r = parse(withRefusal)
    // Still not a failure: nothing went wrong on this save, and re-raising a warning on every no-op
    // save is the per-save noise the refusal memo exists to avoid.
    assertTrue("a no-op is not a failure", r.ok)
    assertFalse("…and not a partial either — that would be the old per-save WARN back", r.partial)
    assertEquals(0, r.reloadedCount)
    // …but the app does not hold those 66 classes, so this claim would be false.
    assertFalse(
      "`the app is unchanged` is false when classes were refused: ${r.message}",
      r.message.contains("the app is unchanged"),
    )
    // The pusher's own sentence is the honest one, so it survives to the user, remedy included.
    assertTrue("the count must survive: ${r.message}", r.message.contains("66 class(es)"))
    assertTrue(
      "the remedy must survive, or the user is told a problem with no action: ${r.message}",
      r.message.contains("rebuild + reinstall"),
    )
  }

  @Test fun `a mixed no-classes line keeps both clauses`() {
    val r = parse("$benign; and 66 class(es) are unchanged since this app process refused them, so " +
      "re-sending them could only earn the same refusal (rebuild + reinstall to apply those)")
    assertTrue(r.ok)
    assertFalse("the refusal clause wins over the benign claim", r.message.contains("the app is unchanged"))
    assertTrue("…without losing what WAS accounted for", r.message.contains("already holds all 12"))
    assertTrue(r.message.contains("66 class(es)"))
  }

  @Test fun `a WITHHELD push still outranks both — the edit never left the machine`() {
    // Ordering guard: `withheld` means the pusher refused to send at all, which is `ok = false`. The
    // refusal branch must not intercept it.
    val r = parse(
      "hotReload: no-classes — nothing to do: 3 class(es) are unchanged since this app process refused " +
        "them\nhotReload: withheld — a lambda whose owner was declined",
    )
    assertFalse("withheld is a genuine red", r.ok)
    assertTrue(r.message.contains("WITHHELD"))
  }

  @Test fun `a note naming skipped modules survives the benign sentence`() {
    val r = parse(
      "$benign; hot reload is OFF for :analytics (variant API closed): this build configured them before the " +
        "module HotSwan is applied to, so an edit there compiles but never reaches the app",
    )
    assertTrue(r.ok)
    assertTrue("the benign claim still holds: ${r.message}", r.message.contains("the app is unchanged"))
    assertTrue("…and the skipped module is named: ${r.message}", r.message.contains("hot reload is OFF for :analytics"))
    assertTrue(r.message.contains("never reaches the app"))
  }

  @Test fun `the skipped-module clause matches the Gradle task's emitted text (cross-module drift pin)`() {
    val code = HotReloadTaskSourceForRefusalPin.read()
    assertTrue(
      "`${HotReloadOutcomeMarkers.LATE_MODULES_PHRASE}` is not LateModulesNote.LATE_MODULES_PHRASE any more. Update BOTH copies.",
      code.contains("const val LATE_MODULES_PHRASE: String = \"${HotReloadOutcomeMarkers.LATE_MODULES_PHRASE}\""),
    )
  }

  @Test fun `the refusal clause matches the Gradle task's emitted text (cross-module drift pin)`() {
    // `:plugin` cannot depend on `:interpreter-compiler-gradle`, so the clause is duplicated. If the
    // pusher rewords it and this copy is not updated, the IDE silently goes back to the false green,
    // and nothing else would fail on it.
    val code = HotReloadTaskSourceForRefusalPin.read()
    assertTrue(
      "`${HotReloadOutcomeMarkers.NO_CLASSES_REFUSAL_PHRASE}` no longer occurs in HotReloadTask.kt — " +
        "the pusher's wording drifted and the IDE would go back to claiming `the app is unchanged`. " +
        "Update BOTH copies.",
      code.contains(HotReloadOutcomeMarkers.NO_CLASSES_REFUSAL_PHRASE),
    )
    // …and it must be the clause the empty-gather line uses, not some unrelated occurrence.
    val builder = code.substringAfter("fun noClassesAlreadyDelivered(alreadyOnDevice: Int")
      .substringBefore("\n  }")
    assertTrue(
      "the phrase must live in `noClassesAlreadyDelivered`, which is the line the IDE parses",
      builder.contains(HotReloadOutcomeMarkers.NO_CLASSES_REFUSAL_PHRASE),
    )
  }
}

private object HotReloadTaskSourceForRefusalPin {

  private const val REL: String =
    "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/" +
      "gradle/HotReloadTask.kt"

  fun read(): String {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      java.io.File(dir, REL).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError(
      "HotReloadTask.kt not found from user.dir=${System.getProperty("user.dir")} — the cross-module " +
        "clause pin cannot run, and an unrunnable pin is a false green.",
    )
  }
}
