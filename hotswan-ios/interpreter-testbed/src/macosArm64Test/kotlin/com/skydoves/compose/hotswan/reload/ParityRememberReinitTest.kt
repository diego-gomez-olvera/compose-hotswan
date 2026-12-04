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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The stream-diff arm of `remember-body`, and the boundary between it and the slot check.
 *
 * [RememberFactoryReinit] has two independent arms, and this file measures the first one:
 *
 *  - the stream diff ("this initialiser moved relative to the stream it replaces"), which needs a
 *    predecessor and therefore says nothing on the first install for a key, whose predecessor is compiled
 *    Kotlin/Native machine code;
 *  - the declared-constant slot check ("this stream says the slot must hold X"), which needs no
 *    predecessor at all and is what `RememberDeclaredConstSlotCheckTest` measures.
 *
 * Together they make the `ios / remember-body` parity cell read `applied`. This file covers the half the
 * slot check cannot do: a factory that computes its value ([theArmIsDroppedWhenTheCompositionApplies]
 * uses one on purpose) is invisible to the slot check and is carried only by the diff, i.e. only from the
 * second install onward.
 *
 * A harness that omits a product phase reports a working product as broken. Neither arm is omitted here:
 * both happen inside `HotSwanBlocks.installOrReject`, one line above `commitBlock`, and
 * `HotSwanBlocks.install` is both what this leg calls and what the shipped device path calls
 * (`OpStreamReloadHandler.handle` invokes the injected `OpStreamInstaller`, which is `HotSwanBlocks.install`).
 *
 * ### Scope
 *
 * The JVM `StackInterpreter` bounds its equivalent to "the interpreted-body half; native slots
 * (`rememberScrollState`/`animateContentSize`) are out of scope". The iOS bound is different and narrower,
 * and comes from [RememberFactoryReinit]'s own refusal rules: the diff compares two streams only when their
 * `ops` arrays are byte-identical (any instruction movement arms nothing and the edit belongs to the
 * structural path), and it treats a const of a type without value equality as unchanged. So it covers
 * exactly "same body shape, a literal inside a `remember` factory moved", which is this shape, and nothing
 * else. Re-initialising a factory nobody edited would discard state the user never touched, which is worse
 * than the stale value.
 */
class ParityRememberReinitTest {

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        HotSwanExitRegistry.register(PARITY_TEXT_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(PARITY_TEXT_ID, args, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
    }

    /**
     * The diff arm's own contract: silent on install 1, correct on install 2.
     *
     * Install 1 here restates the body the running image was built from, so the slot check has nothing to
     * repair either (the literal it declares is the literal the slot holds), which makes this a clean
     * reading of the diff and not of the two arms together. `RememberDeclaredConstSlotCheckTest
     * .theFirstInstallRepairsARememberWhoseDeclaredConstantTheSlotDoesNotHold` is the other side: a first
     * install whose literal did move.
     */
    @Test
    fun theSecondInstallReInitialisesFromTheStreamDiff() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump(), "the compiled baseline's remember { \"before\" }")

        // ── install 1: the very body the compiled baseline already has ───────────────────────────────
        // The first push of a session commonly restates bodies the running image was built from. The diff
        // arms nothing (there is no predecessor to diff against), and the declared-constant slot check arms
        // but finds the slot already holding "before", so op 34 re-enters the occupied slot, which is the
        // correct outcome for an edit that did not move this literal.
        assertTrue(
            HotSwanBlocks.install(REMEMBER_KEY, ParityLeg.rememberBodyStream("before"), valueParamCount = 0),
            "the first stream must install",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(BEFORE, treeDump(), "install #1 changes nothing here — it carries the same factory")

        // ── install 2: identical `ops`, one const moved ──────────────────────────────────────────────
        // Now there is a predecessor to diff. `RememberFactoryReinit.armReinit` marks the nested factory
        // const, `OP_PUSH_PLAIN_LAMBDA0` records the lambda it built from it, and the `OP_REMEMBER_VALUE_SLOT`
        // two instructions later reads `Composer.Empty` for that one site and re-runs the initialiser.
        assertTrue(
            HotSwanBlocks.install(REMEMBER_KEY, ParityLeg.rememberBodyStream("after"), valueParamCount = 0),
            "the second stream must install",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(
            AFTER,
            treeDump(),
            "the SECOND install must re-initialise the edited remember factory from the stream diff — " +
                "the arm that carries a factory the declared-constant slot check cannot read",
        )
    }

    /**
     * The arm must not outlive the composition that consumed it, measured by the factory's run count, not
     * the value it produced.
     *
     * A constant factory re-run forever produces the same string, so asserting the value would pass even
     * if the arm never disarmed. The factory here calls a registered function that counts, so "did the
     * initialiser re-run" is directly observable. A surviving arm is strictly worse than the stale value
     * the arm exists to remove: `Composer.Empty` would come back on every recomposition, the initialiser
     * would re-run every frame, and the remembered state could then never change again.
     */
    @Test
    fun theArmIsDroppedWhenTheCompositionApplies() = runTreeComposition {
        var factoryRuns = 0
        HotSwanFunctionRegistry.register(COUNTER_FN_ID) { "run#" + (++factoryRuns) }
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump(), "the compiled baseline")
        assertEquals(0, factoryRuns, "nothing interpreted has run yet")

        // Install 1 establishes a predecessor to diff against; the slot is already occupied by the compiled
        // `remember`, so the counting factory must not run.
        assertTrue(HotSwanBlocks.install(REMEMBER_KEY, countingStream("a"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(0, factoryRuns, "an unarmed install must re-enter the occupied slot, not re-initialise")
        assertEquals(BEFORE, treeDump(), "…so the screen still shows what the compiled factory produced")

        // Install 2 moves the factory's const, so it is armed and the initialiser re-runs exactly once.
        assertTrue(HotSwanBlocks.install(REMEMBER_KEY, countingStream("b"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(1, factoryRuns, "the armed install must re-run the edited initialiser once")
        assertEquals("Text(label=\"run#1\")", treeDump())

        // ...and the arm is gone: four more recompositions must not touch the factory again.
        repeat(4) {
            Snapshot.withMutableSnapshot { nudge.value++ }
            advance()
        }
        assertEquals(
            1,
            factoryRuns,
            "the arm is one composition pass — a surviving arm would re-run the initialiser every frame " +
                "and the remembered state could never change again",
        )
        assertEquals("Text(label=\"run#1\")", treeDump(), "the remembered value is stable after the arm")

        // A third install that moves nothing arms nothing, so the slot is left alone.
        assertTrue(HotSwanBlocks.install(REMEMBER_KEY, countingStream("b"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals(1, factoryRuns, "an unmoved factory must not be re-initialised")
    }

    /**
     * The `remember-body` stream with its factory replaced by a call to the counting function, plus a
     * [tag] const that is what the re-init diff sees move. The tag rides the factory sub-stream's const pool
     * (unreferenced by its ops) so the ops stay byte-identical across installs, [RememberFactoryReinit]'s
     * precondition for comparing consts at all.
     */
    private fun countingStream(tag: String): OpStream = OpStream(
        intArrayOf(
            OP_PUSH_PLAIN_LAMBDA0, 0, 0,
            OP_REMEMBER_VALUE_SLOT, 0,
            OP_LOAD_CONST, 1,
            OP_LOAD_CONST, 2,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
        ),
        arrayOf(
            OpStream(intArrayOf(OP_INVOKE_REGISTERED, COUNTER_FN_ID, 0, OP_RETURN_VALUE), arrayOf(tag)),
            "Text",
            "label",
        ),
    )

    private companion object {
        const val BEFORE = "Text(label=\"before\")"
        const val AFTER = "Text(label=\"after\")"
        val REMEMBER_KEY = PARITY_REMEMBER_BODY_KEY
        val COUNTER_FN_ID = hotswanFunKey("com.skydoves.compose.hotswan.reload.parityCountingFactory")
    }
}
