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
@file:Suppress("ktlint:standard:filename") // descriptive stub filename (holds the layout factories)

package androidx.compose.foundation.layout

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

fun Modifier.padding(all: Dp): Modifier = this

fun Modifier.padding(horizontal: Dp = Dp(0f), vertical: Dp = Dp(0f)): Modifier = this

fun Modifier.fillMaxWidth(fraction: Float = 1f): Modifier = this

/**
 * The real `RowScope` member-extension shape (`fun Modifier.weight/align`: dispatch receiver = the scope,
 * extension receiver = Modifier) the op-18 scoped-content goldens exercise: a scope-member call inside a
 * `RowScope.() -> Unit` content body emits the two-receiver op-13 (`args[0]` = the scope from the nested
 * stream's `params[0]`, `args[1]` = the Modifier receiver) under the real curated ids.
 */
interface RowScope {
  fun Modifier.weight(weight: Float, fill: Boolean = true): Modifier

  fun Modifier.align(alignment: Alignment.Vertical): Modifier
}
