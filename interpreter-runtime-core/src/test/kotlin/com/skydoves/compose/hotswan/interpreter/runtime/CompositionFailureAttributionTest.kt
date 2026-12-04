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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The restart message must be derived from the caught error, never guessed.
 *
 * Describing every caught `NoSuchMethodError` and kin as "a reloaded class's constructor or method signature
 * changed ... (e.g. a generated DI factory's `create(...)`)" is wrong whenever the real cause is something else,
 * such as a renamed `ComposableSingletons$<File>Kt.lambda$<key>` field (no signature, no DI).
 *
 * These tests drive the same seam production drives: a stand-in `RecomposerErrorInfo` through
 * [RecomposerInvalidator.toCaughtLiveEditError] (what `HotSwanV2Server`'s settle path calls), then
 * [ReloadCrashBackstop.latchCompositionSchemaChange] with the derived detail, then
 * [ReloadCrashBackstop.consumeLatchedRestartReason], the string the user actually reads.
 */
class CompositionFailureAttributionTest {

  @Before fun setUp() = ReloadCrashBackstop.resetForTest()

  @After fun tearDown() = ReloadCrashBackstop.resetForTest()

  /** Stand-in for Compose's `RecomposerErrorInfo`: the same reflective surface the runtime reads. */
  @Suppress("unused")
  class FakeErrorInfo(private val cause: Throwable?, private val recoverable: Boolean = false) {
    fun getCause(): Throwable? = cause
    fun getRecoverable(): Boolean = recoverable
  }

  /** The production path, end to end: caught error, derived detail, the latched restart reason. */
  private fun reasonFor(cause: Throwable): String {
    val caught = RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(cause))
    assertTrue("fixture must be reload-attributable or the settle path never latches", caught.reloadAttributable)
    ReloadCrashBackstop.latchCompositionSchemaChange(caught.exceptionClass, caught.detail)
    return ReloadCrashBackstop.consumeLatchedRestartReason()
      ?: throw AssertionError("the composition path must latch a restart reason")
  }

  private fun withFrames(t: Throwable, vararg frames: StackTraceElement): Throwable =
    t.apply { stackTrace = arrayOf(*frames) }

  private fun frame(cls: String, method: String) = StackTraceElement(cls, method, "X.kt", 1)

  // ---- 1. a moved ComposableSingletons lambda field ----

  @Test fun `a renamed ComposableSingletons field is named, and NOT called a DI factory`() {
    val art = NoSuchFieldError(
      "No static field lambda\$632521759 of type Lkotlin/jvm/functions/Function2; in class " +
        "Lcom/example/app/feature/home/ComposableSingletons\$ExampleHomeKt; or its superclasses",
    )
    val reason = reasonFor(
      withFrames(art, frame("com.example.app.feature.home.ExampleHomeKt", "ExampleHome")),
    )
    assertTrue(
      "the VM's own unresolved member must appear in the reason: $reason",
      reason.contains("com.example.app.feature.home.ComposableSingletons\$ExampleHomeKt.lambda\$632521759"),
    )
    assertTrue("the observed frame must appear: $reason", reason.contains("ExampleHomeKt.ExampleHome"))
    assertTrue("the derivable classification must be stated: $reason", reason.contains("Compose lambda singleton"))
    assertFalse("the DI-factory guess must be gone: $reason", reason.contains("dependency-injection"))
    assertFalse("Metro must not be named for a field rename: $reason", reason.contains("Metro"))
    assertFalse(
      "a field rename is NOT a signature change — that claim must be gone: $reason",
      reason.contains("signature changed"),
    )
  }

  // ---- 2. a genuine generated-DI failure still gets its (evidenced) classification ----

  @Test fun `a real generated DI factory frame is classified from the OBSERVED frame`() {
    val err = NoSuchMethodError("com.example.HomeViewModel_Factory.create(Ldagger/Lazy;)Lcom/example/HomeViewModel;")
    val reason = reasonFor(
      withFrames(
        err,
        frame("com.example.HomeViewModel_Factory", "create"),
        frame("com.example.HomeScreenKt", "HomeScreen"),
      ),
    )
    assertTrue("the member must be named: $reason", reason.contains("com.example.HomeViewModel_Factory.create"))
    assertTrue("evidenced classification: $reason", reason.contains("generated dependency-injection code"))
    assertFalse("it is not a Compose lambda singleton: $reason", reason.contains("Compose lambda singleton"))
  }

  // ---- 3. when nothing is derivable, say so; never fall back to a story ----

  @Test fun `an unparseable message with no application frame reports the cause as undetermined`() {
    val err = withFrames(
      IncompatibleClassChangeError(),
      frame("androidx.compose.runtime.ComposerImpl", "recompose"),
      frame("java.lang.reflect.Method", "invoke"),
    )
    val reason = reasonFor(err)
    assertTrue("the throwable class is still named: $reason", reason.contains("java.lang.IncompatibleClassChangeError"))
    assertTrue(
      "with no message and no app frame the reason must admit it does not know: $reason",
      reason.contains("could not determine") || reason.contains("no detail message"),
    )
    assertFalse("no invented cause: $reason", reason.contains("dependency-injection"))
    assertFalse("no invented cause: $reason", reason.contains("Compose lambda singleton"))
    assertFalse("no invented cause: $reason", reason.contains("signature changed"))
  }

  // ---- 4. the chain is walked: the root resolve failure's message is what gets quoted ----

  @Test fun `a wrapped resolve failure quotes the ROOT cause's member, not the wrapper's message`() {
    val root = withFrames(
      NoSuchFieldError("No static field lambda\$77 of type Lkotlin/Unit; in class Lcom/app/ComposableSingletons\$AKt;"),
      frame("com.app.AKt", "Screen"),
    )
    val wrapped = RuntimeException("recompose failed", IllegalStateException("draw", root))
    val reason = reasonFor(wrapped)
    assertTrue("the ROOT member must be quoted: $reason", reason.contains("com.app.ComposableSingletons\$AKt.lambda\$77"))
    assertFalse("the wrapper's prose must not be the account: $reason", reason.contains("recompose failed"))
  }

  // ---- 5. a message the parsers cannot decompose is quoted verbatim (still the VM's own words) ----

  @Test fun `an opaque VM message is quoted verbatim rather than replaced by a story`() {
    val err = withFrames(NoSuchMethodError("no such method, sorry"), frame("com.app.ScreenKt", "Screen"))
    val reason = reasonFor(err)
    assertTrue("the VM's own words must survive: $reason", reason.contains("no such method, sorry"))
    assertTrue("the observed frame is still reported: $reason", reason.contains("com.app.ScreenKt.Screen"))
    assertFalse("no invented cause: $reason", reason.contains("dependency-injection"))
  }

  // ---- 6. an ordinary user exception is never described and never latches (zero-false-positive) ----

  @Test fun `a plain user NullPointerException carries no detail and is not attributable`() {
    val caught = RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(NullPointerException("boom")))
    assertFalse("a user NPE must never be reload-attributable", caught.reloadAttributable)
    assertEquals("a non-attributable error must not be described at all", "", caught.detail)
  }

  // ---- 7. the reason stays single-line: the IDE's tier-1 regex is `hotReload: server replied [^\n]*` ----

  @Test fun `the latched reason never contains a newline (it travels inside a one-line marker)`() {
    val err = withFrames(
      NoSuchFieldError("No static field x\nof type L;\nin class Lcom/app/Foo;"),
      frame("com.app.FooKt", "Bar"),
    )
    val reason = reasonFor(err)
    assertFalse("a newline would truncate the IDE-side capture: $reason", reason.contains('\n'))
    assertNotNull(reason)
  }

  // ---- 8. the caller with no derived detail must still not guess ----

  @Test fun `latching with an empty detail says the member is unknown, not that DI broke`() {
    ReloadCrashBackstop.latchCompositionSchemaChange("java.lang.NoSuchMethodError", "")
    val reason = ReloadCrashBackstop.consumeLatchedRestartReason()!!
    assertTrue("must name what threw: $reason", reason.contains("java.lang.NoSuchMethodError"))
    assertTrue("must admit ignorance: $reason", reason.contains("could not determine"))
    assertFalse("must not guess DI: $reason", reason.contains("dependency-injection"))
    assertFalse("must not guess a signature change: $reason", reason.contains("signature changed"))
    assertTrue("the actionable remedy survives: $reason", reason.contains("rebuild + reinstall"))
  }
}
