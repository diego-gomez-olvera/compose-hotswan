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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reload settle's quiescence test ([RecomposerInvalidator.recomposerIdle]) against a real `Recomposer`.
 *
 * An infinite animation keeps a coroutine waiting for the next frame, which Compose reports as `PendingWork`. That is
 * not the reload's work: with every work queue empty the reload has drained, and a settle that waits for `Idle`
 * instead pays its whole cap on any screen with such an animation. The other half matters as much: a state the
 * composition read, written and not yet recomposed, must still read as pending, or the settle would publish before
 * the reload's recompose ran.
 *
 * This source set has no Compose compiler, so the content is a hand-written restart group.
 */
class DrainQuiescenceTest {

  private class NoopApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit
    override fun insertBottomUp(index: Int, instance: Unit) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  private fun idle() = RecomposerInvalidator.recomposerIdle(javaClass.classLoader!!)

  /** One frame, once the recomposer's runner is waiting for it (a frame sent earlier is lost). */
  private suspend fun frame(clock: BroadcastFrameClock, time: Long) {
    var spins = 0
    while (!clock.hasAwaiters && spins++ < 100) yield()
    clock.sendFrame(time)
    repeat(10) { yield() }
  }

  @Test
  fun `an animation waiting for its next frame is not pending reload work, a state change is`() = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    val counter = mutableIntStateOf(0)
    var compositions = 0
    lateinit var content: (Composer, Int) -> Unit
    content = { composer, _ ->
      composer.startRestartGroup(1)
      counter.intValue
      compositions += 1
      composer.endRestartGroup()?.updateScope { c, changed -> content(c, changed) }
    }
    val composition = Composition(NoopApplier(), recomposer)
    // What an infinite animation's effect does: await the recomposer's own frame clock, forever.
    val frames = Recomposer::class.java.getDeclaredField("broadcastFrameClock")
      .apply { isAccessible = true }.get(recomposer) as MonotonicFrameClock
    val animation = launch { while (true) frames.withFrameNanos { } }
    try {
      Composition::class.java.getMethod("setContent", Function2::class.java).invoke(composition, content)
      // The first frame drains what composing and creating the state queued.
      frame(clock, 0L)
      assertTrue("the composition ran", compositions >= 1)
      assertTrue(
        "only a frame awaiter is pending: the reload has drained; " +
          RecomposerInvalidator.describeQuiescence(javaClass.classLoader!!),
        idle(),
      )
      val before = compositions

      counter.intValue += 1
      Snapshot.sendApplyNotifications()
      repeat(3) { yield() }
      assertFalse("a state the composition read was written and not recomposed: real pending work", idle())

      frame(clock, 1L)
      assertTrue("the frame recomposed it", compositions == before + 1)
      assertTrue("once recomposed, only the animation is left", idle())
    } finally {
      animation.cancelAndJoin()
      composition.dispose()
      recomposer.cancel()
      runner.cancelAndJoin()
    }
  }
}
