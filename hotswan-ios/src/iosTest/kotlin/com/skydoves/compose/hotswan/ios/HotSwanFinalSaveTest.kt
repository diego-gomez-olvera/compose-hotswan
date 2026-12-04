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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import com.skydoves.compose.hotswan.reload.IosReloadCrashBackstop
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.setenv

/**
 * Who is allowed to write `hotswan_state.bin`, and when.
 *
 * A warm restart `dlopen`s the new image and swaps the hosted view controller, which tears the outgoing
 * composition down and builds the incoming one. Both run against the same file, so the outgoing root must
 * not write it from `onDispose`.
 *
 * That write is unsound by construction, not by timing: `SaveableStateRegistry.performSave()` reports the
 * entries still in `restored` (never consumed by this composition) plus the entries of every provider still
 * registered. Compose forgets children before the ancestor `DisposableEffect` that hosts the root's save
 * hook, so by the time `onDispose` runs the live providers have already unregistered and what comes back is
 * a strict subset. Writing it replaces a complete snapshot with a truncated one, and an incoming restore
 * that loses the race reads the truncation and the user silently loses their screen.
 *
 * The two tests below are a pair: the first pins the mechanism (so the second cannot pass vacuously), the
 * second pins the policy that follows from it.
 */
@OptIn(ExperimentalForeignApi::class)
class HotSwanFinalSaveTest {

  private companion object {
    /** A key this composition really consumes, i.e. one backed by a live provider until teardown. */
    const val LIVE = "e2e-live-key"

    /**
     * A key the composition never asks for. `performSave()` re-emits exactly these forever, which is what
     * makes the dispose-time save non-empty (and therefore able to overwrite the file) instead of harmlessly
     * empty. In a real app this is what an edit that moves composition keys leaves behind.
     */
    const val ORPHAN = "e2e-orphan-key"
  }

  private val fm = NSFileManager.defaultManager
  private lateinit var dir: String

  @BeforeTest
  fun setUp() {
    dir = NSTemporaryDirectory().trimEnd('/') + "/hotswan-final-save-" + NSUUID.UUID().UUIDString.replace("-", "")
    fm.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
    // Every root here stands in for a warm-restart root: the baseline image has already performed the
    // cold-launch reset, so the process latch is set and the seeded state file survives composition.
    // (Without this the root would wipe the very file under test; see HotSwanColdLaunchTest.)
    setenv(HOTSWAN_COLD_LAUNCH_LATCH, "1", 1)
  }

  @AfterTest
  fun tearDown() {
    fm.removeItemAtPath(dir, null)
    // Composing the real root arms the crash backstop (`IosReloadCrashBackstop.installHook()` runs
    // synchronously inside its `remember`), which is a process singleton in a shared test binary, so hand
    // it back clean as HotSwanColdLaunchTest does.
    IosReloadCrashBackstop.resetForTest()
    // The cold-launch latch is deliberately left set. "Latched" is the inert state (nothing can trigger a
    // default-path wipe); "unlatched" is the one that would destroy a live state file.
    // HotSwanColdLaunchTest clears it in its own setUp, so it is unaffected either way.
  }

  // ── 1. the mechanism: a torn-down registry reports a strict subset ─────────────────────────────

  @Test
  fun performSaveOnATornDownCompositionLosesEveryLiveProvider() {
    val registry = SaveableStateRegistry(
      restoredValues = mapOf(ORPHAN to listOf<Any?>(7)),
      canBeSaved = { true },
    )
    var whileComposed: Map<String, List<Any?>> = emptyMap()

    composeOnceAndDispose(
      content = {
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
          rememberSaveable(key = LIVE) { 42 }
        }
      },
      whileStillComposed = { whileComposed = registry.performSave() },
    )

    assertEquals(
      setOf(LIVE, ORPHAN),
      whileComposed.keys,
      "precondition: while the composition is alive, performSave() sees the live provider AND the " +
        "never-consumed restored entry",
    )
    assertEquals(
      setOf(ORPHAN),
      registry.performSave().keys,
      "THE MECHANISM: once the composition is disposed, the live provider has unregistered and " +
        "performSave() silently returns a STRICT SUBSET. Anything that writes this value to the state " +
        "file is writing a truncation, not a snapshot. If this ever reports both keys, the ordering " +
        "guarantee this whole area rests on has changed and the policy test below is vacuous.",
    )
  }

  // ── 2. the policy: a root being torn down reports, but never writes ────────────────────────────

  @Test
  fun aDisposingRootMustNotOverwriteTheStateFileWithItsTruncatedSave() {
    val state = "$dir/hotswan_state.bin"
    // Stands in for the newest complete snapshot the periodic save loop had already committed.
    assertTrue(
      HotSwanStateCodec.writeToFile(state, mapOf(LIVE to listOf<Any?>(42), ORPHAN to listOf<Any?>(7))),
      "precondition: seed a complete two-key snapshot",
    )

    composeRootOnceAndDispose(state) { rememberSaveable(key = LIVE) { 0 } }

    val after = assertNotNull(
      HotSwanStateCodec.readFromFile(state),
      "the state file must still be readable after the root is disposed",
    )
    assertEquals(
      setOf(LIVE, ORPHAN),
      after.keys,
      "A root that is being torn down must NOT write the state file. Its performSave() has already " +
        "lost every live provider (see the mechanism test above), so the write replaces the complete " +
        "snapshot with the orphan-only remainder — and the incoming warm-restart root, which reads the " +
        "same path, then restores half the state and drops the user back to the start destination. " +
        "The periodic loop already committed a complete snapshot before teardown began; that is the " +
        "one the incoming image must read.",
    )
    assertEquals(
      listOf<Any?>(42),
      after[LIVE],
      "the live key must keep the value the complete snapshot held, not be resurrected empty",
    )
  }

  // ── headless Compose drivers ───────────────────────────────────────────────────────────────────

  private class NoOpApplier : AbstractApplier<Any>(Any()) {
    override fun insertTopDown(index: Int, instance: Any) = Unit
    override fun insertBottomUp(index: Int, instance: Any) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  private fun composeOnceAndDispose(
    content: @Composable () -> Unit,
    whileStillComposed: () -> Unit = {},
  ) = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext)
    val composition = Composition(NoOpApplier(), recomposer)
    val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) {
      recomposer.runRecomposeAndApplyChanges()
    }
    try {
      withContext(clock) {
        composition.setContent(content)
        whileStillComposed()
      }
    } finally {
      composition.dispose()
      recomposer.close()
      runner.cancel()
    }
  }

  /**
   * Compose the real [HotSwanReloadableRoot] against [stateFilePath] with [content] under it, then dispose:
   * exactly the outgoing half of a warm restart.
   *
   * No `yield()` / `sendApplyNotifications()`, deliberately (the same invariant `HotSwanColdLaunchTest`
   * documents and asserts): draining the effect coroutines would bind the reload socket (8601..8620) from a
   * test process. Everything under test is synchronous: the restore happens in `remember {}` during
   * `setContent`, and the final-save hook in `dispose()`.
   */
  private fun composeRootOnceAndDispose(stateFilePath: String, content: @Composable () -> Unit) {
    val portFile = hotSwanPortFilePath()
    val portFileExistedBefore = fm.fileExistsAtPath(portFile)
    composeOnceAndDispose(
      content = { HotSwanReloadableRoot(stateFilePath = stateFilePath, content = content) },
    )
    assertEquals(
      portFileExistedBefore,
      fm.fileExistsAtPath(portFile),
      "the root's LaunchedEffect must NEVER run in this test: it would bind a reload socket on " +
        "8601..8620 (colliding with a live device session) and publish $portFile",
    )
  }
}
