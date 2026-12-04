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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * The `remember{}`-slot recorder must not retain a destroyed `Activity`.
 *
 * The recorder is switched on for the whole app session ([HotSwanV2Server.start] →
 * [StackInterpreter.enableCacheRecording], a one-way flag) and every interpreted `@Composable` body
 * publishes its slot values into a process-lifetime map keyed `identity → (compositeKeyHash → values)`.
 * Those values include interpreted lambdas ([InterpreterLambda] → `java.lang.reflect.Proxy`) capturing
 * whatever the Compose callback captured (for example an `Activity`), and the GC root is the live
 * server thread. Without a release and a bound, a destroyed Activity stays reachable for the process
 * lifetime and the map grows with every `LazyColumn`/grid item instance ever composed.
 *
 * Two mechanisms, pinned here:
 *  - a deterministic release: [StackInterpreter.clearRecordedCacheValues], called from the Android
 *    shell on `onActivityDestroyed` (see `ActivityDestroyedCacheClearTest` in `:interpreter-runtime`);
 *  - a deterministic bound: [MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY] instance keys per identity,
 *    least-recently-recorded evicted first, so the store is finite within one Activity's lifetime too.
 *
 * The values are held strongly, not through [java.lang.ref.SoftReference]s: a [WeakReference] (what
 * LeakCanary's `KeyedWeakReference` watch is) clears only for a referent that is neither strongly nor
 * softly reachable, so soft values would still report the Activity as retained, just without a leak
 * trace. Soft references would also allocate on every composable body return.
 *
 * [StackInterpreter] is `internal`; these tests are in the same module + package, so they drive its
 * real API ([StackInterpreter.recordCacheValues] is the interpreter's own single write path) instead
 * of reflectively poking the private storage representation.
 */
class RecordedCacheValueRetentionTest {

  private companion object {
    const val ID = "com/example/HomeScreenKt"

    /** Upper bound on the GC-and-poll loop in [awaitCollected], so the test can never hang. */
    const val AWAIT_MS = 1_000L

    /** The bound under test, read from production so the pins can never drift from the constant. */
    const val CAP = MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY
  }

  private fun interpreter(): StackInterpreter = StackInterpreter(ClassTable(), StubArtBridge())

  /** Stands in for a destroyed `Activity` captured by an interpreted lambda. */
  private class FakeDestroyedActivity

  /**
   * Record a value from a separate frame and hand back only a [WeakReference] to it, so no local
   * slot or expression-stack temporary of the calling test method can keep the referent alive when we
   * later force a GC (a JVM frame keeps its locals reachable until it returns).
   *
   * [alsoInto], when given, additionally stores the very same array in a caller-owned strong map:
   * that is the negative control, proving [awaitCollected] can actually detect retention.
   */
  private fun recordDetached(
    si: StackInterpreter,
    identity: Any,
    instanceKey: Long,
    alsoInto: MutableMap<Long, Array<Any?>>? = null,
  ): WeakReference<Any> {
    val capturedByInterpretedLambda: Any = FakeDestroyedActivity()
    val values = arrayOf<Any?>(capturedByInterpretedLambda)
    si.recordCacheValues(identity, instanceKey, values)
    alsoInto?.put(instanceKey, values)
    return WeakReference(capturedByInterpretedLambda)
  }

  /**
   * Is `(identity, instanceKey)` currently recorded? Returns only a Boolean: no array (and no
   * snapshot map) escapes into the caller's frame, so asserting the recorder holds the value cannot
   * itself become the reason the value is still reachable.
   *
   * `assertNotNull(weakRef.get())` before any GC would be vacuous here: a [WeakReference] is only
   * cleared by a garbage collection, so it passes whether or not anything holds the referent.
   */
  private fun isRecorded(si: StackInterpreter, identity: Any, instanceKey: Long): Boolean =
    si.snapshotRecordedCacheValues()[identity]?.containsKey(instanceKey) == true

  /**
   * Bounded "did it become collectable?" poll. Cannot hang: at most [timeoutMs] worth of 10 ms
   * sleeps, then a final verdict the caller turns into a clear assertion failure.
   */
  private fun awaitCollected(ref: WeakReference<*>, timeoutMs: Long = AWAIT_MS): Boolean {
    val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadlineNanos) {
      if (ref.get() == null) return true
      System.gc()
      Thread.sleep(10L)
    }
    return ref.get() == null
  }

  // ── Deterministic release on Activity destroy ─────────────────────────────────────────────────

  /**
   * While the recorder holds a value the captured object is retained, and once
   * [StackInterpreter.clearRecordedCacheValues] runs it must become collectable. Without a release, a
   * destroyed Activity survives until process death.
   */
  @Test
  fun `clearRecordedCacheValues releases a recorded value for collection`() {
    val si = interpreter()
    si.enableCacheRecording()
    val leaked = recordDetached(si, ID, 100L)

    // Structural proof that the recorder is the retention under test (see `isRecorded`): if this is
    // false the rest of the test proves nothing, and deleting the record call flips it.
    assertTrue("the recorder must actually hold the value, else this test proves nothing", isRecorded(si, ID, 100L))

    si.clearRecordedCacheValues()

    assertFalse("the entry must be gone after a clear", isRecorded(si, ID, 100L))
    assertTrue(
      "clearRecordedCacheValues() must drop the recorded array so a destroyed Activity captured by " +
        "an interpreted lambda becomes collectable " +
        "— it is still reachable ${AWAIT_MS}ms + System.gc() after the clear",
      awaitCollected(leaked),
    )
    assertTrue("the store must be empty after a clear", si.snapshotRecordedCacheValues().isEmpty())
  }

  /**
   * Negative control for the whole file. Same detached recording, same clear, same bounded
   * GC-and-poll harness, but the array is also held by a plain strong [ConcurrentHashMap] that is
   * still live (and still read) after the poll. The poll must report "not collected"; otherwise
   * every `awaitCollected` assertion above and below would be vacuously green.
   */
  @Test
  fun `negative control - the same harness reports a still-strongly-held value as NOT collected`() {
    val strongHolder = ConcurrentHashMap<Long, Array<Any?>>()
    val si = interpreter()
    si.enableCacheRecording()
    val stillHeld = recordDetached(si, ID, 100L, alsoInto = strongHolder)

    si.clearRecordedCacheValues()
    assertFalse("the recorder released it", isRecorded(si, ID, 100L))

    assertFalse(
      "the GC-and-poll harness must NOT report a strongly-held object as collected — otherwise the " +
        "retention assertions in this class prove nothing",
      awaitCollected(stillHeld),
    )
    // Read the holder after the poll: an unread local can be treated as dead by the JIT's liveness
    // analysis and its referent collected, which would make this control silently pointless.
    assertEquals("the control map must still hold the array", 1, strongHolder.size)
    assertSame(stillHeld.get(), strongHolder[100L]!![0])
  }

  /** Clearing must not disable recording: a live screen refills its entry on the next recompose. */
  @Test
  fun `recording resumes after a clear`() {
    val si = interpreter()
    si.enableCacheRecording()
    si.recordCacheValues(ID, 1L, arrayOf<Any?>("before"))
    si.clearRecordedCacheValues()
    assertTrue(si.snapshotRecordedCacheValues().isEmpty())

    si.recordCacheValues(ID, 1L, arrayOf<Any?>("after"))
    assertEquals("after", si.snapshotRecordedCacheValues()[ID]!![1L]!![0])
  }

  // ── Strong values: the snapshot the reload restores from is unchanged ─────────────────────────

  /**
   * The storage is invisible to the consumer: the snapshot yields the recorded array itself (same
   * identity, same content), not a wrapper and not a copy, which is exactly what `HotSwanV2Server`
   * arms `hotReloadCacheRestore` with.
   */
  @Test
  fun `snapshot returns the recorded array itself with identical content`() {
    val si = interpreter()
    si.enableCacheRecording()
    val values = arrayOf<Any?>("imageModel-a", 42, null)
    si.recordCacheValues(ID, 100L, values)

    val restored: Array<Any?> = si.snapshotRecordedCacheValues()[ID]!![100L]!!
    assertSame("the snapshot must share the recorded array, not copy it", values, restored)
    assertArrayEquals(arrayOf<Any?>("imageModel-a", 42, null), restored)
  }

  /**
   * An armed snapshot is a frozen copy: later recording, including the eviction that recording
   * triggers, must not be able to remove an entry from a restore map already handed to an in-flight
   * reload.
   */
  @Test
  fun `an armed snapshot survives later recording that evicts the same instance`() {
    val si = interpreter()
    si.enableCacheRecording()
    si.recordCacheValues(ID, 100L, arrayOf<Any?>("counter-7"))

    val armed = si.snapshotRecordedCacheValues()
    // Push the recorded instance out of the live store by overflowing the per-identity cap.
    for (k in 1_000L until 1_000L + CAP) si.recordCacheValues(ID, k, arrayOf<Any?>("item-$k"))

    assertFalse("the live store must have evicted the cold instance", isRecorded(si, ID, 100L))
    assertEquals(
      "the armed restore map must be frozen — an eviction mid-reload cannot be allowed to drop " +
        "state the recompose is about to restore",
      "counter-7",
      armed[ID]!![100L]!![0],
    )
    assertNotSame("the snapshot's inner map must be a copy, not the live store's", armed[ID], si.snapshotRecordedCacheValues()[ID])
  }

  // ── Deterministic per-identity bound ─────────────────────────────────────────────────────────

  /**
   * Without a bound the store grows by one entry per item instance ever composed. It must cap at
   * [MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY] per identity no matter how far a list scrolls.
   */
  @Test
  fun `the number of recorded instances per identity is capped`() {
    val si = interpreter()
    si.enableCacheRecording()

    // A LazyColumn scrolled through 4x the cap worth of distinct item instances.
    for (k in 0L until CAP * 4L) si.recordCacheValues(ID, k, arrayOf<Any?>("item-$k"))

    assertEquals(
      "the per-identity store must be bounded by MAX_RECORDED_CACHE_INSTANCES_PER_IDENTITY, else it " +
        "grows for the whole session",
      CAP,
      si.snapshotRecordedCacheValues()[ID]!!.size,
    )
    // The survivors are the youngest ones; the oldest are gone.
    assertFalse("the first-recorded instance must have been evicted", isRecorded(si, ID, 0L))
    assertTrue("the last-recorded instance must survive", isRecorded(si, ID, CAP * 4L - 1L))
  }

  /** An evicted instance must actually release its value: that is the whole point of the bound. */
  @Test
  fun `an evicted instance releases its recorded value for collection`() {
    val si = interpreter()
    si.enableCacheRecording()
    val evicted = recordDetached(si, ID, 100L)
    assertTrue(isRecorded(si, ID, 100L))

    for (k in 1_000L until 1_000L + CAP) si.recordCacheValues(ID, k, arrayOf<Any?>("item-$k"))

    assertFalse("the cold instance must have been evicted", isRecorded(si, ID, 100L))
    assertTrue(
      "an evicted entry must release its array — a bound that keeps the values reachable bounds " +
        "nothing",
      awaitCollected(evicted),
    )
  }

  /**
   * Eviction order is least-recently-recorded, not first-inserted: the recorder re-puts every
   * instance that recomposes, so a still-recomposing (on-screen) instance must outlive an
   * out-of-composition one that happens to have been created later. Insertion order would evict the
   * first-composed item, which on a `LazyColumn` is very often still visible.
   */
  @Test
  fun `eviction drops the least-recently-recorded instance, and re-recording rescues one`() {
    val si = interpreter()
    si.enableCacheRecording()
    for (k in 0L until CAP.toLong()) si.recordCacheValues(ID, k, arrayOf<Any?>("item-$k"))

    // Instance 0 recomposes once more (the on-screen item), instance 1 does not (scrolled away).
    si.recordCacheValues(ID, 0L, arrayOf<Any?>("item-0-recomposed"))
    // One brand-new instance scrolls in → exactly one eviction.
    si.recordCacheValues(ID, 9_999L, arrayOf<Any?>("item-new"))

    val byKey = si.snapshotRecordedCacheValues()[ID]!!
    assertEquals(CAP, byKey.size)
    assertTrue("the re-recorded instance must survive eviction", byKey.containsKey(0L))
    assertEquals("…with its newest value", "item-0-recomposed", byKey[0L]!![0])
    assertFalse("the least-recently-recorded instance must be the one evicted", byKey.containsKey(1L))
    assertTrue("the newcomer must be recorded", byKey.containsKey(9_999L))
  }

  /**
   * The cap is per identity (per composable), not global: overflowing one composable's instances must
   * not evict another composable's. Identities are bounded by the number of interpreted composables in
   * the app, which is what keeps total retention finite.
   */
  @Test
  fun `the cap is per identity, so one hot list cannot evict another screen's values`() {
    val si = interpreter()
    si.enableCacheRecording()
    val other = "com/example/DetailScreenKt"
    si.recordCacheValues(other, 7L, arrayOf<Any?>("detail-state"))

    for (k in 0L until CAP * 2L) si.recordCacheValues(ID, k, arrayOf<Any?>("item-$k"))

    val snap = si.snapshotRecordedCacheValues()
    assertEquals("the overflowing identity is capped", CAP, snap[ID]!!.size)
    assertEquals("the other identity is untouched", 1, snap[other]!!.size)
    assertEquals("detail-state", snap[other]!![7L]!![0])
  }

  /**
   * An identity's bucket is kept even when it is momentarily uninteresting: there is deliberately no
   * empty-bucket pruning. Pruning from inside the snapshot walk would race the writer (`getOrPut` on
   * a [ConcurrentHashMap] is get-then-put, not atomic), so a concurrent recorder could publish into a
   * bucket the snapshotter was about to remove. The write path uses `computeIfAbsent` (atomic) and
   * nothing prunes.
   */
  @Test
  fun `the snapshot never mutates the live store`() {
    val si = interpreter()
    si.enableCacheRecording()
    si.recordCacheValues(ID, 100L, arrayOf<Any?>("x"))

    repeat(3) { assertEquals(1, si.snapshotRecordedCacheValues()[ID]!!.size) }
    assertTrue("repeated snapshots must not remove anything", isRecorded(si, ID, 100L))

    si.recordCacheValues(ID, 200L, arrayOf<Any?>("y"))
    assertEquals(2, si.snapshotRecordedCacheValues()[ID]!!.size)
  }
}
