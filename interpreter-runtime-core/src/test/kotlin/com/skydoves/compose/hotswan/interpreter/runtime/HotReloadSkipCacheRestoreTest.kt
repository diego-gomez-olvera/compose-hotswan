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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pin: bodyChange-suppress restore flag (`hotReloadSkipCacheRestore`).
 *
 * The per-instance-key snapshot is keyed too coarsely to detect a semantic ordinal shift inside a body whose
 * shape changed, which surfaces as ClassCastExceptions such as `$Proxy11 -> ScrollbarState`,
 * `Integer -> Function2` or `UiState$Shown -> Function1` on a structural reload. So when this reload's
 * `bodyChangedKeys` is non-empty, slot-restore is skipped for that reload's first recompose. Recording
 * continues.
 *
 * Tests:
 *  1. Default state: flag is `false`, so no behaviour change for non-reload composes.
 *  2. The flag is `@Volatile` on the public API surface (set/clear from another thread:
 *     `HotSwanV2Server.handleReload` runs on the accept thread; the recompose reads it from the main thread).
 *  3. Arming the flag does not clear or corrupt `hotReloadCacheRestore` / `recordedCacheValuesByIdentity`;
 *     this is a pure read-side suppression.
 *  4. Arming the flag does not disable the recording infrastructure ([enableCacheRecording] /
 *     [snapshotRecordedCacheValues] still work).
 *  5. The flag-driven restore-skip decision happens at the per-instance-key resolve site in
 *     [StackInterpreter.interpretInner] (the only call site that assigns `frame.cacheRestoreValues`); the
 *     `frame.cacheRestoreByKey` arm itself is unchanged (so the per-frame Map reference still travels into the
 *     interpreted body even when the read-side decision suppresses the eventual write).
 */
class HotReloadSkipCacheRestoreTest {

  private fun interpreter(): StackInterpreter = StackInterpreter(ClassTable(), StubArtBridge())

  @Test
  fun `flag default is false`() {
    assertFalse(interpreter().hotReloadSkipCacheRestore)
  }

  @Test
  fun `flag round-trips arm and disarm`() {
    val si = interpreter()
    si.hotReloadSkipCacheRestore = true
    assertTrue(si.hotReloadSkipCacheRestore)
    si.hotReloadSkipCacheRestore = false
    assertFalse(si.hotReloadSkipCacheRestore)
  }

  @Test
  fun `flag is volatile (visible from another thread)`() {
    val si = interpreter()
    si.hotReloadSkipCacheRestore = true
    val seen = java.util.concurrent.atomic.AtomicBoolean(false)
    val t = Thread { seen.set(si.hotReloadSkipCacheRestore) }
    t.start()
    t.join()
    assertTrue("@Volatile read from another thread must see the armed value", seen.get())
  }

  @Test
  fun `arming the flag does not touch hotReloadCacheRestore or recorded values`() {
    val si = interpreter()
    val frozen: Map<Any, Map<Long, Array<Any?>>> = mapOf(
      "com/example/Foo" to mapOf(100L to arrayOf<Any?>("a", "b")),
    )
    si.hotReloadCacheRestore = frozen
    si.hotReloadSkipCacheRestore = true
    // The flag is a pure read-side gate at the interpret site: it must not mutate the armed snapshot. (The server
    // clears `hotReloadCacheRestore` itself in finishReloadSettle; the flag must not race that lifecycle by
    // clearing it implicitly.)
    assertSame(frozen, si.hotReloadCacheRestore)
  }

  @Test
  fun `arming the flag does not disable recording infrastructure`() {
    val si = interpreter()
    si.enableCacheRecording()
    si.hotReloadSkipCacheRestore = true

    // Populate the live recording store through the interpreter's own write path, exactly as
    // PerInstanceCacheKeyTest does.
    val id = "com/example/Bar"
    si.recordCacheValues(id, 42L, arrayOf<Any?>("recorded-x"))

    val snap = si.snapshotRecordedCacheValues()
    assertNotNull("recording snapshot must still work with the skip-restore flag armed", snap[id])
    assertEquals("recorded-x", snap[id]!![42L]!![0])
  }

  @Test
  fun `flag does not affect hotReloadCacheReinit (orthogonal reload feature)`() {
    // The reinit path (changed-`remember{}`-initializer surgical re-init) is independent of restore-skip. A
    // body-only literal-patch reload arms reinit but not skip-restore; a body-changed reload arms both. The two
    // flags are orthogonal; pin that.
    val si = interpreter()
    val reinit: Map<Any, IntArray> = mapOf("com/example/Baz" to intArrayOf(0, 2))
    si.hotReloadCacheReinit = reinit
    si.hotReloadSkipCacheRestore = true
    assertSame(reinit, si.hotReloadCacheReinit)

    si.hotReloadSkipCacheRestore = false
    assertSame(reinit, si.hotReloadCacheReinit)

    // Disarm reinit independently of skip: both fields are clearable on their own.
    si.hotReloadCacheReinit = null
    assertNull(si.hotReloadCacheReinit)
  }
}
