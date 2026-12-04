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
package com.skydoves.compose.hotswan.fakes;

/**
 * Test support for live-edit error detection. Produces an error-info stand-in whose runtime class is <b>package-private</b>
 * with <b>public</b> {@code getCause()} / {@code getRecoverable()} methods, the exact access shape
 * of Compose's {@code androidx.compose.runtime.Recomposer$RecomposerErrorState} (verified via
 * {@code javap}: a package-private class returned from {@code getCurrentErrors()}).
 *
 * <p>This lets a Kotlin test feed {@code RecomposerInvalidator.toCaughtLiveEditError} an object it
 * must read <i>across packages</i>, so the reflection's {@code isAccessible = true} is genuinely
 * exercised: without it, {@code Method.invoke} throws {@code IllegalAccessException}, the cause reads
 * back null, and detection is silently dead. A public Kotlin fake in the test's own package could
 * NOT catch that regression.
 */
public final class ErrorInfoFakes {
  private ErrorInfoFakes() {}

  /** @return a package-private object exposing public {@code getCause()}/{@code getRecoverable()}. */
  public static Object packagePrivateErrorInfo(Throwable cause, boolean recoverable) {
    return new PackagePrivateErrorInfo(cause, recoverable);
  }
}

/** Package-private on purpose: mirrors {@code Recomposer$RecomposerErrorState}'s access modifier. */
class PackagePrivateErrorInfo {
  private final Throwable cause;
  private final boolean recoverable;

  PackagePrivateErrorInfo(Throwable cause, boolean recoverable) {
    this.cause = cause;
    this.recoverable = recoverable;
  }

  public Throwable getCause() {
    return cause;
  }

  public boolean getRecoverable() {
    return recoverable;
  }
}
