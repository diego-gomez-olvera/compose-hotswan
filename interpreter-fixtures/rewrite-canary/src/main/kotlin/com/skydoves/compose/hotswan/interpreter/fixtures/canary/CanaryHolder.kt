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
package com.skydoves.compose.hotswan.interpreter.fixtures.canary

/**
 * Minimal class for the sibling emit pass, which should produce `CanaryHolder_INTERP.class` with copies of
 * its method bodies and field initializers (inspect with `javap -p`). Kept apart from `Canary.kt`.
 */
class CanaryHolder {
  // The sibling's `<init>` should initialize this field (`ldc "hello"; putfield message`).
  val message: String = "hello"

  fun work() = Unit

  // Guarantees an explicit `IrReturn(42)` for `SiblingBodyRetargeter.visitReturn`; the sibling should show
  // `bipush 42; ireturn`.
  fun work2(): Int = 42

  // Suspend functions are skipped by the rewrite filter (handled by coroutine shims), so this body stays
  // native.
  suspend fun sleep(): Int = kotlin.coroutines.suspendCoroutine { c ->
    c.resumeWith(Result.success(42))
  }

  // Suspend-lambda captures of object/int/long spill types (`L$N`/`I$N`/`J$N` fields). Each `run*` exists only
  // so kotlinc generates the SuspendLambda subclass; its `invokeSuspend` is rewritten to dispatch.

  // int-ish spill (captures an Int via Ref.IntRef).
  fun startInt(): Int {
    var result = 0
    runInt { x -> result = x }
    return result
  }

  // object spill (captures a String).
  fun startObj(): String {
    var captured = ""
    runObj { s -> captured = s }
    return captured
  }

  // long spill (captures a Long via Ref.LongRef).
  fun startLong(): Long {
    var acc = 0L
    runLong { v -> acc = v }
    return acc
  }

  private fun runInt(@Suppress("UNUSED_PARAMETER") block: suspend (Int) -> Unit) = Unit
  private fun runObj(@Suppress("UNUSED_PARAMETER") block: suspend (String) -> Unit) = Unit
  private fun runLong(@Suppress("UNUSED_PARAMETER") block: suspend (Long) -> Unit) = Unit
}

/**
 * Regression sentinel for overrides that call `super` (like lifecycle overrides). `CanarySub.hook()` stays
 * native and gets no sibling method, because K2 compiles `super.foo()` through an accessor typed to the
 * original class; `CanaryBase.hook()` is rewritten.
 */
abstract class CanaryBase {
  open fun hook(): Int = 1
}

class CanarySub : CanaryBase() {
  override fun hook(): Int = super.hook() + 41
}

/** Generated data class members (`equals`, `copy`, …) are rewritten too, so `CanaryData_INTERP` carries them. */
data class CanaryData(val tag: String)
