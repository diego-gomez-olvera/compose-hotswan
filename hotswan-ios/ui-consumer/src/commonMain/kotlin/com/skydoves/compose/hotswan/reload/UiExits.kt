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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Exit targets that emit real compose.ui layout nodes ([UiText] -> [BasicText], [UiColumn] -> [Column]), so
 * a Compose UI test on the simulator can check the interpreter drives actual nodes, not just recorders. The
 * compiler fills [registerUiExits] with their registrations in the shared `HotSwanExitRegistry`.
 */

/**
 * Emits [BasicText] with `"$text|$firstSeen"`, where `firstSeen` is remembered on first composition. After a
 * reload from "Alpha" to "Beta" the node reads `"Beta|Alpha"` only if the interpreter drove the new text and
 * the `remember` slot survived (a lost slot gives `"Beta|Beta"`).
 */
@ComposableThunk
@Composable
fun UiText(text: String) {
    val firstSeen = remember { text }
    BasicText("$text|$firstSeen")
}

/** The exit id for [UiText]. */
val UITEXT_ID: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.UiText", "kotlin.String")

/** Emits a real [Column] whose children are an interpreted content lambda (via `OP_INVOKE_COMPOSABLE_CONTENT`). */
@ComposableThunk
@Composable
fun UiColumn(content: @Composable () -> Unit) {
    Column { content() }
}

/** The exit id for [UiColumn]; the content parameter hashes as the lowered `kotlin.Function2`. */
val UICOLUMN_ID: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.UiColumn", "kotlin.Function2")

/**
 * This module's exit registrar: a no-op body that `ComposableThunkInjector` replaces (matched by the
 * [HotSwanExitRegistrarFn] marker). The UI test calls it before driving the interpreter.
 */
@HotSwanExitRegistrarFn
fun registerUiExits() {
    // Replaced by ComposableThunkInjector when injectReloadAdapter is on; a safe no-op otherwise.
}
