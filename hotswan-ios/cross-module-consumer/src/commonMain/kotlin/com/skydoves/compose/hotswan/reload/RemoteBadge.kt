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
import androidx.compose.runtime.remember

/**
 * An exit target in a different module from the interpreter. The compiler fills [registerConsumerExits] with
 * `HotSwanExitRegistry.register(REMOTE_BADGE_ID) { … }`, and `:interpreter-testbed`'s interpreter reaches
 * [RemoteBadge] through that shared registry; the testbed's compiler-filled bridge cannot, because the
 * compiler cannot add branches to a dependency's function body.
 */

/** Headless side channel for [RemoteBadge]. */
object RemoteBadgeRecorder {
    /** How many times [RemoteBadge] executed. */
    var invocations: Int = 0

    /** The last `text` [RemoteBadge] was invoked with. */
    var lastText: String? = null

    /** [RemoteBadge]'s own `remember`ed token; stable across recompositions iff the composer is threaded. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        lastText = null
        rememberToken = null
    }
}

/** A compiled `@Composable` exit in this module; its own `remember` shows a composer crossed the module boundary. */
@ComposableThunk
@Composable
fun RemoteBadge(text: String) {
    val token = remember { Any() }
    RemoteBadgeRecorder.invocations++
    RemoteBadgeRecorder.lastText = text
    RemoteBadgeRecorder.rememberToken = token
}

/** The cross-module exit id for [RemoteBadge]. */
val REMOTE_BADGE_ID: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.RemoteBadge", "kotlin.String")

/**
 * This module's exit registrar: a no-op body that `ComposableThunkInjector` replaces (matched by the
 * [HotSwanExitRegistrarFn] marker). The cross-module test calls it explicitly.
 */
@HotSwanExitRegistrarFn
fun registerConsumerExits() {
    // Replaced by ComposableThunkInjector when injectReloadAdapter is on; a safe no-op otherwise.
}
