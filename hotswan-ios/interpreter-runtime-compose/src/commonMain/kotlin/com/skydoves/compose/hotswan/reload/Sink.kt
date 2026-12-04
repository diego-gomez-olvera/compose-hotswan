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

import androidx.compose.runtime.MutableState

/**
 * Side channel read by headless tests; it has no compose.ui nodes, so macosArm64 needs no windowing.
 *
 * The Sink-specific interpreter ops (`OP_EMIT`, `OP_INVOKE_EMIT`, the `counter` hand-out of `OP_REMEMBER_STATE`
 * and the [recomposeCount] side channel) read the block's first value parameter as a [Sink] (see
 * `Array<Any?>.sink` in `Interpreter.kt`), so the type ships with the runtime. The reloadable subjects that use
 * it live in `:interpreter-testbed`.
 */
class Sink {
    var text: String = ""
    var counter: MutableState<Int>? = null

    /**
     * The `OP_REMEMBER_STATE_CONST` hand-out, the non-Int analogue of [counter]: the interpreter hands the
     * remembered `MutableState<Any?>` (seeded from the constant pool) to a Sink first parameter so a headless
     * test can read and mutate it across a reload. For a non-Sink stream the hand-out is a no-op.
     */
    var stateConst: MutableState<Any?>? = null

    /**
     * Bumped every time a reloadable body (baseline or interpreted) runs for this sink, so a test can count
     * recompositions. Baselines bump it in source (`sink.recomposeCount++`); the interpreter bumps it in
     * [runOps]. `PerKeyReloadTest` uses it to check that `install(A)` recomposes only A.
     */
    var recomposeCount: Int = 0
}
