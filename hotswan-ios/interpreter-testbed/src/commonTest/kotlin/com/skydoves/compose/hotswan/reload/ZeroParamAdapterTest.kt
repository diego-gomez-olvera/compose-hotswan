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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The `ReloadableAdapterInjector` auto-generates the registry-driven reloadable shape for a
 * `@Composable Screen()` with no value params (the most common screen shape). The zero-param counterpart of
 * [GeneratedAdapterTest] / [BlanketAdapterTest].
 *
 * [ReloadableScreen] is a plain zero-param `@Composable` (no marker, no hand-written adapter). Under blanket
 * the pass rewrites its body to `composableLambda($composer, SCREEN_KEY, true, blockFor(SCREEN_KEY, baseline))(c, 0)`
 * (the 0-arg `ComposableLambda.invoke(c, changed)` overload), so:
 *  1. the baseline renders "Screen 0" and the recomposer settles (no infinite-recompose loop: the extracted
 *     zero-arg baseline captured nothing, so it stays a stable singleton until an op-stream is installed);
 *  2. installing a vpc=0 op-stream (no `Sink` ops, a genuine zero-param body) that exits into the compiled
 *     `@Composable` [Label] reloads the body, driving [Label] live.
 *
 * Negative control: if the zero-param body were left native, nothing would subscribe to `SCREEN_KEY`,
 * `install(...)` would be inert, [Label] would never run and the reload assertion would fail.
 */
class ZeroParamAdapterTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        ScreenRecorder.reset()
        LabelRecorder.reset()
        ReceiverRecorder.reset()
    }

    @Test
    fun zeroParamAdapterBaselineNoLoopThenReloadReachesComposableExit() = runComposition {
        // Root reads `nudge` (as in the 1-param test); the reload is driven by `install`'s per-key generation
        // bump, which invalidates ReloadableScreen's scope directly (it subscribed via `blockFor(SCREEN_KEY)`).
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ReloadableScreen()
        }
        advance()
        // No op-stream installed: the auto-generated zero-arg baseline renders and the recomposer settles (no
        // loop; `advance` fails loudly if it never idles, so this also shows the extraction captured nothing).
        assertEquals("Screen 0", ScreenRecorder.text, "zero-param auto-generated baseline renders, no infinite loop")
        assertEquals(0, LabelRecorder.invocations, "no reload yet → the EXIT composable has not run")

        // Install a vpc=0 op-stream (arity 0 → interpretBlock0) that exits into the real compiled @Composable
        // Label: a genuine zero-param reload body (no Sink write is possible, there is no first value param).
        val installed = HotSwanBlocks.install(
            SCREEN_KEY,
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Reloaded via zero-param Screen")),
            valueParamCount = 0,
        )
        assertTrue(installed, "a well-formed vpc=0 stream must install (the 0-arg interpreter arm)")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        // The body was rewritten to `composableLambda(...).invoke(c, 0)`: the installed interpreted block ran
        // and reached the compiled @Composable exit (Label executed with its threaded arg). Had the body been
        // left native, this install would have been inert and Label would never have run.
        assertEquals(
            "Reloaded via zero-param Screen",
            LabelRecorder.lastText,
            "zero-param body rewritten → the interpreted reload reached the compiled @Composable EXIT",
        )
        assertTrue(LabelRecorder.invocations >= 1, "the EXIT composable executed after the zero-param reload")
    }

    /**
     * A zero-param `@Composable` with an extension receiver, and a cross-build key check.
     *
     * An extension `@Composable`'s key carries a `^ext:` token, so it does not share a key with a same-named
     * top-level composable, and the receiver is threaded as the block's leading parameter. Both halves are
     * asserted here from the Kotlin/Native side, against a body the compiler in the other Gradle build
     * actually lowered:
     *
     *  1. the baseline renders and the recomposer settles. A captured receiver would make a fresh block
     *     every recompose (`_block != block`, an infinite loop), which `advance` fails on; threading it as a
     *     parameter keeps the block a singleton.
     *  2. the compiler-baked key equals the one this runtime computes. [RECEIVER_SCREEN_KEY] is derived here,
     *     from `hotswanFunKey` + `hotswanExtensionReceiverToken` (the runtime's own formula), in a separate
     *     Gradle build from the compiler that baked the `blockFor` site. If the two disagreed by one
     *     character the install would be inert and the reload assertion would fail; this is the only place
     *     both halves are present at once.
     *  3. the receiver really is `params[0]`. The installed stream does not load a param (a zero-user-param
     *     body), so the check is `valueParamCount = 1`: a block compiled for arity 0 would reject this install
     *     outright, and one compiled for arity 1 is a block whose single slot is the receiver.
     */
    @Test
    fun receiverdZeroParamComposableIsAdaptedAndKeyedByItsReceiver() = runComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ScreenScope().ReceiverScreen()
        }
        advance()
        assertEquals(
            "receiver-baseline",
            ReceiverRecorder.lastMarker,
            "the adapted extension must still render its baseline and SETTLE — a captured receiver would " +
                "swap `_block` every recompose and `advance` would never idle",
        )
        assertEquals(0, LabelRecorder.invocations, "no reload yet → the EXIT composable has not run")

        // vpc = 1: the block's single slot is the receiver (the composable declares no value parameter).
        val installed = HotSwanBlocks.install(
            RECEIVER_SCREEN_KEY,
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Reloaded via receiver Screen")),
            valueParamCount = 1,
        )
        assertTrue(
            installed,
            "the stream must install at the RUNTIME-derived widened key — a rejection here means this " +
                "runtime and the compiler that baked the `blockFor` site do not agree on the formula",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            "Reloaded via receiver Screen",
            LabelRecorder.lastText,
            "the extension body was rewritten and the interpreted reload reached the compiled EXIT — had " +
                "the key omitted the receiver, or had the composable been left native, this install would " +
                "have been inert",
        )
    }

    /**
     * The negative half: the receiver-free key (the same fq-name with the receiver omitted) must address
     * nothing. If it installed, an extension composable would be sharing a key with a same-named top-level
     * one.
     */
    @Test
    fun theReceiverFreeKeyNoLongerAddressesTheExtension() = runComposition {
        setContent { ScreenScope().ReceiverScreen() }
        advance()

        val preWideningKey = hotswanFunKey("com.skydoves.compose.hotswan.reload.ReceiverScreen")
        assertNotEquals(
            preWideningKey,
            RECEIVER_SCREEN_KEY,
            "the widened key must differ from the receiver-free one, or nothing was widened",
        )
        HotSwanBlocks.install(
            preWideningKey,
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("WRONG")),
            valueParamCount = 0,
        )
        Snapshot.withMutableSnapshot { }
        advance()

        assertEquals(
            "receiver-baseline",
            ReceiverRecorder.lastMarker,
            "installing at the pre-widening key must be INERT for the extension — it belongs to a " +
                "different composable now",
        )
        assertEquals(
            0,
            LabelRecorder.invocations,
            "…and the reload body must not have run at all",
        )
    }
}
