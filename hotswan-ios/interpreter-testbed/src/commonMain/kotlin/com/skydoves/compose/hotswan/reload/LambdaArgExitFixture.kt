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
 * An exit that takes a plain `() -> Unit`, the shape for which Compose memoizes the caller's lambda in
 * `remember(caps) { … }` within the caller's group. `ComposeMemoizationSlotCensusTest` counts the slots its
 * callers write.
 */
object ClickerRecorder {
    /** How many times [Clicker] executed. */
    var invocations: Int = 0

    /** The last `text` [Clicker] was invoked with. */
    var lastText: String? = null

    /** [Clicker]'s own `remember`ed token. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        lastText = null
        rememberToken = null
    }
}

/** Where [Clicker]'s `onClick` writes. */
object ClickSinkFixture {
    var written: Any? = null

    fun reset() {
        written = null
    }
}

/** A leaf taking a value and a `() -> Unit`, which it invokes during composition. */
@ComposableThunk
@Composable
fun Clicker(text: String, onClick: () -> Unit) {
    val token = remember { Any() }
    ClickerRecorder.invocations++
    ClickerRecorder.lastText = text
    ClickerRecorder.rememberToken = token
    onClick()
}

/** The exit id for [Clicker]; the lambda parameter hashes as `kotlin.Function0`. */
val CLICKER_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.Clicker", "kotlin.String", "kotlin.Function0")
