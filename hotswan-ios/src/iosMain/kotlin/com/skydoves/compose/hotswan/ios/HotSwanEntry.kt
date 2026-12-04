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

import androidx.compose.runtime.Composable
import androidx.compose.ui.uikit.ComposeUIViewControllerConfiguration
import androidx.compose.ui.window.ComposeUIViewController
import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
import platform.UIKit.UIViewController

/**
 * Drop-in replacement for [androidx.compose.ui.window.ComposeUIViewController] that wraps [content]
 * in [HotSwanReloadableRoot], so a warm-restart hot reload preserves saveable state.
 *
 * The HotSwan Gradle plugin rewrites `ComposeUIViewController { … }` calls in an instrumented iOS
 * entry to this function, so no manual wrapping is needed; calling it directly also works. The
 * overloads mirror `ComposeUIViewController`'s signatures so the rewrite preserves the arguments.
 */
@Suppress("FunctionName")
public fun hotSwanComposeUIViewController(
  content: @Composable () -> Unit,
// [hotSwanContainEntryThrow]: in a reload image a throw here is contained instead of aborting the
// process at the ObjC-export bridge; in the baseline image it propagates.
): UIViewController = hotSwanContainEntryThrow {
  // Create the literal-patch state before the first composition reads it ([Interpreter.prime]).
  Interpreter.prime()
  // Forward `content = content` (never `{ content() }`) and keep the semantics provider a sibling
  // of the root: a lambda wrapping the app content here would add an ancestor group keyed by this
  // file's source offsets to every `rememberSaveable` key (see [HotSwanReloadableRoot]). The
  // provider needs `LocalUIView`, which only `ComposeUIViewController`'s content provides.
  ComposeUIViewController(
    content = {
      HotSwanSemanticsProviderRegistration()
      HotSwanReloadableRoot(content = content)
    },
  )
}

/** `configure`-carrying overload of [hotSwanComposeUIViewController]. */
@Suppress("FunctionName")
public fun hotSwanComposeUIViewController(
  configure: ComposeUIViewControllerConfiguration.() -> Unit,
  content: @Composable () -> Unit,
// Same reload-image throw containment as the single-content overload above.
): UIViewController = hotSwanContainEntryThrow {
  // Create the literal-patch state before the first composition reads it ([Interpreter.prime]).
  Interpreter.prime()
  // Same forwarding and provider placement as the single-content overload above.
  ComposeUIViewController(
    configure,
    content = {
      HotSwanSemanticsProviderRegistration()
      HotSwanReloadableRoot(content = content)
    },
  )
}
