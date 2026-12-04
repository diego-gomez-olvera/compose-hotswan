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
import androidx.compose.runtime.Composer
import androidx.compose.runtime.remember

/**
 * Real `@Composable` exits. An interpreted body cannot call a `@Composable` from source, so the bridge
 * [HotSwanComposableThunks] is declared here with a no-op body that the compiler (`ComposableThunkInjector`,
 * gated by `injectReloadAdapter`) replaces after Compose lowering with an id -> composable dispatch, e.g.
 * `if (id == LABEL_ID) Label(args[0] as String, c, 0)`.
 */

// `@ComposableThunk` ships in `:interpreter-runtime-compose` (same package). The compiler-filled bridge stays
// here, because the pass can fill it only in the module that owns these thunks.

/** Headless side channel for [Label] (no compose.ui nodes needed). */
object LabelRecorder {
    /** How many times [Label] executed. */
    var invocations: Int = 0

    /** The last `text` [Label] was invoked with. */
    var lastText: String? = null

    /** [Label]'s own `remember`ed token; the same instance across recompositions iff the composer is threaded. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        lastText = null
        rememberToken = null
    }
}

/**
 * A compiled `@Composable` driven as an exit via [OP_INVOKE_COMPOSABLE]. Its own `remember` shows a real
 * composer was threaded; it records into [LabelRecorder] instead of emitting nodes.
 */
@ComposableThunk
@Composable
fun Label(text: String) {
    val token = remember { Any() }
    LabelRecorder.invocations++
    LabelRecorder.lastText = text
    LabelRecorder.rememberToken = token
}

/** The exit id for [Label], computed like the compiler's `hotswanFunKey`. */
val LABEL_ID: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.Label", "kotlin.String")

/** Headless side channel for [Badge]. */
object BadgeRecorder {
    /** How many times [Badge] executed. */
    var invocations: Int = 0

    /** The last `count` [Badge] was invoked with. */
    var lastCount: Int? = null

    /** The last `loud` [Badge] was invoked with. */
    var lastLoud: Boolean? = null

    /** [Badge]'s own `remember`ed token. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        lastCount = null
        lastLoud = null
        rememberToken = null
    }
}

/** A compiled `@Composable` exit with typed (`Int`, `Boolean`) parameters, cast back by the dispatch. */
@ComposableThunk
@Composable
fun Badge(count: Int, loud: Boolean) {
    val token = remember { Any() }
    BadgeRecorder.invocations++
    BadgeRecorder.lastCount = count
    BadgeRecorder.lastLoud = loud
    BadgeRecorder.rememberToken = token
}

/** The exit id for [Badge]. */
val BADGE_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.Badge", "kotlin.Int", "kotlin.Boolean")

/** Headless side channel for [Container]. */
object ContainerRecorder {
    /** How many times [Container] executed. */
    var invocations: Int = 0

    /** [Container]'s own `remember`ed token; must survive a reload. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        rememberToken = null
    }
}

/**
 * A compiled `@Composable` taking children, driven via [OP_INVOKE_COMPOSABLE_CONTENT]: the interpreter
 * builds a lowered `(Composer, Int) -> Unit` content lambda running a nested op-stream, which runs inside
 * Container's own group.
 */
@ComposableThunk
@Composable
fun Container(content: @Composable () -> Unit) {
    val token = remember { Any() }
    ContainerRecorder.invocations++
    ContainerRecorder.rememberToken = token
    content() // the nested interpreted children run here, inside Container's group
}

/**
 * The exit id for [Container]. Uses `kotlin.Function2`, the parameter type after Compose lowering, because
 * the compiler computes funKeys after lowering.
 */
val CONTAINER_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.Container", "kotlin.Function2")

/** What [AfterContent] remembered after its content ran. */
object AfterContentRecorder {
    var after: Any? = null

    fun reset() {
        after = null
    }
}

/**
 * A callee that writes its own slot after `content()`. Because every content is built wrapped in its own
 * group, a content's `remember` never takes the slot `after` owns.
 */
@ComposableThunk
@Composable
fun AfterContent(content: @Composable () -> Unit) {
    content()
    val after = remember { Any() }
    AfterContentRecorder.after = after
}

/** The exit id for [AfterContent]. */
val AFTER_CONTENT_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.AfterContent", "kotlin.Function2")

/**
 * The compiled `@Composable` exit bridge. [invokeComposable] has a no-op body that
 * `ComposableThunkInjector` replaces with one branch per `@ComposableThunk`; without the pass, or for an
 * unknown id, it stays a no-op and nothing renders.
 */
object HotSwanComposableThunks {
    @Suppress("UNUSED_PARAMETER")
    fun invokeComposable(id: Int, args: Array<Any?>, c: Composer, changed: Int) {
        // Replaced by ComposableThunkInjector when injectReloadAdapter is on; a safe no-op otherwise.
    }

    /**
     * The content-taking bridge: forwards [content], already a lowered `(Composer, Int) -> Unit`, into the
     * target's content parameter. Replaced by the compiler like [invokeComposable].
     */
    @Suppress("UNUSED_PARAMETER")
    fun invokeComposableWithContent(
        id: Int,
        args: Array<Any?>,
        content: (Composer, Int) -> Unit,
        c: Composer,
        changed: Int,
    ) {
        // Replaced by ComposableThunkInjector when injectReloadAdapter is on; a safe no-op otherwise.
    }
}
