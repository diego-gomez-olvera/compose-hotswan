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

import com.skydoves.compose.hotswan.fakes.ErrorInfoFakes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The zero-false-positive detection gate for caught live-edit errors.
 *
 * After a reload settles, the server reads the recompose errors Compose caught during that reload
 * ([RecomposerInvalidator.getCaughtLiveEditErrors]) and latches a clean `RestartRequired` only for a
 * [RecomposerInvalidator.CaughtLiveEditError.reloadAttributable] one. This pins the mapping seam
 * [RecomposerInvalidator.toCaughtLiveEditError] (fed a stand-in with the same `getCause`/`getRecoverable`
 * reflective surface Compose's `RecomposerErrorInfo` exposes):
 *
 *  - a `NoSuchMethodError` and kin, direct or wrapped deep in the cause chain, is flagged (a constructor/method
 *    signature change hot reload can't apply, e.g. a stale DI `$...Factory.create(...)`),
 *  - an ordinary caught error from a healthy edit (a user `NullPointerException`, a `ClassCastException`) is never
 *    flagged, so it never restarts: a normal body or structural edit must not trigger a restart.
 */
class CaughtLiveEditErrorDetectionTest {

  /** Stand-in for Compose's `RecomposerErrorInfo`: same reflective surface the runtime reads. */
  @Suppress("unused")
  class FakeErrorInfo(private val cause: Throwable?, private val recoverable: Boolean) {
    fun getCause(): Throwable? = cause
    fun getRecoverable(): Boolean = recoverable
  }

  private fun map(cause: Throwable?, recoverable: Boolean = false) =
    RecomposerInvalidator.toCaughtLiveEditError(FakeErrorInfo(cause, recoverable))

  // ---- reload-attributable (a signature change hot reload can't apply) ----

  @Test fun `a direct NoSuchMethodError is reload-attributable`() {
    val e = map(NoSuchMethodError("create(Ldagger/Lazy;)Lcom/example/VM;"))
    assertEquals("java.lang.NoSuchMethodError", e.exceptionClass)
    assertTrue("a bare NoSuchMethodError = a signature change ⇒ attributable", e.reloadAttributable)
  }

  @Test fun `a NoSuchMethodError wrapped deep in the cause chain is still reload-attributable`() {
    val wrapped =
      RuntimeException("recompose failed", IllegalStateException("draw", NoSuchMethodError("create")))
    assertTrue(
      "the runtime must walk the WHOLE cause chain, not just the top class",
      map(wrapped).reloadAttributable,
    )
  }

  @Test fun `NoSuchFieldError and IncompatibleClassChangeError are reload-attributable`() {
    assertTrue(map(NoSuchFieldError("Companion")).reloadAttributable)
    assertTrue(map(IncompatibleClassChangeError("vtable")).reloadAttributable)
  }

  // ---- the false-positive guards ----

  @Test fun `a caught NullPointerException from a healthy edit is NOT reload-attributable`() {
    val e = map(NullPointerException("user state was null"), recoverable = true)
    assertEquals("java.lang.NullPointerException", e.exceptionClass)
    assertFalse("an ordinary app error must NEVER be flagged as a signature change", e.reloadAttributable)
    assertTrue("the recoverable flag is still surfaced (observability unaffected)", e.recoverable)
  }

  @Test fun `a caught ClassCastException is NOT reload-attributable`() {
    assertFalse(map(ClassCastException("Foo cannot be cast to Bar")).reloadAttributable)
  }

  @Test fun `an IllegalStateException chain with NO resolve error is NOT reload-attributable`() {
    val chain = RuntimeException("outer", IllegalStateException("inner", IllegalArgumentException("leaf")))
    assertFalse("no NoSuchMethodError & kin anywhere in the chain ⇒ not attributable", map(chain).reloadAttributable)
  }

  @Test fun `a null cause maps to unknown and is not attributable`() {
    val e = map(null)
    assertEquals("unknown", e.exceptionClass)
    assertFalse(e.reloadAttributable)
  }

  // ---- the cross-package reflection access path (guards the isAccessible call) ----

  /**
   * The real objects `getCurrentErrors()` returns are `Recomposer$RecomposerErrorState`, a package-private class
   * with public getters. Reading its cause across packages requires `Method.isAccessible = true`; without it
   * `invoke` throws `IllegalAccessException`, the cause reads back null, and every error looks non-attributable
   * (detection silently dead on a device). [ErrorInfoFakes] reproduces that exact access shape (a package-private
   * Java class), which a public same-package fake cannot, so this test fails if the `isAccessible` calls are
   * dropped.
   */
  @Test fun `reads the cause off a package-private error-info class (cross-package access path)`() {
    val errInfo = ErrorInfoFakes.packagePrivateErrorInfo(NoSuchMethodError("create(Ldagger/Lazy;)V"), false)
    val e = RecomposerInvalidator.toCaughtLiveEditError(errInfo)
    assertEquals(
      "the cause must be read (not swallowed as \"unknown\") across the package boundary",
      "java.lang.NoSuchMethodError",
      e.exceptionClass,
    )
    assertTrue("and correctly flagged reload-attributable", e.reloadAttributable)
  }

  @Test fun `a healthy caught error on a package-private error-info class stays non-attributable`() {
    val errInfo = ErrorInfoFakes.packagePrivateErrorInfo(NullPointerException("user state"), true)
    val e = RecomposerInvalidator.toCaughtLiveEditError(errInfo)
    assertEquals("java.lang.NullPointerException", e.exceptionClass)
    assertFalse("still no false positive through the real access path", e.reloadAttributable)
    assertTrue(e.recoverable)
  }
}
