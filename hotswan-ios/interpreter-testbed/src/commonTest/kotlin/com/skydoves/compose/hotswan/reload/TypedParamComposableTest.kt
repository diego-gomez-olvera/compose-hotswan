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
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The interpreter passes typed (non-`String`) args to a real `@Composable`.
 *
 * [ComposableExitTest] threads a `String` arg. Here the interpreted body reloads [GreetingV3] to an
 * `OP_INVOKE_COMPOSABLE` that invokes the real compiled `@Composable` [Badge]`(count: Int, loud: Boolean)`.
 * The interpreter packs the typed consts (`Int` 5, `Boolean` true) from its `Any?` const pool into the
 * args array; the compiler-generated dispatch casts them back to the declared types (`args[0] as Int`,
 * `args[1] as Boolean`) before calling. Covers:
 *  1. the outer interpreter counter survives the reload;
 *  2. [Badge] ran with the correct `Int` and `Boolean` values (typed args threaded, not stringified);
 *  3. [Badge]'s own `remember` executed (genuine composer);
 *  4. a second reload with different typed args re-executes [Badge] and its `remember` slot persists.
 *
 * Depends on the compiler pass (`injectReloadAdapter` on) having filled `invokeComposable`; with the flag
 * off the dispatch stays a no-op and assertions (2) to (4) fail.
 */
class TypedParamComposableTest {

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        BadgeRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** A reload stream that exits into the real @Composable [Badge] with typed ([count]:Int, [loud]:Boolean) args. */
    private fun badgeStream(count: Int, loud: Boolean): OpStream =
        OpStream(
            intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 1, 2),
            arrayOf("World", count, loud),
        )

    @Test
    fun interpreterDrivesRealComposableBadgeWithTypedArgs() = runComposition {
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        assertEquals("Hello 0", sink.text, "compiled baseline")

        Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
        advance()
        assertEquals("Hello 5", sink.text)

        // Reload to the interpreted body that exits into Badge(5, true) with typed (Int/Boolean) args.
        HotSwanBlocks.install(GREETINGV3_KEY, badgeViaComposableOpStream)
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        // (1) The outer interpreter counter is preserved through the reload.
        assertEquals("World 5", sink.text, "outer counter preserved through the typed-arg composable-calling body")

        // (2) Badge ran with the correct Int and Boolean (the typed args were cast back to their declared types).
        assertEquals(5, BadgeRecorder.lastCount, "Badge received the Int arg 5 (not a stringified value)")
        assertEquals(true, BadgeRecorder.lastLoud, "Badge received the Boolean arg true")
        // (3) Badge did its own remember, so a genuine composer was threaded.
        val token1 = BadgeRecorder.rememberToken
        val invocations1 = BadgeRecorder.invocations
        assertNotNull(token1, "Badge's own remember produced a token (requires a real composer)")
        assertTrue(invocations1 >= 1, "Badge executed")

        // (4) A second reload with different typed args changes Badge's input, so it re-executes, and its own
        //     remember slot must persist across the block swap (same GREETINGV3_KEY group), giving the same token.
        HotSwanBlocks.install(GREETINGV3_KEY, badgeStream(7, false))
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()
        assertEquals("World 5", sink.text, "outer counter still preserved through the second reload")
        assertEquals(7, BadgeRecorder.lastCount, "Badge re-executed with the new Int arg 7")
        assertEquals(false, BadgeRecorder.lastLoud, "Badge re-executed with the new Boolean arg false")
        assertTrue(BadgeRecorder.invocations > invocations1, "Badge re-executed on the typed-input change")
        assertSame(
            token1,
            BadgeRecorder.rememberToken,
            "Badge's remember slot must persist across the reload — the interpreter threaded a REAL " +
                "composer into a stable group (a one-shot would re-remember a fresh token)",
        )
    }
}
