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

/**
 * Node-emitting exits for the parity leg. An op-stream can put something on screen only by invoking a
 * compiled `@Composable` through [HotSwanComposableThunks], which the compiler fills only in the module that
 * owns the thunks, so these live in `commonMain` while the reloadable subjects live in the test compilation.
 * The content-taking wrappers fix their node name instead of taking leading arguments, so a refused shape is
 * never caused by the fixture.
 */

/** `Node(name)`, a leaf. */
@ComposableThunk
@Composable
fun ParityLeaf(name: String) {
    Node(name)
}

/** The exit id for [ParityLeaf]. */
val PARITY_LEAF_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.ParityLeaf", "kotlin.String")

/** `Node(name, mapOf(key to value))` with a `String` value. */
@ComposableThunk
@Composable
fun ParityText(name: String, key: String, value: String) {
    Node(name, mapOf(key to value))
}

/** The exit id for [ParityText]. */
val PARITY_TEXT_ID: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ParityText",
    "kotlin.String",
    "kotlin.String",
    "kotlin.String",
)

/** `Node(name, mapOf(key to value))` with an `Int` value (a typed const through the dispatch). */
@ComposableThunk
@Composable
fun ParityCount(name: String, key: String, value: Int) {
    Node(name, mapOf(key to value))
}

/** The exit id for [ParityCount]. */
val PARITY_COUNT_ID: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ParityCount",
    "kotlin.String",
    "kotlin.String",
    "kotlin.Int",
)

/** `Node("Box") { content() }`, the parent a `wrap-node` edit introduces. */
@ComposableThunk
@Composable
fun ParityBox(content: @Composable () -> Unit) {
    Node("Box") { content() }
}

/** The exit id for [ParityBox]; the content parameter hashes as the lowered `kotlin.Function2`. */
val PARITY_BOX_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.ParityBox", "kotlin.Function2")

/** `Node("Frame") { content() }`, the wrapper of the `hoisted-lambda-content` shape. */
@ComposableThunk
@Composable
fun ParityFrame(content: @Composable () -> Unit) {
    Node("Frame") { content() }
}

/** The exit id for [ParityFrame]. */
val PARITY_FRAME_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.ParityFrame", "kotlin.Function2")
