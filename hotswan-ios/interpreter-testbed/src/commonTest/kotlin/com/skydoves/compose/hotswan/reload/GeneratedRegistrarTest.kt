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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The compiler-generated stored `@Composable` invoker drives Label through the registry.
 *
 * [HotSwanExitRegistrar.registerAll] is hand-declared with a no-op body; `ComposableThunkInjector` (gated
 * by `injectReloadAdapter`, on in `interpreter-testbed/build.gradle.kts`) replaces it with one
 * `HotSwanExitRegistry.register(LABEL_ID) { args, c, changed -> Label(args[0] as String, c, 0) }` per
 * eligible `@ComposableThunk`: the same lowered `@Composable` call the bridge emits, wrapped in a stored
 * lambda instead of an `if` branch. A compiler-built lambda whose body is a lowered (composer-explicit)
 * `@Composable` call can be stored in a registry and invoked dynamically by the interpreter, driving the
 * real `@Composable` Label with its `remember` state preserved. That is what an interpreter in a
 * different module needs, where the single-module compiler-filled bridge cannot help.
 *
 * The test drives Label only through the registrar: it registers no delegating invoker of its own, and
 * [HotSwanExitRegistry.lookup] returning non-null (asserted below) makes the interpreter take the registry
 * path (`invoker(args, c, 0)`), not the bridge fallback, so Label running is the compiler-generated stored
 * invoker running.
 *
 * Negative control: the `registerAll` source body is an empty no-op, and the test
 * [HotSwanExitRegistry.clear]s the registry immediately before calling it, so the only code that can make
 * `lookup(LABEL_ID)` non-null is the compiler having filled the body. With `injectReloadAdapter` off,
 * `registerAll` stays a no-op, `lookup(LABEL_ID)` is null, and the `assertNotNull` below fails (same family
 * as [GeneratedAdapterTest]).
 */
class GeneratedRegistrarTest {

    @AfterTest
    fun tearDown() {
        // Must clear: `registerAll()` populated the global registry, and leaving it dirty would break the
        // registry tests that assert an empty registry at start (for example ExitRegistryTest).
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        LabelRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** A reload stream that exits into the real @Composable [Label] with [text] as its arg (outer counter kept). */
    private fun labelStream(text: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
            arrayOf("World", text),
        )

    @Test
    fun compilerGeneratedRegistrarDrivesLabelThroughRegistryPreservingSlot() = runComposition {
        // Clean slate: the only thing that can register LABEL_ID is the compiler-filled `registerAll` below.
        HotSwanExitRegistry.clear()
        assertNull(HotSwanExitRegistry.lookup(LABEL_ID), "registry is empty before registerAll (negative-control precondition)")

        // The compiler filled `HotSwanExitRegistrar.registerAll` with a stored `@Composable` invoker. With
        // `injectReloadAdapter` off this stays a no-op and the assertNotNull fails.
        HotSwanExitRegistrar.registerAll()
        assertNotNull(
            HotSwanExitRegistry.lookup(LABEL_ID),
            "the compiler-filled registerAll registered a stored @Composable invoker for LABEL_ID " +
                "(a no-op body would leave this null)",
        )
        // The test registers no delegating invoker, so the only path to Label is the registrar's.

        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text, "compiled baseline advances")

        // Reload GreetingV3 to the interpreted body whose OP_INVOKE_COMPOSABLE(LABEL_ID) routes through the
        // registry, the compiler-generated stored invoker, and the real @Composable Label (composer threaded).
        HotSwanBlocks.install(GREETINGV3_KEY, labelViaComposableOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter is preserved through the reload (slot fidelity of the calling body).
        assertEquals("World 5", sink.text, "outer counter preserved through the registry-driven EXIT")
        // (2) The compiler-generated stored invoker reached Label with its arg, and Label did its own
        //     `remember`, only possible with a genuine composer threaded by that invoker (a plain-function
        //     exit could never remember).
        assertEquals("Hi from Label", LabelRecorder.lastText, "the compiler-generated stored invoker reached Label")
        val token1 = LabelRecorder.rememberToken
        val invocations1 = LabelRecorder.invocations
        assertNotNull(token1, "Label did its OWN remember (a real composer was threaded by the stored invoker)")
        assertTrue(invocations1 >= 1, "Label executed via the registry")

        // (3) A second reload with a different arg changes Label's input, so it re-executes (not skipped),
        //     and its own remember slot must persist across the block swap (same GREETINGV3_KEY group),
        //     giving the same token through the registry (a one-shot or fake composer would re-remember a
        //     fresh token).
        HotSwanBlocks.install(GREETINGV3_KEY, labelStream("Hi again"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second registry-driven reload")
        assertEquals("Hi again", LabelRecorder.lastText, "Label re-executed with the new arg via the registry")
        assertTrue(LabelRecorder.invocations > invocations1, "Label re-executed on the input change")
        assertSame(
            token1,
            LabelRecorder.rememberToken,
            "Label's remember slot persisted across the reload — the compiler-generated stored invoker threaded " +
                "a REAL composer into a stable group (state preserved through the cross-module registry path)",
        )
    }
}
