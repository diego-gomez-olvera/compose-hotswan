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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.uikit.LocalUIView
import androidx.compose.ui.unit.Density
import com.skydoves.compose.hotswan.reload.HotSwanSemanticsBridge
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import platform.UIKit.UIView

/**
 * The agent-driving leg is reachable in a shipped app, not only in tests of its parts.
 *
 * The transport, the walker ([com.skydoves.compose.hotswan.reload.IosAccessibilitySemanticsProvider]),
 * the id policy and the registration composable are only useful if something registers a provider;
 * otherwise every `0x17` / `0x19` frame in a real app answers `available:false`.
 *
 * Pinned here, in a real composition against a real `UIView`:
 *  - nothing is registered before;
 *  - composing [HotSwanSemanticsProviderRegistration] under a provided [LocalUIView] registers a provider;
 *  - disposing that composition takes it back out again: a provider outliving its scene would describe a
 *    tree that is no longer on screen, which is a silent lie and worse than `available:false`.
 *
 * Not covered: that `hotSwanComposeUIViewController`'s content actually calls this. That call is
 * compile-verified only, because composing it needs the controller attached to a `UIWindow` and the run
 * loop pumped. A bare `UIView` also has no accessibility mirror, so the dump is not exercised here; that
 * path is covered headlessly on `macosArm64` by `IosAccessibilitySemanticsProviderTest`.
 */
class HotSwanIosSemanticsProviderTest {

  @BeforeTest fun clean() = HotSwanSemanticsBridge.clear()

  @AfterTest fun tidy() = HotSwanSemanticsBridge.clear()

  @Test
  fun registrationInstallsAProviderForExactlyAsLongAsTheCompositionLives() {
    assertFalse(
      HotSwanSemanticsBridge.isRegistered(),
      "nothing may be registered before the composition — otherwise this test proves nothing",
    )

    var registeredWhileComposed = false
    runBlocking {
      val clock = BroadcastFrameClock()
      val recomposer = Recomposer(coroutineContext)
      val composition = Composition(NoOpSemanticsApplier(), recomposer)
      val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) {
        recomposer.runRecomposeAndApplyChanges()
      }
      try {
        withContext(clock) {
          composition.setContent {
            // Both locals are scene-provided in production and have no default: a bare `.current`
            // throws. `ComposeUIViewController` supplies them; this composition must too.
            CompositionLocalProvider(
              LocalUIView provides UIView(),
              LocalDensity provides Density(density = 3f),
            ) {
              HotSwanSemanticsProviderRegistration()
            }
          }
        }
        registeredWhileComposed = HotSwanSemanticsBridge.isRegistered()
      } finally {
        composition.dispose()
        recomposer.close()
        runner.cancel()
      }
    }

    assertTrue(
      registeredWhileComposed,
      "composing the registration under a provided LocalUIView must put a provider in the bridge — " +
        "without it every 0x17/0x19 frame in a shipped app answers `available:false`",
    )
    assertFalse(
      HotSwanSemanticsBridge.isRegistered(),
      "disposal must take the provider back out: one that outlives its scene reports a tree that is no " +
        "longer on screen, which is a silent lie and worse than an honest refusal",
    )
  }
}

/** The composition here produces no nodes; only the registration effect is under test. */
private class NoOpSemanticsApplier : AbstractApplier<Unit>(Unit) {
  override fun insertBottomUp(index: Int, instance: Unit) = Unit
  override fun insertTopDown(index: Int, instance: Unit) = Unit
  override fun move(from: Int, to: Int, count: Int) = Unit
  override fun remove(index: Int, count: Int) = Unit
  override fun onClear() = Unit
}
