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
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.currentCompositeKeyHash
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Pins the mechanism [HotSwanReloadableRoot]'s `key(ROOT_ANCHOR)` relies on to keep a change inside the root
 * from wiping every consumer's saved state.
 *
 * `rememberSaveable` keys its save slot on `currentCompositeKeyHash`, which the runtime accumulates over
 * ancestors as `h = (((h rol 3) xor groupKey) rol 3) xor rGroupIndex`. `rGroupIndex` is the group's ordinal
 * among its object-key-less siblings, so every `remember`/`LaunchedEffect`/`DisposableEffect` added above the
 * provider inside `HotSwanReloadableRoot` would shift the ordinal of everything after it and re-key the
 * entire app's saved state.
 *
 * An object-keyed (movable) group is entered with `effectiveRGroupIndex = 0` instead, which makes
 * `key(…)`-anchored content position-independent. These two tests are the discriminating pair: the anchored
 * subtree must be immune to a changing number of preceding siblings, and the unanchored one must not be. If
 * the control ever went green, the anchor would have stopped doing anything and the guard would be vacuous.
 */
class HotSwanKeyAnchorTest {

  private companion object {
    /** Must match `HotSwanReloadableRoot.ROOT_ANCHOR`'s role, not its text; any constant will do here. */
    const val ANCHOR = "hotswan-root-anchor-test"
  }

  // ── headless Compose driver (no compose.ui; the subjects emit no layout nodes) ────────────────
  private class NoOpApplier : AbstractApplier<Any>(Any()) {
    override fun insertTopDown(index: Int, instance: Any) = Unit
    override fun insertBottomUp(index: Int, instance: Any) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  /** Compose [content] once headlessly and return everything it reported, in order. */
  private fun composeOnce(content: @Composable (report: (Int) -> Unit) -> Unit): List<Int> =
    runBlocking {
      val clock = BroadcastFrameClock()
      val recomposer = Recomposer(coroutineContext)
      val composition = Composition(NoOpApplier(), recomposer)
      val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
      val captured = mutableListOf<Int>()
      try {
        withContext(clock) {
          composition.setContent { content { captured += it } }
          Snapshot.sendApplyNotifications()
          yield()
        }
      } finally {
        composition.dispose()
        recomposer.close()
        runner.cancel()
      }
      captured.toList()
    }

  /** A sibling group standing in for a `remember`/effect written above the provider. */
  @Composable private fun Sibling() {
    remember { Any() }
  }

  /** Reports the composite key hash the app subtree would be keyed under. */
  @Composable private fun Probe(report: (Int) -> Unit) {
    report(currentCompositeKeyHash)
  }

  /**
   * The same `key(ANCHOR)` written at two different source positions in one function body, the second
   * preceded by three extra composable call sites. This is the compile-time shape of "someone added effects
   * above the provider in `HotSwanReloadableRoot`", modelled as two real call sites rather than a
   * runtime-varying loop (a loop is one group, so its iteration count does not move the ordinal of what
   * follows).
   */
  @Composable
  private fun AnchoredAtTwoPositions(report: (Int) -> Unit) {
    key(ANCHOR) { Probe(report) }
    Sibling()
    Sibling()
    Sibling()
    key(ANCHOR) { Probe(report) }
  }

  /** Same two positions, without the anchor. */
  @Composable
  private fun UnanchoredAtTwoPositions(report: (Int) -> Unit) {
    Probe(report)
    Sibling()
    Sibling()
    Sibling()
    Probe(report)
  }

  @Test
  fun anchoredContentIsImmuneToItsPositionInTheBody() {
    val hashes = composeOnce { report -> AnchoredAtTwoPositions(report) }
    assertEquals(2, hashes.size, "expected both probes to report, got $hashes")
    assertEquals(
      hashes[0],
      hashes[1],
      "key(ANCHOR) must pin the composite key hash regardless of WHERE in the body it sits — an " +
        "object-keyed group contributes only dataKey.hashCode() with rGroupIndex forced to 0. This " +
        "is what stops a HotSwan version bump (one more remember/LaunchedEffect above the provider) " +
        "from re-keying and resetting every consumer's rememberSaveable state. Got $hashes",
    )
  }

  @Test
  fun unanchoredContentIsNotImmune_theControl() {
    val hashes = composeOnce { report -> UnanchoredAtTwoPositions(report) }
    assertEquals(2, hashes.size, "expected both probes to report, got $hashes")
    assertNotEquals(
      hashes[0],
      hashes[1],
      "control: WITHOUT the anchor, moving the content down the body MUST change its composite key " +
        "hash (that is the whole defect). If this ever passes, rGroupIndex stopped participating " +
        "and the anchor test above has become vacuous. Got $hashes",
    )
  }
}
