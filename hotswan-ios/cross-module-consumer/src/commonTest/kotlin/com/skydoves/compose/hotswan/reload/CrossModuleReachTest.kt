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
 * Cross-module reach. The interpreter, registry, bridge, and GreetingV3 all live in `:interpreter-testbed`.
 * [RemoteBadge] + [registerConsumerExits] live here, in `:cross-module-consumer`, a different module. This test
 * proves the interpreter in `:interpreter-testbed` drives [RemoteBadge] (compiled and registered here) through the
 * shared [HotSwanExitRegistry]: the reach the single-module compiler-filled bridge cannot provide.
 *
 * It is genuinely cross-module, not a same-module fallback: `:interpreter-testbed`'s bridge
 * (`HotSwanComposableThunks.invokeComposable`) was filled by `:interpreter-testbed`'s own compile with its own
 * thunks (Label/Badge/Container), with no branch for [RemoteBadge], so the interpreter's fallback
 * (`invoker == null → bridge`) no-ops for [REMOTE_BADGE_ID]. The only way [RemoteBadge] runs is the registry
 * path: [registerConsumerExits] (filled by this module's compile) stored a `@Composable` invoker into
 * [HotSwanExitRegistry] (the shared `object` in `:interpreter-testbed`, so both modules link the same instance),
 * and the interpreter's `lookup(REMOTE_BADGE_ID)` finds it.
 *
 * Negative control: the [registerConsumerExits] source body is a no-op, and the test
 * [HotSwanExitRegistry.clear]s immediately before calling it, so the only code that can make
 * `lookup(REMOTE_BADGE_ID)` non-null is the consumer's compile having filled the body. With `injectReloadAdapter`
 * off for `:cross-module-consumer`, `registerConsumerExits` stays a no-op and the `assertNotNull` below fails.
 */
class CrossModuleReachTest {

    @AfterTest
    fun tearDown() {
        // Must clear: registerConsumerExits() populated the global registry shared with `:interpreter-testbed`.
        HotSwanExitRegistry.clear()
        HotSwanBlocks.clear()
        RemoteBadgeRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** A reload stream that exits into the other module's @Composable [RemoteBadge] with [text] (outer counter kept). */
    private fun remoteBadgeStream(text: String): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, REMOTE_BADGE_ID, 1, 1),
            arrayOf("World", text),
        )

    @Test
    fun interpreterInM0RegistryReachesRemoteBadgeInConsumerViaSharedRegistryPreservingSlot() = runComposition {
        // Clean slate, so the only thing that can register REMOTE_BADGE_ID is the consumer's compiler-filled
        // registerConsumerExits below (interpreter-testbed's own registrar does not know RemoteBadge).
        HotSwanExitRegistry.clear()
        assertNull(
            HotSwanExitRegistry.lookup(REMOTE_BADGE_ID),
            "registry is empty before registerConsumerExits (negative-control precondition)",
        )

        // The consumer's compile filled `registerConsumerExits` (a @HotSwanExitRegistrarFn no-op) with a stored
        // @Composable invoker for RemoteBadge. With injectReloadAdapter off this stays a no-op.
        registerConsumerExits()
        assertNotNull(
            HotSwanExitRegistry.lookup(REMOTE_BADGE_ID),
            "the consumer's compiler-filled registerConsumerExits registered a stored @Composable invoker for " +
                "REMOTE_BADGE_ID (a no-op body would leave this null)",
        )

        // Drive interpreter-testbed's interpreter through GreetingV3 (compiled + instrumented in :interpreter-testbed). Baseline.
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text, "compiled baseline advances")

        // Reload GreetingV3 to an interpreted body whose OP_INVOKE_COMPOSABLE(REMOTE_BADGE_ID) routes through the
        // shared registry → the consumer's compiler-generated stored invoker → RemoteBadge (the other module's
        // @Composable), composer threaded across the module boundary.
        HotSwanBlocks.install(GREETINGV3_KEY, remoteBadgeStream("Hi from RemoteBadge"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) Outer interpreter counter preserved through the reload (slot fidelity of the :interpreter-testbed body).
        assertEquals("World 5", sink.text, "outer counter preserved through the cross-module registry-driven EXIT")
        // (2) The interpreter in :interpreter-testbed reached RemoteBadge in :cross-module-consumer with its arg, and
        //     RemoteBadge did its own remember, only possible with a genuine composer threaded across modules.
        assertEquals(
            "Hi from RemoteBadge",
            RemoteBadgeRecorder.lastText,
            "the :interpreter-testbed interpreter reached RemoteBadge compiled in :cross-module-consumer",
        )
        val token1 = RemoteBadgeRecorder.rememberToken
        val invocations1 = RemoteBadgeRecorder.invocations
        assertNotNull(token1, "RemoteBadge did its OWN remember (a real composer was threaded across the module boundary)")
        assertTrue(invocations1 >= 1, "RemoteBadge executed via the shared cross-module registry")

        // (3) Second reload with a different arg → RemoteBadge's input changed → re-executes (not skipped), and
        //     its own remember slot must persist across the block swap (same GREETINGV3_KEY group) → the same
        //     token, reached through the shared registry (a one-shot or fake composer would re-remember a fresh
        //     token).
        HotSwanBlocks.install(GREETINGV3_KEY, remoteBadgeStream("Hi again"))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second cross-module reload")
        assertEquals("Hi again", RemoteBadgeRecorder.lastText, "RemoteBadge re-executed with the new arg cross-module")
        assertTrue(RemoteBadgeRecorder.invocations > invocations1, "RemoteBadge re-executed on the input change")
        assertSame(
            token1,
            RemoteBadgeRecorder.rememberToken,
            "RemoteBadge's remember slot persisted across the reload — a REAL composer was threaded into a stable " +
                "group across the module boundary (state preserved through the shared cross-module registry path)",
        )
    }
}
