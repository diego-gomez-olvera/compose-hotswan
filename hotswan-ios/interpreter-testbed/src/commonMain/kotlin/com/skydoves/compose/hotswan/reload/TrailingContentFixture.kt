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
 * A callee that emits after `content()`. On the interpreted path a content sub-stream writes into the
 * callee's own group, so "last in the sub-stream" is not "last in the group"; this fixture checks that a
 * variable-length loop at the end of a content does not disturb a trailing own slot or a trailing sibling
 * group ([TrailingLeaf]).
 */
object TrailingContainerRecorder {
    /** [TrailingContainer]'s own `remember`ed token; a new identity means its trailing slot moved. */
    var token: Any? = null

    /** [TrailingLeaf]'s token; a new identity means the trailing sibling group moved. */
    var leafToken: Any? = null

    /** How many times [TrailingContainer] executed. */
    var invocations: Int = 0

    fun reset() {
        token = null
        leafToken = null
        invocations = 0
    }
}

/** A content-taking `@Composable` that emits after its children, as real layouts do. */
@ComposableThunk
@Composable
fun TrailingContainer(content: @Composable () -> Unit) {
    content() // the nested interpreted children run here, inside TrailingContainer's own group
    val token = remember { Any() } // a trailing slot of that same group, positionally behind them
    TrailingContainerRecorder.invocations++
    TrailingContainerRecorder.token = token
    TrailingLeaf() // and a trailing sibling group, behind them in the same parent
}

/** A leaf whose token shows whether its group survived. */
@ComposableThunk
@Composable
fun TrailingLeaf() {
    TrailingContainerRecorder.leafToken = remember { Any() }
}

/** The exit id for [TrailingContainer]. */
val TRAILING_CONTAINER_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.TrailingContainer", "kotlin.Function2")

/** The exit id for [TrailingLeaf]. */
val TRAILING_LEAF_ID: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.TrailingLeaf")
