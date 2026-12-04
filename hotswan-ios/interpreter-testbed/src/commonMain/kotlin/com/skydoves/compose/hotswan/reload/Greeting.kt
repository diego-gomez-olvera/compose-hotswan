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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** The funKey for `Greeting`, computed with `hotswanFunKey` exactly as the compiler bakes it in. */
val GREETING_KEY: Int =
    hotswanFunKey("com.skydoves.compose.hotswan.reload.Greeting", "com.skydoves.compose.hotswan.reload.Sink")

/** Reload nudge: the prologue reads it, so bumping it causes a state-preserving recompose. */
val reloadGeneration: MutableState<Int> = mutableStateOf(0)

// `Sink` ships with the interpreter in `:interpreter-runtime-compose` (same package).

/**
 * Prologue-divert subject. `RegistryPrologueInjector` (gated by `injectM0Prologue`) prepends, after Compose
 * lowering and before `$composer.startRestartGroup(K)`:
 * ```
 * if (HotSwanRegistry.consult(GREETING_KEY, arrayOf(sink))) return   // ← injected
 * ```
 * With an override installed, `consult` runs it and the body returns early; otherwise the baseline runs. The
 * counter is handed out via `sink.counter`, so it survives the divert.
 */
@Composable
fun Greeting(sink: Sink) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    reloadGeneration.value // subscribe: installing an override bumps this → Greeting recomposes
    sink.text = "Hello ${counter.value}" // baseline body
}
