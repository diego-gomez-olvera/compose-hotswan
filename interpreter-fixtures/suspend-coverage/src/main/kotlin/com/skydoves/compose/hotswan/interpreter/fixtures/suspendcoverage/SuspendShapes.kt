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
package com.skydoves.compose.hotswan.interpreter.fixtures.suspendcoverage

import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Suspend-shim coverage. Each `runX` only receives a `suspend` lambda, so kotlinc emits a SuspendLambda
 * subclass (the rewrite target) while `startX` stays native; `yieldOnce()` forces a real suspension and spill.
 * The cases cover spill types, arities 0-2, a `suspend fun` (`ContinuationImpl`), `sequence { }`
 * (`RestrictedSuspendLambda`) and multiple suspension points; `verify<V>SuspendShimRewrite` checks the
 * dispatch-shim shape of every generated subclass.
 */

private suspend fun yieldOnce() {
  suspendCoroutine<Unit> { it.resume(Unit) }
}

private fun runS0(@Suppress("UNUSED_PARAMETER") block: suspend () -> Unit) = Unit
private fun runS1(@Suppress("UNUSED_PARAMETER") block: suspend (Int) -> Unit) = Unit
private fun runS2(@Suppress("UNUSED_PARAMETER") block: suspend (Long, Int) -> Unit) = Unit

// ── F1: Object spill (L$0), arity 0, SuspendLambda ────────────────────────────
fun startObjSpill(): String {
  var captured = ""
  runS0 {
    val local = captured.plus(".") // Object local, alive across the suspension
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F2: Int spill (I$0), arity 0, SuspendLambda ───────────────────────────────
fun startIntSpill(): Int {
  var captured = 0
  runS0 {
    val local = captured + 1 // primitive int local, alive across the suspension
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F3: Long spill (J$0), arity 0, SuspendLambda ──────────────────────────────
fun startLongSpill(): Long {
  var captured = 0L
  runS0 {
    val local = captured + 1L
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F4: Float spill (F$0), arity 0, SuspendLambda ─────────────────────────────
fun startFloatSpill(): Float {
  var captured = 0f
  runS0 {
    val local = captured + 1f
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F5: Double spill (D$0), arity 0, SuspendLambda ────────────────────────────
fun startDoubleSpill(): Double {
  var captured = 0.0
  runS0 {
    val local = captured + 1.0
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F6: arity 1, a Function2 SuspendLambda with an erased `invoke` bridge ──
fun startArity1(): Int {
  var captured = 0
  runS1 { x ->
    val local = x + captured
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F7: arity 2, a Function3 SuspendLambda with an erased `invoke` bridge ──
fun startArity2(): Long {
  var captured = 0L
  runS2 { a, b ->
    val local = a + b
    yieldOnce()
    captured = local
  }
  return captured
}

// ── F8: suspend fun (ContinuationImpl, invokeSuspend only) with two suspension points ──
suspend fun suspendFunMulti(): String {
  val a = "[a]"
  yieldOnce()
  val b = a + "[b]" // `a` dead, `b` alive across suspension #2
  yieldOnce()
  return b + "!"
}

// ── F9: sequence { }, a RestrictedSuspendLambda subclass ─────────────────────
fun startSequence(): List<Int> {
  val seed = 10
  return sequence {
    yield(seed)
    yield(seed + 1) // `seed` alive across both `yield` suspension points
  }.toList()
}
