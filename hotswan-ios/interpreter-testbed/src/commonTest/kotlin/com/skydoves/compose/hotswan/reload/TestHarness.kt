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
package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Shared headless Compose driver for these tests: no compose.ui, and a no-op applier since the
 * subjects emit no layout nodes. Drives a real [Recomposer] via a [BroadcastFrameClock]. */

private class NoOpApplier : AbstractApplier<Any>(Any()) {
    override fun insertTopDown(index: Int, instance: Any) {}
    override fun insertBottomUp(index: Int, instance: Any) {}
    override fun remove(index: Int, count: Int) {}
    override fun move(from: Int, to: Int, count: Int) {}
    override fun onClear() {}
}

internal class CompositionScope(
    private val composition: Composition,
    private val recomposer: Recomposer,
    private val clock: BroadcastFrameClock,
    /**
     * The tree oracle, when this composition was started by [runTreeComposition]. `null` for the
     * [NoOpApplier] harness; [treeDump] then fails loudly rather than returning an empty string, because an
     * oracle that answers "" both for "nothing was composed" and for "this harness has no applier" is not
     * an oracle.
     */
    private val treeApplier: TreeApplier? = null,
) {
    fun setContent(content: @Composable () -> Unit) = composition.setContent(content)

    /**
     * What the composition emitted, one node per line, two spaces of indent per level (the same format as
     * the JVM test bench's tree-dump oracle). Only available under [runTreeComposition].
     */
    fun treeDump(): String = checkNotNull(treeApplier) {
        "treeDump() needs the tree applier: start the composition with runTreeComposition { }, not " +
            "runComposition { } (whose NoOpApplier emits nothing and could only ever answer \"\")."
    }.dump()

    /** The applier itself, for the op-count / node-identity assertions the dump cannot carry. */
    fun tree(): TreeApplier = checkNotNull(treeApplier) { "this composition has no TreeApplier" }

    /**
     * Tear the composition down mid-test, so a test can observe what `onDispose` actually does: the iOS
     * warm restart disposes a root while the process keeps running, and "what the outgoing root releases"
     * is real behaviour, not just cleanup. Idempotent: [runComposition]'s `finally` disposes again, and
     * `Composition.dispose()` tolerates that.
     */
    fun dispose() = composition.dispose()

    /**
     * Flush pending snapshot writes, then drive frames until the recomposer is idle. If it never idles
     * within the frame cap while work is still pending, fail loudly: an invalidation storm (for example a
     * mis-generated adapter whose baseline captures a fresh block every recompose, so `_block != block`
     * every frame and the scope invalidates forever) must not pass silently. A faithful reload settles in
     * a handful of frames, well under the cap.
     */
    suspend fun advance() {
        Snapshot.sendApplyNotifications()
        yield() // let the recomposer register invalidations and reach its frame await
        val maxFrames = 1000
        var guard = 0
        while (recomposer.hasPendingWork && guard++ < maxFrames) {
            clock.sendFrame(guard.toLong())
            yield()
        }
        check(!recomposer.hasPendingWork) {
            "recomposer did not settle (possible infinite recompose): still has pending work after " +
                "$maxFrames frames."
        }
    }
}

/**
 * The [runComposition] variant that composes into a real [TreeApplier], so `CompositionScope.treeDump()`
 * can answer "what is on screen" instead of "what did a fixture record into a side channel".
 * [runComposition] keeps the no-op applier.
 */
internal fun runTreeComposition(body: suspend CompositionScope.() -> Unit) =
    runCompositionWith(TreeApplier(), body)

internal fun runComposition(body: suspend CompositionScope.() -> Unit) =
    runCompositionWith(null, body)

private fun runCompositionWith(
    treeApplier: TreeApplier?,
    body: suspend CompositionScope.() -> Unit,
) = runBlocking {
    // Wire the single-module exit bridge as the interpreter's miss fallback. The interpreter lives in the
    // shipping `:interpreter-runtime-compose` module and cannot reference this testbed's compiler-filled
    // `HotSwanComposableThunks` bridge (an IR pass fills it only in this module, which owns
    // Label/Badge/Container). So the interpreter consults `HotSwanExitRegistry.invokeBridgeFallback` for an
    // unregistered id, and this idempotent wiring points that fallback at the filled bridge for the
    // bridge-fallback tests (a real app never wires this; it uses the per-module registrar). Analogous to
    // injecting `HotSwanBlocks::install` into the transport. Not reset by `HotSwanExitRegistry.clear()`
    // (it is a wiring, not a registration).
    HotSwanExitRegistry.installBridgeFallback(
        { id, args, c, changed -> HotSwanComposableThunks.invokeComposable(id, args, c, changed) },
        { id, args, content, c, changed ->
            HotSwanComposableThunks.invokeComposableWithContent(id, args, content, c, changed)
        },
    )
    val clock = BroadcastFrameClock()
    withContext(clock) {
        val recomposer = Recomposer(coroutineContext)
        val runner = launch(start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val composition = Composition(treeApplier ?: NoOpApplier(), recomposer)
        try {
            CompositionScope(composition, recomposer, clock, treeApplier).body()
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.cancel()
        }
    }
}
