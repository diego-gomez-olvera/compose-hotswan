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
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import com.skydoves.compose.hotswan.reload.IosReloadCrashBackstop
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv

/**
 * The bound on `hotswan_state.bin` growth.
 *
 * `SaveableStateRegistry.performSave()` re-emits restored-but-never-consumed entries forever, and eviction
 * is unsound (the key space is flat and opaque, so an orphan key and a not-yet-visited screen's key are
 * indistinguishable). The bound is the cold-launch wipe, and it must run for consumers who never wire the
 * reload container (a manual Swift line), because [HotSwanReloadableRoot] is auto-injected by the compiler.
 *
 * These tests cover:
 *  1. the reset deletes what it claims to ([hotSwanColdLaunchReset]);
 *  2. it happens at most once per process, latched through the process environment, which survives the
 *     `dlopen` of a warm restart (a Kotlin global is per-KN-image and would come back `false`, deleting
 *     the very state the reload restores from);
 *  3. the auto-injected root triggers it, so a consumer that never wires the container is covered.
 */
@OptIn(ExperimentalForeignApi::class)
class HotSwanColdLaunchTest {

  private val fm = NSFileManager.defaultManager
  private lateinit var dir: String

  /** A per-test scratch dir standing in for the app's `Documents/`. */
  @BeforeTest
  fun setUp() {
    dir = NSTemporaryDirectory().trimEnd('/') + "/hotswan-cold-launch-" + randomSuffix()
    fm.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
    // The production latch is process-wide and this test process is long-lived across the whole test
    // binary, so clear it (directly via posix, deliberately not a test-only production API) to keep every
    // test a true cold launch.
    unsetenv(HOTSWAN_COLD_LAUNCH_LATCH)
  }

  @AfterTest
  fun tearDown() {
    fm.removeItemAtPath(dir, null)
    // Leave the production latch set, not cleared. Whatever runs next in this shared test binary must not
    // be able to trigger a default-path reset; "latched" is the inert state, "unlatched" is the one that
    // would wipe. (setUp clears it again for each of our own tests.)
    setenv(HOTSWAN_COLD_LAUNCH_LATCH, "1", 1)
    // The crash backstop is a process singleton the composed root arms; hand it back clean so a later
    // test never inherits a reload window.
    IosReloadCrashBackstop.resetForTest()
  }

  /** Genuinely unique per call: kotlin.test builds a fresh test-class instance per method, so any
   *  instance-field counter would restart at 0 and collide across methods. */
  private fun randomSuffix(): String = NSUUID.UUID().UUIDString.replace("-", "")

  private fun touch(name: String): String {
    val path = "$dir/$name"
    assertTrue(fm.createFileAtPath(path, contents = null, attributes = null), "could not create $path")
    return path
  }

  private fun mkdir(name: String): String {
    val path = "$dir/$name"
    fm.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
    return path
  }

  private fun exists(path: String): Boolean = fm.fileExistsAtPath(path)

  // ── 1. the reset deletes what it claims to ────────────────────────────────────────────────────

  @Test
  fun coldLaunchResetDeletesTheStateFile() {
    val state = touch("hotswan_state.bin")
    assertTrue(exists(state), "precondition: the state file exists")

    hotSwanColdLaunchReset(stateFilePath = state, warmRestartMarkerPath = null, documentsPath = dir)

    assertFalse(
      exists(state),
      "the cold-launch reset MUST delete the saved-state file — it is the only bound on orphan-key " +
        "growth (performSave() re-emits never-consumed keys forever and eviction is unsound), and " +
        "it is what stops a fresh cold launch from restoring the previous session's UI state.",
    )
  }

  @Test
  fun coldLaunchResetDeletesTheStaleWarmRestartMarker() {
    val marker = touch("hotswan_warm_restart")

    hotSwanColdLaunchReset(
      stateFilePath = "$dir/absent.bin",
      warmRestartMarkerPath = marker,
      documentsPath = dir,
    )

    assertFalse(
      exists(marker),
      "a marker left behind by a previous session would open the reload crash-backstop window at " +
        "STARTUP, masking a genuine startup crash",
    )
  }

  @Test
  fun coldLaunchResetPurgesStaleReloadPayloadsAndSparesEverythingElse() {
    val framework = mkdir("hotswanreload7.framework")
    val staging = mkdir(".stg_hotswanreload8")
    val sidecar = touch("hotswanreload7.framework$HOTSWAN_DELIVERY_BASE_SUFFIX")
    val keepPort = touch("hotswan_v2_port")
    val keepUser = touch("user-data.json")

    hotSwanColdLaunchReset(
      stateFilePath = "$dir/absent.bin",
      warmRestartMarkerPath = null,
      documentsPath = dir,
    )

    assertFalse(exists(framework), "a previous session's *.framework must not resurrect over the baseline")
    assertFalse(exists(staging), "in-flight .stg_* staging dirs must be purged too")
    assertFalse(
      exists(sidecar),
      "the provenance sidecar goes with the payload it describes — left behind, a re-delivered " +
        "framework of the SAME name (the IDE's counter resets to 0 every restart) would inherit a " +
        "previous session's recorded base identity, i.e. a stale answer to the question it exists for",
    )
    assertTrue(exists(keepPort), "the reset must not touch unrelated hotswan files")
    assertTrue(exists(keepUser), "the reset must never touch the app's own Documents files")
  }

  @Test
  fun coldLaunchResetOnAFreshInstallIsANoOpAndDoesNotThrow() {
    // Nothing exists yet: every branch must degrade quietly (this runs on every cold launch).
    hotSwanColdLaunchReset(
      stateFilePath = "$dir/absent.bin",
      warmRestartMarkerPath = "$dir/absent-marker",
      documentsPath = "$dir/no-such-dir",
    )
    assertTrue(exists(dir), "the scratch dir itself must survive")
  }

  // ── 2. once per process, latched through the environment ──────────────────────────────────────

  @Test
  fun resetOnceRunsTheFirstTimeAndLatchesForeverAfter() {
    val key = "HOTSWAN_TEST_LATCH_${randomSuffix()}"
    unsetenv(key)
    val state = touch("hotswan_state.bin")

    val first = hotSwanColdLaunchResetOnce(
      stateFilePath = state,
      warmRestartMarkerPath = null,
      documentsPath = dir,
      latchKey = key,
    )
    assertTrue(first, "the first call in a process IS the cold launch and must perform the reset")
    assertFalse(exists(state), "the first call must have wiped the state file")

    // Re-create it: this stands in for the live state a warm restart is about to restore from.
    touch("hotswan_state.bin")
    val second = hotSwanColdLaunchResetOnce(
      stateFilePath = state,
      warmRestartMarkerPath = null,
      documentsPath = dir,
      latchKey = key,
    )

    assertFalse(second, "a second call in the SAME process is not a cold launch and must no-op")
    assertTrue(
      exists(state),
      "the latch is load-bearing: a warm restart dlopens a SECOND KN image whose HotSwanReloadableRoot " +
        "composes and calls this again. If it re-ran, it would delete the state file the reload exists " +
        "to restore from — the exact opposite of state preservation.",
    )
    unsetenv(key)
  }

  @Test
  fun theLatchIsPublishedInTheProcessEnvironmentNotAKotlinGlobal() {
    val key = "HOTSWAN_TEST_LATCH_${randomSuffix()}"
    unsetenv(key)
    assertNull(getenv(key), "precondition: the latch is unset")

    hotSwanColdLaunchResetOnce(
      stateFilePath = "$dir/absent.bin",
      warmRestartMarkerPath = null,
      documentsPath = dir,
      latchKey = key,
    )

    // `environ` is per-process and shared by every Mach-O image linked against libSystem, so a freshly
    // `dlopen`'d KN reload image observes this, while a Kotlin `object`/global is per-KN-image and would
    // read back its initial `false`. This is the closest a unit test gets to the dlopen property (a real
    // second image needs a device).
    assertNotNull(
      getenv(key),
      "the cold-launch latch MUST live in the process environment; a Kotlin global would not survive " +
        "the dlopen of a warm restart",
    )

    // Keyed, not hardcoded: an untouched key stays unlatched (so the tests above are truly isolated).
    assertNull(getenv(key + "_OTHER"), "the latch must be keyed by name")
    unsetenv(key)
  }

  @Test
  fun anAlreadyLatchedProcessNeverResetsEvenOnItsFirstCallHere() {
    val key = "HOTSWAN_TEST_LATCH_${randomSuffix()}"
    // Pre-latched: models the swapped-in reload image, where the base image already reset at launch.
    setenv(key, "1", 1)
    val state = touch("hotswan_state.bin")

    val ran = hotSwanColdLaunchResetOnce(
      stateFilePath = state,
      warmRestartMarkerPath = null,
      documentsPath = dir,
      latchKey = key,
    )

    assertFalse(ran, "a pre-latched process must not reset")
    assertTrue(exists(state), "the swapped-in image must leave the pre-swap state file intact")
    unsetenv(key)
  }

  // ── 3. the auto-injected root triggers it ──────────────────────────────────────────────────────

  @Test
  fun theAutoInjectedReloadableRootPerformsTheColdLaunchResetWithNoContainer() {
    // No container is created anywhere in this test: this is the consumer who applied only the Gradle
    // plugin (which auto-injects hotSwanComposeUIViewController -> HotSwanReloadableRoot) and never added
    // the manual `hotSwanReloadContainerViewController(...)` Swift line. Without the root-side reset its
    // state file would grow across every launch.
    val state = touch("hotswan_state.bin")
    assertTrue(exists(state), "precondition: a previous session left a state file")

    composeRootOnceAndDispose(state)

    assertFalse(
      exists(state),
      "HotSwanReloadableRoot must perform the cold-launch reset itself. With the wipe ONLY in " +
        "the container, which consumers wire by hand, while this root is auto-injected, an app " +
        "that skipped the Swift line would accumulate orphan keys forever and silently restore the last " +
        "session's UI on a fresh launch.",
    )
  }

  @Test
  fun theRootResetsOnTheFirstCompositionOnlyNeverOnTheWarmRestartOne() {
    // Both directions in one test, so it cannot pass vacuously: composition #1 is the cold launch and must
    // wipe; composition #2 in the same process is the warm-restart image's root and must not.
    val cold = touch("first.bin")
    composeRootOnceAndDispose(cold)
    assertFalse(cold.let(::exists), "composition #1 is the cold launch and must wipe (guards against a vacuous pass below)")

    val live = touch("hotswan_state.bin")
    composeRootOnceAndDispose(live)

    assertTrue(
      exists(live),
      "a second root composition in the same process is a warm restart, not a cold launch — wiping " +
        "there would destroy the live state the restore depends on. This is what the process-wide " +
        "(not per-KN-image) latch buys.",
    )
  }

  @Test
  fun theRootScopesTheWholeResetToItsOwnStateFilesDirectory() {
    // The root receives only a state-file path. If it re-resolved `Documents/` for the purge instead of
    // deriving the directory, it would bulk-delete frameworks and staging files in a directory the caller
    // never named (in a test process: whatever NSDocumentDirectory resolves to). Everything it touches must
    // stay inside the state file's own directory.
    val state = "$dir/hotswan_state.bin"
    val marker = touch("hotswan_warm_restart")
    val framework = mkdir("hotswanreload7.framework")
    val outsideDir = "$dir-sibling"
    fm.createDirectoryAtPath(outsideDir, withIntermediateDirectories = true, attributes = null, error = null)
    val outsideFramework = "$outsideDir/untouchable.framework"
    fm.createDirectoryAtPath(outsideFramework, withIntermediateDirectories = true, attributes = null, error = null)
    try {
      assertTrue(hotSwanColdLaunchResetForRoot(state), "precondition: this call is the cold launch")

      assertFalse(exists(marker), "the marker BESIDE the state file must be cleared")
      assertFalse(exists(framework), "the payload BESIDE the state file must be purged")
      assertTrue(
        exists(outsideFramework),
        "a *.framework in ANY other directory must be untouched — the root must never bulk-delete " +
          "outside the directory of the state file it was given",
      )
    } finally {
      fm.removeItemAtPath(outsideDir, null)
    }
  }

  @Test
  fun aStateFilePathWithNoDirectoryComponentPurgesNothing() {
    // Fail-safe: no directory to scope to ⇒ no bulk delete anywhere.
    assertTrue(hotSwanColdLaunchResetForRoot("hotswan_state.bin"), "still counts as the cold launch")
  }

  // ── the tripwire (report-only; nothing is ever evicted) ───────────────────────────────────────

  @Test
  fun tripwireStaysSilentForANormalSizedSaveFile() {
    // A typical state file after a few warm restarts is about 1 KB.
    assertNull(describeOversizedStateFile(byteCount = 1191, keyCount = 40))
    assertNull(describeOversizedStateFile(byteCount = 256 * 1024 - 1, keyCount = 8_000))
    // The boundary itself: the threshold is inclusive, so exactly 256 KB does fire.
    assertNotNull(describeOversizedStateFile(byteCount = 256 * 1024, keyCount = 8_000))
  }

  @Test
  fun tripwireFiresOnceThePerLaunchBoundHasObviouslyStoppedRunning() {
    val msg = describeOversizedStateFile(byteCount = 512 * 1024, keyCount = 15_000)
    assertNotNull(msg, "256 KB of save form can only mean the cold-launch reset is not running")
    assertTrue(msg.contains("512 KB"), "the report must state the observed size: $msg")
    assertTrue(msg.contains("15000"), "the report must state the key count: $msg")
    assertTrue(
      msg.contains("cold-launch reset"),
      "the report must name the bound that broke, not just complain about size: $msg",
    )
  }

  // ── headless Compose driver (no compose.ui; the root emits no layout nodes) ────────────────────

  private class NoOpApplier : AbstractApplier<Any>(Any()) {
    override fun insertTopDown(index: Int, instance: Any) = Unit
    override fun insertBottomUp(index: Int, instance: Any) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  /**
   * Compose the real [HotSwanReloadableRoot] once against [stateFilePath], then dispose.
   *
   * Deliberately no `yield()` / `sendApplyNotifications()`; do not align this with the driver in
   * `HotSwanKeyAnchorTest`, which does yield. The root's `LaunchedEffect` binds the reload socket
   * ([HotSwanReloadServer.ensureStarted], ports 8601..8620) and runs the exit aggregator, neither of which
   * belongs in a test process (a bound port would collide with a live device session on the same machine).
   * The reset under test runs synchronously inside `remember {}` during `setContent`; the effect coroutines
   * are only launched onto this single-threaded `BlockingEventLoop` (a `MonotonicFrameClock` is not a
   * `ContinuationInterceptor`, so `withContext(clock)` cannot drain it), and `dispose()` cancels them first.
   * The port-file assertion below enforces that.
   *
   * The root is given only [stateFilePath]; [hotSwanColdLaunchResetForRoot] scopes everything else it
   * touches to that file's directory, so this can point at a scratch dir and never reach `Documents/`.
   */
  private fun composeRootOnceAndDispose(stateFilePath: String) {
    val portFile = hotSwanPortFilePath()
    val portFileExistedBefore = exists(portFile)
    runBlocking {
      val clock = BroadcastFrameClock()
      val recomposer = Recomposer(coroutineContext)
      val composition = Composition(NoOpApplier(), recomposer)
      val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) {
        recomposer.runRecomposeAndApplyChanges()
      }
      try {
        withContext(clock) {
          composition.setContent { HotSwanReloadableRoot(stateFilePath = stateFilePath) { } }
        }
      } finally {
        composition.dispose()
        recomposer.close()
        runner.cancel()
      }
    }
    assertEquals(
      portFileExistedBefore,
      exists(portFile),
      "the root's LaunchedEffect must NEVER run in this test: it would bind a reload socket on " +
        "8601..8620 (colliding with a live device session) and publish $portFile. If this fires, " +
        "someone added a yield()/delay() to the driver above.",
    )
  }
}
