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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Compose-side registration seam for the iOS semantics frames (`0x17` semantics dump and `0x19`
 * semantics action, served by `IosAgentDrivingHandler` in `:interpreter-runtime-native`). The
 * transport module holds the registry ([IosSemanticsProviderRegistry]); this module is where
 * consumers wire a provider, and `HotSwanReloadServer` picks it up per request.
 *
 * This module depends only on the Compose runtime, not compose-ui, so it cannot walk the semantics
 * tree itself. On iOS the provider is `HotSwanIosSemanticsProvider` in `:hotswan-ios`, registered
 * from `hotSwanComposeUIViewController` (inside `ComposeUIViewController`'s content, the only place
 * `LocalUIView` is guaranteed), which reads Compose's UIKit accessibility mirror through
 * `androidx.compose.ui.uikit.LocalUIView`. Compose Multiplatform 1.11 offers no public way to
 * obtain the live scene's `SemanticsOwner`. An app may also register its own provider. With none
 * registered, a dump replies `available:false` with a reason and an action replies `success:false`.
 *
 * [IosSemanticsProvider.dumpSemantics] and [IosSemanticsProvider.performAction] run on the main
 * thread (the socket server's `dispatch_sync` hop, as for `HotSwanBlocks.install`), so a provider
 * may read snapshot state and write `MutableState` directly. Registration is atomic and idempotent,
 * so it can be done from composition, for example
 * `DisposableEffect { register(me); onDispose { clear(me) } }`; pass your own provider to [clear]
 * so disposing an old scene never clears a newer one.
 */
object HotSwanSemanticsBridge {

  /** Installs [provider] as the source the `0x17`/`0x19` frames are answered from. */
  fun register(provider: IosSemanticsProvider) {
    IosSemanticsProviderRegistry.register(provider)
  }

  /** Removes the provider (only [mine], when given); frames then report no provider. */
  fun clear(mine: IosSemanticsProvider? = null) {
    IosSemanticsProviderRegistry.clear(mine)
  }

  /** Whether a provider is currently registered (diagnostics/tests). */
  fun isRegistered(): Boolean = IosSemanticsProviderRegistry.current() != null
}

/**
 * Registers [provider] for as long as the calling composition lives, so a shipped app answers
 * `0x17`/`0x19` instead of the "no provider" reply. Kept in this module so its lifecycle is covered
 * by headless composition tests.
 *
 *  - The provider is unregistered when the composition leaves, so a stale tree is never reported.
 *  - Keyed on [provider], so recomposition alone does not re-register.
 *  - Teardown passes [provider] to [HotSwanSemanticsBridge.clear]: during a warm restart the
 *    incoming root registers before the outgoing one disposes, and an unconditional clear would
 *    remove the live provider.
 *
 * A `null` [provider] registers nothing; the `available:false` reply stays in place.
 */
@Composable
fun HotSwanSemanticsRegistration(provider: IosSemanticsProvider?) {
  // One unconditional effect (no early `return`), so the group shape does not change when
  // `provider` switches between null and non-null.
  DisposableEffect(provider) {
    if (provider != null) HotSwanSemanticsBridge.register(provider)
    onDispose { if (provider != null) HotSwanSemanticsBridge.clear(provider) }
  }
}
