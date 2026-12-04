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

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The slot-table gate is armed by the compiler and drives itself.
 *
 * Other slot-table-gate tests wire the gate by hand: the subject is `GreetingV3`, a hand-written proto
 * that calls `HotSwanBlocks.recordCompositionData(...)` itself, and the test calls
 * `finishReloadGate(...)` itself. Neither happens in a real app, where `ReloadableAdapterInjector` emits
 * `HotSwanBlocks.recordComposition(FUN_KEY, $composer)` into every shell it generates. Without that
 * call `install` finds no composition handle, captures no baseline and arms nothing.
 *
 * This test removes both hand-wirings. Its subject is [BlanketGreeting], a plain, unmarked `@Composable`
 * that the blanket adapter transforms (the shape a real app's composables take), and the test never
 * mentions `recordCompositionData` or `finishReloadGate`. A silently corrupting reload must still be
 * detected and reverted, which can only happen if:
 *  1. the compiler put the recording call in the generated shell (otherwise: no handle, no baseline);
 *  2. it passed the shell's group composer, not the parent's (otherwise the captured shape would not
 *     contain the composable's own restart group, the anti-vacuity guard would refuse to store an empty
 *     baseline, and the gate would stay unarmed);
 *  3. it baked the same funKey the runtime resolves (otherwise the baseline is filed under a key no
 *     reload ever consults);
 *  4. the runtime's `recordComposition` scheduled the post-settle verdict itself, since nothing else
 *     calls `finishReloadGate`, neither this test nor the device reload path.
 *
 * Negative control: removing the `recordCompositionFn` emission in
 * `ReloadableAdapterInjector.tryTransform` makes [aCorruptingReloadOfAPlainComposableIsRevertedWithNoHandWiring]
 * fail: the corrupt body stays on screen as `"World 0"`.
 */
class CompilerArmedGateTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
    }

    /**
     * Remembers twice where [BlanketGreeting]'s compiled body remembers once. It runs (the extra
     * `mutableStateOf` lands on a fresh slot and `OP_EMIT` reads that one, so the preserved counter is
     * silently dropped), but it leaves an extra slot in the composable's restart group. That is the
     * silent corruption; nothing throws, and only a slot-table comparison can see it.
     */
    private val misalignedExtraStateStream: OpStream =
        OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

    @Test
    fun aCorruptingReloadOfAPlainComposableIsRevertedWithNoHandWiring() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        // Note what is absent: no `recordCompositionData`, no marker annotation, no adapter in the source.
        // BlanketGreeting is a plain `@Composable fun BlanketGreeting(sink: Sink)`.
        setContent {
            nudge.value
            BlanketGreeting(sink)
        }
        advance()
        assertEquals("Hello 0", sink.text, "the blanket-generated baseline renders")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 3 }
        advance()
        assertEquals("Hello 3", sink.text, "state advances through the generated baseline")

        assertTrue(
            HotSwanBlocks.install(BLANKET_GREETING_KEY, misalignedExtraStateStream),
            "the stream is well-formed, so it installs — the gate is what must catch it",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        // The corrupt body renders, then the self-driven verdict (recorded as a Compose side effect by the
        // compiler-injected `recordComposition`) runs after this composition applies and reverts it. A
        // second settle lets that revert's recompose land.
        advance()

        assertEquals(
            "Hello 3",
            sink.text,
            "the compiler-injected shell must ARM the slot-table gate and the runtime must DRIVE it: the " +
                "misaligned reload has to be detected and reverted to the compiled baseline (state " +
                "preserved) with no hand-written recording and no test-side finishReloadGate call. " +
                "\"World 0\" here means the reload was applied silently — the corruption this gate exists " +
                "to stop, reaching a real device",
        )
    }

    /**
     * The other direction, on the same hand-wiring-free subject: a faithful reload must survive the
     * armed gate. Otherwise a gate that rejects everything would pass, breaking every reload on a device
     * rather than only the corrupt ones.
     */
    @Test
    fun aFaithfulReloadOfAPlainComposableSurvivesTheArmedGate() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            BlanketGreeting(sink)
        }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // worldViaThunkOpStream remembers once (the baseline's slot shape) and exits into compiled code.
        assertTrue(HotSwanBlocks.install(BLANKET_GREETING_KEY, worldViaThunkOpStream))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        advance()

        assertEquals(
            "World#5",
            sink.text,
            "a slot-faithful reload must survive the armed gate with its remember state preserved — an " +
                "armed gate that reverted this would break every hot reload on device",
        )
    }
}
