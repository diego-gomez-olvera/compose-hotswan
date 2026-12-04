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

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Multi-param `@Composable` reloadable adapter. [TwoArg] has two value params (Sink + String), so the
 * `ReloadableAdapterInjector` pass must generalize its single-param transform to N params. Covers:
 *
 *  1. the auto-generated baseline renders using both params ("Hi 0" from label + remember counter) and
 *     the recomposer settles, so the extracted baseline captured nothing outer (all N params + `$composer`
 *     + `$changed` were remapped, keeping it a stable singleton). A capturing baseline would be a fresh
 *     instance every recompose, so `_block != block` would invalidate in an infinite loop, which the
 *     loop-detecting [CompositionScope.advance] fails on (it checks the recomposer settled).
 *  2. installing an interpreted op-stream at [TWOARG_KEY] (arity 2 → [interpretBlock2] → the 2-arg
 *     `ComposableLambda.invoke(p1, p2, c, changed)` overload) reloads the body with the `remember` slot
 *     preserved (counter still 5, "World#5"), so slot fidelity holds through the multi-param invoke.
 *
 * Negative control: with `injectReloadAdapter` off, [TwoArg] stays a plain composable, `install` has no
 * effect, and the final assertion fails (same toggle as [GeneratedAdapterTest]). The single-param
 * [GreetingV4] path is covered by [GeneratedAdapterTest].
 */
class MultiParamTest {

    @AfterTest
    fun tearDown() = HotSwanBlocks.clear()

    @Test
    fun multiParamAdapterBaselineNoLoopThenReloadPreservesSlot() = runComposition {
        val sink = Sink()
        setContent { TwoArg(sink, "Hi") }
        advance()
        // The baseline uses both params (label "Hi" + remember counter), so a1←sink and a2←label are bound
        // right, and the recomposer settled (no capture-induced loop for the 2-param extraction).
        assertEquals("Hi 0", sink.text, "multi-param auto-generated baseline renders both params, no loop")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hi 5", sink.text, "state advances through the 2-param baseline")

        // Reload via an installed op-stream: arity 2 selects interpretBlock2 and the 2-arg invoke overload.
        HotSwanBlocks.install(TWOARG_KEY, worldViaThunkOpStream, valueParamCount = 2)
        advance()

        // The 2-param adapter reloaded to the interpreted body (World#5 = exit dispatch into the compiled
        // `formatText`) and preserved the remember slot (counter still 5) across the 2-arg invoke.
        assertEquals(
            "World#5",
            sink.text,
            "multi-param adapter must reload via the 2-arg invoke with state preserved",
        )
    }
}
