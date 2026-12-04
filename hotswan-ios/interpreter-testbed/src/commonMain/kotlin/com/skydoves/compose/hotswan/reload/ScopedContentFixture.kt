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
 * Receiver-scoped content exit (the `Row { … }` shape). [ScopedFrame]'s content is
 * `@Composable FakeRowScope.() -> Unit` (lowered to `Function3`); the interpreter runs the nested stream via
 * `OP_INVOKE_COMPOSABLE_CONTENT_SCOPED` with the scope prepended as `params[0]`, so scope members such as
 * [FakeRowScope.stamp] can be called on it.
 */

/** A fake `RowScope`. */
class FakeRowScope(val tag: String) {
    /** A scope member (like `Modifier.weight`), reachable only with the scope instance. */
    fun stamp(value: String): String = "$tag:$value"
}

/** The scope instance [ScopedFrame] passes to its content. */
val scopedFrameScope: FakeRowScope = FakeRowScope("frame")

/** Headless side channel for [ScopedFrame]. */
object ScopedFrameRecorder {
    /** How many times [ScopedFrame] executed. */
    var invocations: Int = 0

    /** [ScopedFrame]'s own `remember`ed token; must survive a reload. */
    var rememberToken: Any? = null

    fun reset() {
        invocations = 0
        rememberToken = null
    }
}

/** The scoped-content exit target: remembers its own token and invokes the content over [scopedFrameScope]. */
@ComposableThunk
@Composable
fun ScopedFrame(content: @Composable FakeRowScope.() -> Unit) {
    val token = remember { Any() }
    ScopedFrameRecorder.invocations++
    ScopedFrameRecorder.rememberToken = token
    scopedFrameScope.content() // the nested interpreted children run here, with the scope as the receiver
}

/** The exit id for [ScopedFrame]; the scoped content parameter hashes as the lowered `kotlin.Function3`. */
val SCOPED_FRAME_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.ScopedFrame", "kotlin.Function3")

/** Registered-function id of [FakeRowScope.stamp] (declaring class + name; the receiver is passed as `args[0]`). */
val FAKE_ROW_SCOPE_STAMP_ID: Int =
    "com.skydoves.compose.hotswan.reload.FakeRowScope.stamp(kotlin.String)".hashCode()
