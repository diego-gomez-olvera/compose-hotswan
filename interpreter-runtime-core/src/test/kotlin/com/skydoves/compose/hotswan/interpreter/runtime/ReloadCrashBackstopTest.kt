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
package com.skydoves.compose.hotswan.interpreter.runtime

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the reactive reload-attributed crash backstop:
 *  - a reload-attributed `NoSuchMethodError` inside the post-reload window
 *    degrades and latches a clean `RestartRequired` (not fatal),
 *  - a non-reload exception is never attributed (passes through unchanged),
 *  - a reload-attributed error outside the window passes through unchanged,
 *  - the loop guard stops masking after a recurring same-reload failure and
 *    rethrows (an honest fatal) with a "revert / full rebuild" reason.
 */
class ReloadCrashBackstopTest {

  @Before fun setUp() = ReloadCrashBackstop.resetForTest()

  @After fun tearDown() = ReloadCrashBackstop.resetForTest()

  @Test fun `no window until a reload is applied`() {
    assertFalse("no reload yet → not in window", ReloadCrashBackstop.inPostReloadWindow())
    ReloadCrashBackstop.markReloadApplied()
    assertTrue("just-applied reload → in window", ReloadCrashBackstop.inPostReloadWindow())
  }

  @Test fun `NoSuchMethodError is reload-attributable and wrapped too, RuntimeException is not`() {
    assertTrue(ReloadCrashBackstop.isReloadAttributable(NoSuchMethodError("getX-0d7_KjU()J")))
    assertTrue(ReloadCrashBackstop.isReloadAttributable(NoSuchMethodException("getX")))
    assertTrue(ReloadCrashBackstop.isReloadAttributable(NoSuchFieldError("Y")))
    assertTrue(
      "wrapped resolve failure must still be attributed",
      ReloadCrashBackstop.isReloadAttributable(
        RuntimeException("draw failed", NoSuchMethodError("getNebulaViolet-0d7_KjU()J")),
      ),
    )
    assertFalse(
      "an ordinary app NPE is NOT reload-attributable",
      ReloadCrashBackstop.isReloadAttributable(NullPointerException("user bug")),
    )
    assertFalse(ReloadCrashBackstop.isReloadAttributable(null))
  }

  /**
   * An interpreted `CHECKCAST` failing in `StackInterpreter.step` (for example
   * `java.lang.Integer cannot be cast to kotlin/jvm/functions/Function2`) must be attributed, or
   * `latchCompositionSchemaChange` never arms, no clean relaunch is offered, and the screen stays
   * broken under a log that reads `reload applied`. A CCE thrown inside the interpreter is HotSwan's
   * own failure by construction: it can only come from our interpreted cast arm or an internal `as`.
   */
  @Test fun `a ClassCastException minted inside the interpreter is reload-attributable`() {
    assertTrue(
      "our own interpreted CHECKCAST failing is a HotSwan failure, not the app's",
      ReloadCrashBackstop.isReloadAttributable(cceThrownAt("com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter")),
    )
    assertTrue(
      "…and still attributed when Compose/ART wraps it",
      ReloadCrashBackstop.isReloadAttributable(
        RuntimeException(
          "composition failed",
          cceThrownAt("com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter"),
        ),
      ),
    )
  }

  @Test fun `a ClassCastException from the app itself is NOT reload-attributable`() {
    // The zero-false-positive gate. A user `as` failing inside an interpreted body keeps its own
    // frame on top (every interpreter frame is merely below it on the stack) and must never arm a
    // restart.
    assertFalse(
      ReloadCrashBackstop.isReloadAttributable(cceThrownAt("com.example.app.HomeScreenKt")),
    )
    assertFalse(
      "a non-cast throwable minted in our package (e.g. the NPE for a call on a null receiver) is " +
        "the app's bug and stays unattributed",
      ReloadCrashBackstop.isReloadAttributable(
        NullPointerException("invoke Foo.bar()V on null receiver").also {
          it.stackTrace = arrayOf(
            StackTraceElement("com.skydoves.compose.hotswan.interpreter.runtime.StackInterpreter", "step", "StackInterpreter.kt", 1232),
          )
        },
      ),
    )
  }

  /** A [ClassCastException] whose recorded throw site is [className]: what `fillInStackTrace` leaves. */
  private fun cceThrownAt(className: String): ClassCastException =
    ClassCastException("java.lang.Integer cannot be cast to kotlin/jvm/functions/Function2").also {
      it.stackTrace = arrayOf(
        StackTraceElement(className, "step", "StackInterpreter.kt", 1232),
        StackTraceElement("androidx.compose.runtime.internal.ComposableLambdaImpl", "invoke", "ComposableLambda.kt", 131),
      )
    }

  @Test fun `reload-attributed failure in window degrades and latches a clean RestartRequired`() {
    ReloadCrashBackstop.markReloadApplied()
    val degrade = ReloadCrashBackstop.onReloadAttributedFailure(
      "io/example/TimetableThemeColors",
      "getNebulaViolet-0d7_KjU()J",
      NoSuchMethodError("not found"),
    )
    assertTrue("first reload-attributed failure → degrade this slot (NOT FATAL)", degrade)
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull("a clean RestartRequired reason must be latched", reason)
    assertTrue(
      "the surfaced reason must be honest + name the member, and say who restarts the app",
      reason!!.contains("TimetableThemeColors") &&
        reason.contains("getNebulaViolet-0d7_KjU") &&
        reason.contains("has to restart (${ReloadCrashBackstop.RESTART_HOW})"),
    )
    assertNull("the latch is one-shot (consumed)", ReloadCrashBackstop.consumeLatchedRestartReason())
  }

  /**
   * Every latched reason is written while the app is still running, and the IDE restarts only an
   * Android app, only when the next reload reads the latch, so no reason may say a restart already
   * happened.
   */
  @Test fun `no latched reason says the app restarted - each is written while the app still runs`() {
    val claimsRestart = Regex("(?i)app restarted|was restarted|restart did not help")
    ReloadCrashBackstop.markReloadApplied()
    ReloadCrashBackstop.onReloadAttributedFailure("io/example/A", "m()V", NoSuchMethodError("x"))
    val attributed = ReloadCrashBackstop.consumeLatchedRestartReason()!!
    ReloadCrashBackstop.latchCompositionSchemaChange("IllegalStateException", "a detail")
    val schema = ReloadCrashBackstop.consumeLatchedRestartReason()!!
    ReloadCrashBackstop.markReloadApplied()
    repeat(40) { ReloadCrashBackstop.onReloadAttributedFailure("io/example/B", "m()V", NoSuchMethodError("x")) }
    val loopGuard = ReloadCrashBackstop.consumeLatchedRestartReason()!!

    for (reason in listOf(attributed, schema, loopGuard)) assertFalse(reason, claimsRestart.containsMatchIn(reason))
    for (reason in listOf(attributed, schema)) assertTrue(reason, reason.contains(ReloadCrashBackstop.RESTART_HOW))
    assertTrue(loopGuard, loopGuard.contains("kept failing to resolve"))
  }

  @Test fun `loop-guard rethrows after a recurring same-reload failure (honest FATAL)`() {
    ReloadCrashBackstop.markReloadApplied()
    var lastDegrade = true
    repeat(40) {
      lastDegrade = ReloadCrashBackstop.onReloadAttributedFailure(
        "io/example/Theme",
        "getAccent-0d7_KjU()J",
        NoSuchMethodError("still not found"),
      )
    }
    assertFalse(
      "after the loop-guard cap the backstop stops masking → caller must rethrow (FATAL)",
      lastDegrade,
    )
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull(reason)
    assertTrue(
      "the loop-guard reason must tell the user to revert / full-rebuild",
      reason!!.contains("Revert the change") || reason.contains("full rebuild"),
    )
  }

  @Test fun `a fresh reload epoch resets the loop-guard`() {
    ReloadCrashBackstop.markReloadApplied()
    repeat(40) {
      ReloadCrashBackstop.onReloadAttributedFailure("A", "m()V", NoSuchMethodError("x"))
    }
    assertFalse(
      "loop-guard tripped on the old epoch",
      ReloadCrashBackstop.onReloadAttributedFailure("A", "m()V", NoSuchMethodError("x")),
    )
    // A new successfully-applied reload opens a new epoch → masking resumes.
    ReloadCrashBackstop.markReloadApplied()
    assertTrue(
      "new epoch → the backstop masks again (first failure of the new reload)",
      ReloadCrashBackstop.onReloadAttributedFailure("A", "m()V", NoSuchMethodError("x")),
    )
  }

  @Test fun `latch survives epoch advance until consumed (server reads it on next reload)`() {
    ReloadCrashBackstop.markReloadApplied()
    ReloadCrashBackstop.onReloadAttributedFailure("A", "m()V", NoSuchMethodError("x"))
    // The next reload request arrives; markReloadApplied is not called before
    // the server consumes the latch (handleReload reads it at the very top).
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull("the pending restart reason must still be readable by the next handleReload", reason)
  }

  // ---- composition-side schema-change latch (getCaughtLiveEditErrors → finishReloadSettle) ----

  /**
   * The reason must name what threw, state the derived account (or admit there is none), and keep
   * the actionable remedy. It must never guess a signature change or DI: an error in this family can
   * just as well be a renamed `ComposableSingletons$…lambda$…` field. The derivation itself is
   * pinned in `CompositionFailureAttributionTest`.
   */
  @Test fun `latchCompositionSchemaChange latches a clean RestartRequired naming the class + rebuild guidance`() {
    ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.NoSuchMethodError")
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull("a composition-side schema change must latch a RestartRequired reason", reason)
    assertTrue(
      "the reason must name the caught class and tell the user to rebuild + reinstall",
      reason!!.contains("java.lang.NoSuchMethodError") && reason.contains("rebuild + reinstall"),
    )
    assertTrue(
      "with no derived detail the reason must ADMIT the cause is undetermined, never guess DI/a signature",
      reason.contains("could not determine") &&
        !reason.contains("dependency-injection") &&
        !reason.contains("signature changed"),
    )
    assertNull("the latch is one-shot (consumed)", ReloadCrashBackstop.consumeLatchedRestartReason())
  }

  @Test fun `a pending dispatch-path latch is not overwritten by a later composition latch (no double reason)`() {
    ReloadCrashBackstop.markReloadApplied()
    ReloadCrashBackstop.onReloadAttributedFailure("io/example/Theme", "getX-0d7_KjU()J", NoSuchMethodError("x"))
    // A composition-side error also surfaces in the same window; compareAndSet keeps the first
    // (dispatch) reason; the outcome (a single clean restart) is identical either way.
    ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.NoSuchMethodError")
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull(reason)
    assertTrue(
      "the earlier dispatch-path latch wins (names the member)",
      reason!!.contains("getX-0d7_KjU"),
    )
  }

  @Test fun `composition latch is readable by the next handleReload (survives until consumed)`() {
    ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.NoSuchMethodError")
    // No markReloadApplied in between: the server reads the latch at the top of the next reload.
    assertNotNull(
      "the composition-side restart reason must persist for the next handleReload",
      ReloadCrashBackstop.consumeLatchedRestartReason(),
    )
  }

  @Test fun `window closes after the attribution period`() {
    // The window is closed when no reload was applied, and (separately) the
    // time-bounded check rejects a stale stamp. Without clock injection only
    // the no-reload branch can be asserted deterministically here; the time
    // bound is not covered by this test.
    assertEquals(false, ReloadCrashBackstop.inPostReloadWindow())
  }

  // ── Degrading inside a composition is the more dangerous answer ─────────────────────────────────
  //
  // The degrade keeps ordinary code alive for a frame, which is this backstop's whole reason to
  // exist. In a @Composable it does the opposite: the body carries on with a defaulted value, takes
  // a different branch, and emits a different number of groups than the slot table holds. Compose
  // treats that as an immediate runtime error (a start/end imbalance, never routed to the recompose
  // error boundary), so nothing latches, nothing settles, and the process dies naming no edit and
  // no file.

  @Test fun `a Composable frame RETHROWS instead of degrading, and still latches the reason`() {
    ReloadCrashBackstop.markReloadApplied()
    val degrade = ReloadCrashBackstop.onReloadAttributedFailure(
      "app/nav/ComposableSingletons\$ExampleNavHostKt",
      "lambda_172(Landroidx/compose/runtime/Composer;I)V",
      ClassCastException("ComposableLambdaImpl cannot be cast to MutableState"),
    )
    assertFalse(
      "a @Composable frame must RETHROW — degrading it produces an unrecoverable start/end imbalance",
      degrade,
    )
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()
    assertNotNull("rethrowing must not lose the reason — the settle still reports it", reason)
    assertTrue("the reason names the member", reason!!.contains("ExampleNavHostKt"))
  }

  @Test fun `a NON-Composable frame still degrades — the backstop's original job is untouched`() {
    // The rethrow is scoped to composable frames by descriptor; widening it would turn every
    // ordinary reload-attributed resolve failure into a fatal crash, which this backstop exists to
    // prevent.
    ReloadCrashBackstop.markReloadApplied()
    val degrade = ReloadCrashBackstop.onReloadAttributedFailure(
      "io/example/Repo",
      "fetch(Ljava/lang/String;)V",
      NoSuchMethodError("not found"),
    )
    assertTrue("a plain frame still degrades", degrade)
  }

  @Test fun `the composable test reads the descriptor, not the name`() {
    // A method merely called "compose" is not a composable; a `Composer` parameter is what makes one.
    ReloadCrashBackstop.markReloadApplied()
    assertTrue(
      "no Composer parameter ⇒ ordinary degrade",
      ReloadCrashBackstop.onReloadAttributedFailure(
        "io/example/Composer\$Helper",
        "composeSomething(Ljava/lang/String;)V",
        NoSuchMethodError("x"),
      ),
    )
  }
}
