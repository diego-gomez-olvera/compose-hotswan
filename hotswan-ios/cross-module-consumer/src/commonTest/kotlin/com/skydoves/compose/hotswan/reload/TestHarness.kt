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

/**
 * Headless Compose driver for the cross-module test: a copy of `:interpreter-testbed`'s `TestHarness`
 * (which is `internal`/test-only there, so not visible across the module boundary). No compose.ui; a no-op
 * applier since the subjects emit no layout nodes. Drives a real [Recomposer] via a [BroadcastFrameClock].
 */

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
) {
    fun setContent(content: @Composable () -> Unit) = composition.setContent(content)

    /**
     * Flush pending snapshot writes, then drive frames until the recomposer is idle. If it never idles within
     * the frame cap while work is still pending, fail loudly: an invalidation storm must not slip through as a
     * silent pass.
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

internal fun runComposition(body: suspend CompositionScope.() -> Unit) = runBlocking {
    val clock = BroadcastFrameClock()
    withContext(clock) {
        val recomposer = Recomposer(coroutineContext)
        val runner = launch(start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val composition = Composition(NoOpApplier(), recomposer)
        try {
            CompositionScope(composition, recomposer, clock).body()
        } finally {
            composition.dispose()
            recomposer.cancel()
            runner.cancel()
        }
    }
}
