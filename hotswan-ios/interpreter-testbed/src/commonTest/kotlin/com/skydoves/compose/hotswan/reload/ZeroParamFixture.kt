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

/**
 * Zero-param reloadable `@Composable` fixtures (compiled in the interpreter-testbed test compilation under
 * `reloadAdapterBlanket=true`, like `BlanketFixture.kt`).
 *
 * A `@Composable fun Screen()` with no value params is the most common screen shape. These fixtures
 * exercise the zero-param path end to end:
 *  - [ReloadableScreen]: a plain zero-param composable the blanket pass auto-transforms into the registry
 *    reloadable shape (`composableLambda($composer, KEY, true, blockFor(KEY, baseline))(c, 0)`); its reload is
 *    driven by [ZeroParamAdapterTest] / [ZeroParamInterpreterTest].
 *  - [ReceiverScreen]: a zero-param composable with an extension receiver, adapted and keyed by its
 *    receiver.
 */

// ── Zero-param targeting subject: a plain unmarked @Composable with no value params ──────────────────────────

/** Headless side-channel [ReloadableScreen]'s baseline records into (it has no `Sink` param to write). */
object ScreenRecorder {
    /** The last text the baseline rendered ("Screen \<counter>"). The interpreted reload exits into [Label]. */
    var text: String? = null

    /** The baseline's own `remember`ed counter, exposed so a test could advance it (slot-fidelity probe). */
    var counter: MutableState<Int>? = null

    fun reset() {
        text = null
        counter = null
    }
}

/** funKey for [ReloadableScreen]: same rule as `GREETINGV4_KEY`, but with an empty value-param signature. */
val SCREEN_KEY: Int = hotswanFunKey("com.skydoves.compose.hotswan.reload.ReloadableScreen")

/**
 * A plain zero-param `@Composable` (`GreetingV4`'s body shape minus the `Sink` param, so it writes a
 * global [ScreenRecorder] instead). Under `reloadAdapterBlanket=true` the `ReloadableAdapterInjector`
 * auto-transforms it into the registry-driven reloadable shape (its baseline collapses to
 * `(Composer, Int) -> Any?` fed to the 0-arg `ComposableLambda.invoke(c, changed)` overload), so installing
 * a vpc=0 op-stream for [SCREEN_KEY] reloads its body. The `remember` + `counter.value` read make it
 * restartable/skippable like `GreetingV4`.
 */
@Composable
fun ReloadableScreen() {
    val counter = remember { mutableStateOf(0) }
    ScreenRecorder.counter = counter
    ScreenRecorder.text = "Screen ${counter.value}"
}

// ── Zero-param subject with an extension receiver ────────────────────────────────────────────────────────────

/** Headless side-channel [ReceiverScreen] records into. */
object ReceiverRecorder {
    /** The receiver's marker the baseline reads, so [ReceiverScreen] rendering its body is observable. */
    var lastMarker: String? = null

    fun reset() {
        lastMarker = null
    }
}

/** A trivial scope so [ReceiverScreen] is an extension `@Composable` (carries an extension receiver). */
class ScreenScope(val marker: String = "receiver-baseline")

/**
 * A zero-param `@Composable` with an extension receiver, adapted by the blanket pass.
 *
 * It reads `this.marker`: a transform that captured the receiver would make a fresh baseline every
 * recompose (`_block != block`, an infinite recompose loop). The adapter threads the receiver as the
 * reload block's leading parameter instead, so the baseline stays a non-capturing singleton, and gives
 * the composable a key of its own by putting the receiver type in the funKey signature under a `^ext:`
 * marker.
 *
 * [RECEIVER_SCREEN_KEY] derives that key from the runtime's own formula, so `ZeroParamAdapterTest` can
 * check that the compiler (a separate Gradle build) baked the identical one.
 */
@Composable
fun ScreenScope.ReceiverScreen() {
    ReceiverRecorder.lastMarker = marker
}

/**
 * [ReceiverScreen]'s funKey, computed the way the runtime computes it: `hotswanFunKey` over the extension
 * receiver token and no value parameters, i.e. the string `"…ReceiverScreen(^ext:…ScreenScope)"`.
 *
 * Spelled through [hotswanExtensionReceiverToken] rather than as a literal so the marker has exactly one
 * definition on this side of the build boundary; the compiler halves hold their own single definitions and
 * `ReceiverTokenCrossBuildParityTest` (in the main build) holds all three to the same characters.
 */
val RECEIVER_SCREEN_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.ReceiverScreen",
    hotswanExtensionReceiverToken("com.skydoves.compose.hotswan.reload.ScreenScope"),
)
