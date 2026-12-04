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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

/**
 * Pins the per-instance scoping of recorded cache values, which keeps a lazy list or grid's item images from
 * collapsing to one item's content on hot reload.
 *
 * If `recordedCacheValuesByIdentity` were keyed by method identity only, a `@Composable` invoked N times in one
 * composition pass (every grid item) would record N distinct per-item `remember`/lambda slot arrays into one
 * bucket, last sibling wins, and a structural hot reload would restore that single array into every re-inserted
 * sibling. Record and restore are therefore scoped by [StackInterpreter]'s `composerCompositeKeyHash` (Compose's
 * own positional identity for the group, the value Compose uses to "map externally stored state to the
 * composition").
 *
 * These tests pin the version-tolerant composite-key-hash accessor:
 *  1. Newer Compose shape (`getCompositeKeyHashCode$runtime(): long`) resolves and distinct group positions
 *     yield distinct keys (no collapse).
 *  2. Older Compose 1.10.x and earlier shape (`getCompoundKeyHash(): int`) resolves and widens.
 *  3. A composer with neither accessor degrades to `0L` (single-bucket behaviour) instead of crashing.
 *  4. `null` composer gives `0L`.
 *
 * The accessor is `private`; invoked via reflection (same package, internal class).
 */
class PerInstanceCacheKeyTest {

  private fun interpreter(): StackInterpreter = StackInterpreter(ClassTable(), StubArtBridge())

  private fun keyHash(si: StackInterpreter, composer: Any?): Long {
    val m = StackInterpreter::class.java.getDeclaredMethod("composerCompositeKeyHash", Any::class.java)
    m.isAccessible = true
    return m.invoke(si, composer) as Long
  }

  /** Mirrors current Compose: `internal val compositeKeyHashCode: Long` compiles to `getCompositeKeyHashCode$runtime()`. */
  @Suppress("unused", "FunctionName")
  class NewerComposer(private val k: Long) {
    fun `getCompositeKeyHashCode$runtime`(): Long = k
  }

  /** Mirrors Compose 1.10.x and earlier: `val compoundKeyHash: Int` compiles to `getCompoundKeyHash()`. */
  @Suppress("unused")
  class OlderComposer(private val k: Int) {
    fun getCompoundKeyHash(): Int = k
  }

  /** No composite-key accessor at all (hypothetical incompatible runtime). */
  @Suppress("unused")
  class OpaqueComposer {
    fun unrelated(): String = "nope"
  }

  @Test
  fun `newer compose shape resolves and distinct positions give distinct keys`() {
    val si = interpreter()
    val itemA = NewerComposer(0x1122_3344_5566_7788L)
    val itemB = NewerComposer(-0x0123_4567_89ab_cdefL)
    assertEquals(0x1122_3344_5566_7788L, keyHash(si, itemA))
    assertEquals(-0x0123_4567_89ab_cdefL, keyHash(si, itemB))
    // The property that prevents the N-to-1 collapse: sibling instances give distinct keys.
    assertNotEquals(keyHash(si, itemA), keyHash(si, itemB))
  }

  @Test
  fun `older compose int shape resolves and widens to long`() {
    val si = interpreter()
    assertEquals(123_456L, keyHash(si, OlderComposer(123_456)))
    // Negative int must sign-extend, not zero-extend (a collision risk if mis-widened).
    assertEquals((-42).toLong(), keyHash(si, OlderComposer(-42)))
    assertNotEquals(keyHash(si, OlderComposer(7)), keyHash(si, OlderComposer(8)))
  }

  @Test
  fun `missing accessor degrades to zero, not a crash`() {
    val si = interpreter()
    assertEquals(0L, keyHash(si, OpaqueComposer()))
    // Cached negative-resolution path: a second call is still a safe 0L.
    assertEquals(0L, keyHash(si, OpaqueComposer()))
  }

  @Test
  fun `null composer is zero`() {
    assertEquals(0L, keyHash(interpreter(), null))
  }

  @Test
  fun `snapshot keeps per-instance arrays distinct (no identity collapse)`() {
    // Pins the storage shape: identity to (compositeKeyHash to values). Two siblings under the same identity but
    // different key hashes must survive as two arrays; a `Map<identity, Array>` would collapse them to one.
    val si = interpreter()
    val itemA = arrayOf<Any?>("imageModel-a")
    val itemB = arrayOf<Any?>("imageModel-ivysaur")

    // Recorded through the interpreter's own write path (`recordCacheValues`) rather than by reflectively poking
    // the private store, which wraps each array in a `SoftReference` (so it cannot retain an Activity), a
    // representation no test should have to know about.
    val id = "com/example/ItemCardKt"
    si.recordCacheValues(id, 100L, itemA)
    si.recordCacheValues(id, 200L, itemB)

    val snap = si.snapshotRecordedCacheValues()
    val byKey = snap[id]!!
    assertEquals(2, byKey.size)
    assertEquals("imageModel-a", byKey[100L]!![0])
    assertEquals("imageModel-ivysaur", byKey[200L]!![0])
    // Frozen copy: the snapshot's inner map is a fresh one, so handing it to a reload cannot mutate the live
    // store, which still reports both instances.
    assertEquals(2, si.snapshotRecordedCacheValues()[id]!!.size)
    assertNotSame("the snapshot's inner map must be a copy, not the live store's", byKey, si.snapshotRecordedCacheValues()[id])
  }
}
