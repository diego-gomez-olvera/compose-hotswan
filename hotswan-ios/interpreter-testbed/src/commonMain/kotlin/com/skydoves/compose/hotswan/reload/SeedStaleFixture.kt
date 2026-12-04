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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/**
 * A compiled `remember { mutableStateOf(<const>) }`, which `RememberFactoryReinit` deliberately never re-seeds
 * (the user mutates that state), so it stays stale on the first push of a session. This fixture holds the seed
 * in compiled code so tests can reproduce that.
 */
@Reloadable
@Composable
fun SeedProbe(sink: Sink) {
    val seeded = remember { mutableStateOf<Any?>("compiled-A") }
    sink.stateConst = seeded
    sink.text = "seed ${seeded.value}"
}

/** funKey for `SeedProbe(Sink)`. */
val SEED_PROBE_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.SeedProbe", "com.skydoves.compose.hotswan.reload.Sink")

/** A compiled `remember { compute() }`: a non-constant factory that the first install cannot compare against. */
@Reloadable
@Composable
fun FactoryProbe(sink: Sink) {
    val computed = remember { listOf("compiled", "A").joinToString("-") }
    sink.text = computed
}

/** funKey for `FactoryProbe(Sink)`. */
val FACTORY_PROBE_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.FactoryProbe", "com.skydoves.compose.hotswan.reload.Sink")
