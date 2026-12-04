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
 * Loop and item-identity fixtures. [LoopRow] records `"<current text>:<text its remember slot was born with>"`
 * per row, which tells positional identity (after `[a, b, c]` -> `[c, b, a]`: `c:a  b:b  a:c`, the compiled
 * result for an unkeyed `forEach`) from item identity (`c:c  b:b  a:a`, for `key(item)`). `LoopOpsTest`
 * compares [OP_FOREACH] and [OP_START_MOVABLE_GROUP] against a compiled control.
 *
 * Every row takes an `epoch`, bumped once per step, so every (skippable) row re-runs and reports.
 */
object LoopRowRecorder {
    /** `"<text>:<bornAs>"` for every [LoopRow] executed since the last [reset], in composition order. */
    val rows: MutableList<String> = mutableListOf()

    /** How many times a row composable executed. */
    var invocations: Int = 0

    fun reset() {
        rows.clear()
        invocations = 0
    }

    /** What [LoopRow] remembers per row: the text it first composed with. Identity follows this object. */
    class Born(val text: String)
}

/** A compiled row composable driven as an exit, one per element; its `remember` holds the per-row identity. */
@ComposableThunk
@Composable
fun LoopRow(text: String, epoch: Int) {
    val born = remember { LoopRowRecorder.Born(text) }
    LoopRowRecorder.invocations++
    LoopRowRecorder.rows += "$text:${born.text}#$epoch"
}

/** The exit id for [LoopRow]. */
val LOOP_ROW_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.LoopRow", "kotlin.String", "kotlin.Int")

/** The `forEachIndexed` counterpart, recording the index it was given. */
@ComposableThunk
@Composable
fun IndexedRow(index: Int, epoch: Int) {
    LoopRowRecorder.invocations++
    LoopRowRecorder.rows += "$index#$epoch"
}

/** The exit id for [IndexedRow]. */
val INDEXED_ROW_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.IndexedRow", "kotlin.Int", "kotlin.Int")

/**
 * The `repeat(n)` counterpart, showing whether slots are reused or re-created as the count changes. It cannot
 * tell positional from item identity, since the loop variable is the position.
 */
@ComposableThunk
@Composable
fun RepeatRow(index: Int, epoch: Int) {
    val born = remember { LoopRowRecorder.Born(index.toString()) }
    LoopRowRecorder.invocations++
    LoopRowRecorder.rows += "$index:${born.text}#$epoch"
}

/** The exit id for [RepeatRow]. */
val REPEAT_ROW_ID: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.RepeatRow", "kotlin.Int", "kotlin.Int")
