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
 * Omitted-default exit fixtures on real Compose lowering. The compiler fills a runtime-masked invoker: a slot
 * holding the `HotSwanDefaultOmitted` sentinel (pushed by [OP_PUSH_DEFAULT_OMITTED]) is left to the callee's
 * own default initializer, and real values pass through.
 */

/** Headless side channel for [DefaultedTag]. */
object DefaultedTagRecorder {
    var invocations: Int = 0
    var lastText: String? = null
    var lastSuffix: String? = null
    var lastCount: Int? = null

    /** [DefaultedTag]'s own `remember` token. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        lastText = null
        lastSuffix = null
        lastCount = null
        rememberToken = null
    }
}

/** A leaf exit whose `suffix` and `count` have defaults (a reference and a primitive). */
@ComposableThunk
@Composable
fun DefaultedTag(text: String, suffix: String = "-default", count: Int = 42) {
    val token = remember { Any() }
    DefaultedTagRecorder.invocations++
    DefaultedTagRecorder.lastText = text
    DefaultedTagRecorder.lastSuffix = suffix
    DefaultedTagRecorder.lastCount = count
    DefaultedTagRecorder.rememberToken = token
}

/** funKey for [DefaultedTag]; defaults do not change the signature. */
val DEFAULTED_TAG_ID: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.DefaultedTag",
    "kotlin.String",
    "kotlin.String",
    "kotlin.Int",
)

/** Headless side channel for [DefaultedCard]. */
object DefaultedCardRecorder {
    var invocations: Int = 0
    var lastTag: String? = null

    fun reset() {
        invocations = 0
        lastTag = null
    }
}

/**
 * A content-taking exit with a defaulted non-content parameter. [OP_INVOKE_COMPOSABLE_CONTENT] passes the
 * value stack as leading arguments, so the tag (or the sentinel) arrives positionally.
 */
@ComposableThunk
@Composable
fun DefaultedCard(tag: String = "card-default", content: @Composable () -> Unit) {
    DefaultedCardRecorder.invocations++
    DefaultedCardRecorder.lastTag = tag
    content()
}

/** funKey for [DefaultedCard]. */
val DEFAULTED_CARD_ID: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.DefaultedCard",
    "kotlin.String",
    "kotlin.Function2",
)

/** Headless side channel for [OptionalContentBox]. */
object OptionalContentBoxRecorder {
    var invocations: Int = 0
    var lastTag: String? = null
    var defaultContentRan: Boolean = false

    fun reset() {
        invocations = 0
        lastTag = null
        defaultContentRan = false
    }
}

/** A content-taking exit whose content itself is defaulted; omitting it runs the callee's own default content. */
@ComposableThunk
@Composable
fun OptionalContentBox(
    tag: String,
    content: @Composable () -> Unit = { OptionalContentBoxRecorder.defaultContentRan = true },
) {
    OptionalContentBoxRecorder.invocations++
    OptionalContentBoxRecorder.lastTag = tag
    content()
}

/** funKey for [OptionalContentBox]. */
val OPTIONAL_CONTENT_BOX_ID: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.OptionalContentBox",
    "kotlin.String",
    "kotlin.Function2",
)
