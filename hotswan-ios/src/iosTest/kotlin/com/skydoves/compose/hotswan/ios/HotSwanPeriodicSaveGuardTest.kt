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
package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.mutableStateOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertTrue

/**
 * What happens when a consumer's `Saver` throws inside the periodic save loop.
 *
 * `HotSwanReloadableRoot`'s `LaunchedEffect` is the sole writer of `hotswan_state.bin` (the one-writer
 * rule, see [HotSwanFinalSaveTest]). Its two fallible steps run arbitrary consumer code: `performSave()`
 * invokes every registered provider (their `Saver.save` lambdas) and `encode()` then walks whatever those
 * returned.
 *
 * An escaping throw would not just lose a tick, it would cancel the loop: the app keeps running, the
 * state file silently freezes at its last successful write, and every later reload restores stale state
 * with no error anywhere.
 *
 * These tests pin the contained behaviour on the extracted [attemptPeriodicSave], which exists for the
 * same reason [PeriodicSaveDecider] does: inside a `while (true)` in a composition effect this logic is
 * reachable only from a device.
 */
class HotSwanPeriodicSaveGuardTest {

  private val healthyTree: Map<String, List<Any?>> = mapOf("k" to listOf(mutableStateOf(7)))

  @BeforeTest
  fun reset() {
    HotSwanStateDiagnostics.resetSaveFailureStats()
    HotSwanStateCodec.resetDropStats()
  }

  @AfterTest
  fun tearDown() {
    HotSwanStateDiagnostics.resetSaveFailureStats()
    HotSwanStateCodec.resetDropStats()
  }

  @Test
  fun aCleanTickEncodesAndReportsNoFailure() {
    val attempt = attemptPeriodicSave({ healthyTree }, HotSwanStateCodec::encode)
    assertEquals(healthyTree, attempt.saved)
    assertNotNull(attempt.encoded, "a non-empty tree must encode")
    assertNull(attempt.failure, "a clean tick must not invent a failure")
  }

  @Test
  fun anEmptyTreeIsACleanTickWithNothingToWrite() {
    val attempt = attemptPeriodicSave({ emptyMap() }, HotSwanStateCodec::encode)
    assertEquals(emptyMap(), attempt.saved)
    assertNull(attempt.encoded, "nothing saved ⇒ nothing to write (the loop's own dedup relies on this)")
    assertNull(attempt.failure)
  }

  @Test
  fun aThrowingProviderIsContainedAndRECORDED_neverSwallowed() {
    val attempt = attemptPeriodicSave(
      { throw IllegalStateException("user Saver blew up") },
      HotSwanStateCodec::encode,
    )
    assertNull(attempt.saved, "performSave() threw, so this tick has no tree at all")
    assertNull(attempt.encoded)
    val failure = assertNotNull(
      attempt.failure,
      "the failure must be RECORDED — swallowing it silently is the other half of the defect",
    )
    assertTrue("performSave()" in failure, "the report must name the step that threw, got: $failure")
    assertTrue("user Saver blew up" in failure, "…and carry the cause, got: $failure")
  }

  @Test
  fun aThrowingEncodeStillLeavesTheTickItsTree() {
    // Asymmetry on purpose: a failed encode has a perfectly valid save tree, so the tick keeps it (drift
    // detection and the key-count log still work, only the write is skipped). A failed performSave() has
    // nothing, and the loop skips the tick entirely rather than feed the decider a phantom "0 keys" that
    // would log a key-count change and flap straight back on the next tick.
    val attempt = attemptPeriodicSave({ healthyTree }) { throw ConcurrentModificationException("encode blew up") }
    assertEquals(healthyTree, attempt.saved, "the tree survives an encode failure")
    assertNull(attempt.encoded, "…but there is nothing to write")
    val failure = assertNotNull(attempt.failure)
    assertTrue("encode()" in failure, "the report must name the step that threw, got: $failure")
  }

  @Test
  fun theLoopSurvivesAndKEEPSSAVING_afterATickThrows() {
    // The point of containing rather than propagating. A `Saver` that throws once on a half-built value
    // routinely succeeds a tick later; the loop must still be there to save it. If the throw escaped, the
    // coroutine would be cancelled and this second tick would never happen.
    var tick = 0
    val performSave = {
      tick++
      if (tick == 1) throw IllegalStateException("transient") else healthyTree
    }
    val first = attemptPeriodicSave(performSave, HotSwanStateCodec::encode)
    assertNotNull(first.failure, "precondition: the first tick fails")

    val second = attemptPeriodicSave(performSave, HotSwanStateCodec::encode)
    assertNull(second.failure, "the very next tick must succeed — nothing about the loop is poisoned")
    assertNotNull(second.encoded, "…and the user's state is written again")
  }

  @Test
  fun cancellationIsNOTContained() {
    // A `CancellationException` is not a `Saver` fault, it is the composition being disposed. Containing
    // it would report a phantom "save failure" and keep a cancelled loop alive for another tick.
    var threw = false
    try {
      attemptPeriodicSave({ throw CancellationException("disposed") }, HotSwanStateCodec::encode)
    } catch (expected: CancellationException) {
      threw = true
    }
    assertTrue(threw, "cancellation must propagate so the effect really stops")
    assertNull(
      HotSwanStateDiagnostics.saveFailureSummary(),
      "…and must never be recorded as a save failure",
    )
  }

  @Test
  fun theRecordedFailureIsAStableDedupKey() {
    // The failure string is the dedup key of the tally that keeps a permanently-throwing `Saver` to one
    // log line instead of ~3 per second. If it embedded anything per-tick (a timestamp, a counter) every
    // tick would look like a brand-new kind of failure and the spam would be back.
    val a = attemptPeriodicSave({ throw IllegalStateException("boom") }, HotSwanStateCodec::encode)
    val b = attemptPeriodicSave({ throw IllegalStateException("boom") }, HotSwanStateCodec::encode)
    assertEquals(a.failure, b.failure, "the same fault must render identically on every tick")

    a.failure?.let { HotSwanStateDiagnostics.noteSaveFailure(it) }
    b.failure?.let { HotSwanStateDiagnostics.noteSaveFailure(it) }
    assertNotNull(HotSwanStateDiagnostics.consumeFreshSaveFailure(), "reported once")
    assertNull(HotSwanStateDiagnostics.consumeFreshSaveFailure(), "…and only once")
  }
}
