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

/**
 * The EXIT surface: how an interpreted body reaches compiled code. Kotlin/Native has no reflection, so instead of
 * resolving symbols the compiler generates a `when (id) -> compiledFn` dispatch, a shape that survives `-opt`
 * dead-code elimination with a runtime id. This object is the hand-written form used to test the mechanism.
 */
object HotSwanThunks {
    fun invoke(id: Int, args: Array<Any?>): Any? =
        when (id) {
            THUNK_FORMAT -> formatText(args[0] as String, args[1] as Int)
            else -> error("unknown thunk id=$id")
        }

    /** Whether [id] resolves to a compiled thunk; used by validateOpStream to reject unknown ids early. */
    fun knows(id: Int): Boolean = id == THUNK_FORMAT
}

const val THUNK_FORMAT: Int = 100

/**
 * A compiled function an interpreted body invokes by id through [HotSwanThunks]. Only this function produces
 * the `#` separator, so `sink.text` containing it shows the interpreter dispatched into compiled code.
 */
fun formatText(prefix: String, count: Int): String = "$prefix#$count"
