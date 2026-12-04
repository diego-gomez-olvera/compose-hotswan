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

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first install for a key, and the half of it that needs no predecessor.
 *
 * [RememberFactoryReinit] derives which `remember {}` initialiser the user moved by diffing the incoming
 * op-stream against the one already installed for that key. On the first install of a session there is no
 * such stream (the app is running compiled Kotlin/Native machine code), so that diff is silent, and without
 * another signal the delta would install 1/1, report success, and leave the screen on the old value.
 *
 * The diff answers "did the initialiser move?"; the runtime actually needs "is this slot holding the wrong
 * thing?". For one whole class of sites that question needs no history, because the pushed stream states
 * the answer: `remember { <literal> }` lowers to a two-op factory sub-stream
 * (`[OP_LOAD_CONST k, OP_RETURN_VALUE]`) whose product is a compile-time constant. The correct content of
 * that slot is knowable from this stream alone, and the runtime can compare it with what the live slot
 * holds. That is `RememberFactoryReinit.armChecked` + [ReinitCtx.slotIsStale], and this file measures it.
 *
 * ### Why this cannot destroy state
 *
 * The value written on a mismatch is the literal the pushed source declares for that slot, exactly what a
 * from-scratch boot of the edited body would have put there. It is a repair to a statically known answer,
 * not a guess, so it can be armed on every install rather than only the first (an install for an off-screen
 * composable still faces a compiled slot whenever it finally runs), and an unedited site is untouched: its
 * slot already holds the literal, so the comparison is a no-op.
 * [aFirstInstallWhoseDeclaredConstantTheSlotAlreadyHoldsChangesNothing] and
 * [aSlotWhoseValueHasNoValueEqualityIsNeverJudgedStale] are the two guard rails.
 *
 * ### The residual
 *
 * [aFactoryThatIsNotASingleConstantIsStillStaleOnAFirstInstall] is the boundary: a first install whose
 * factory computes something (`remember { compute() }`) still has nothing to compare against and lands
 * stale until the second push. So does `remember { mutableStateOf(<const>) }` (op 17), which is excluded on
 * purpose and pinned by [theArmingNeverMarksAMutableStateOfSeed]: that slot holds a `MutableState` the user
 * mutates, so "the slot disagrees with the seed" is the normal state of a working screen and re-seeding on
 * it would throw live state away.
 */
class RememberDeclaredConstSlotCheckTest {

    private var slotCheckWasEnabled: Boolean = true

    @BeforeTest
    fun setUp() {
        slotCheckWasEnabled = RememberFactoryReinit.slotCheckEnabled
        resetRuntime()
        registerExits()
    }

    @AfterTest
    fun tearDown() {
        RememberFactoryReinit.slotCheckEnabled = slotCheckWasEnabled
        resetRuntime()
    }

    // ── the parity cell ─────────────────────────────────────────────────────────────────────────────

    /**
     * The `ios / remember-body` parity cell, as a unit.
     *
     * One install, into a composition running the compiled `remember { "before" }`: the cycle the parity leg
     * runs. Nothing about the runtime's memory is arranged: `installedStreams` is empty because this really
     * is the first install for this key, which is what a fresh launch gives every key.
     */
    @Test
    fun theFirstInstallRepairsARememberWhoseDeclaredConstantTheSlotDoesNotHold() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump(), "the compiled baseline seeded the slot with its own literal")

        assertTrue(
            HotSwanBlocks.install(
                PARITY_REMEMBER_BODY_KEY,
                ParityLeg.rememberBodyStream("after"),
                valueParamCount = 0,
            ),
            "the stream must install",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            AFTER,
            treeDump(),
            "the FIRST install must repair a `remember { <literal> }` whose slot disagrees with the " +
                "literal the pushed stream declares — no predecessor is needed to know what that slot " +
                "must hold, because the stream says so",
        )
    }

    /**
     * The same edit with the check switched off lands stale. This is both the kill switch's contract and
     * the discriminating control for the test above: without it, a reader cannot tell a repaired slot from a
     * slot that was never wrong.
     */
    @Test
    fun theKillSwitchRestoresThePreCheckBehaviourExactly() = runTreeComposition {
        RememberFactoryReinit.slotCheckEnabled = false
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump())

        assertTrue(
            HotSwanBlocks.install(
                PARITY_REMEMBER_BODY_KEY,
                ParityLeg.rememberBodyStream("after"),
                valueParamCount = 0,
            ),
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            BEFORE,
            treeDump(),
            "`$HOTSWAN_REMEMBER_SLOT_CHECK_ENV=0` must restore the pre-check behaviour byte for byte: the " +
                "install still succeeds, and the edited initialiser is still not on screen",
        )
    }

    // ── the guard rails ─────────────────────────────────────────────────────────────────────────────

    /**
     * A check, not a blanket re-init. The pushed factory declares the literal the slot already holds, so
     * nothing may be re-run and nothing may be rewritten, and the arm must be dropped, which is asserted
     * directly on the stream rather than inferred from a value a constant factory would have reproduced
     * anyway.
     */
    @Test
    fun aFirstInstallWhoseDeclaredConstantTheSlotAlreadyHoldsChangesNothing() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump())

        val stream = ParityLeg.rememberBodyStream("before")
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, stream, valueParamCount = 0))
        assertNotNull(
            stream.reinitCheckedConsts,
            "the install must have ARMED the check — an unarmed stream would make the assertion below " +
                "vacuous, since a slot nobody looked at also keeps its value",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(BEFORE, treeDump(), "the slot already holds what the stream declares — leave it alone")
    }

    /**
     * The arm ends with the composition pass that consumed it, like the diff arm. Asserted on the stream's
     * own field because a declared-constant factory re-run produces the same literal, so a surviving arm
     * would be invisible in the tree.
     */
    @Test
    fun theCheckedArmDoesNotOutliveItsCompositionPass() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()

        val stream = ParityLeg.rememberBodyStream("after")
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, stream, valueParamCount = 0))
        assertNotNull(stream.reinitCheckedConsts, "armed at install")
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(AFTER, treeDump(), "the repair happened (the precondition this test builds on)")
        assertNull(
            stream.reinitCheckedConsts,
            "the arm is one composition pass: `RememberFactoryReinit.disarmReinit` must drop the CHECKED " +
                "arm as well as the diff arm, or every later recomposition would keep re-deciding a slot " +
                "the user may since have replaced through some other path",
        )
    }

    /**
     * A slot whose value compares by identity is never judged stale. `baselineGreetingV3` puts a
     * `MutableState<Int>` in the body's first slot; a declared-constant factory pushed over it must leave
     * that state where it is. Without this guard the check would re-run a factory nobody edited on every
     * push, the destructive failure [RememberFactoryReinit] resolves every judgement call away from.
     */
    @Test
    fun aSlotWhoseValueHasNoValueEqualityIsNeverJudgedStale() = runComposition {
        var rendered: Any? = null
        HotSwanExitRegistry.register(LABEL_EXIT_ID) { args, _, _ -> rendered = args[0] }
        val sink = Sink()
        setContent { GreetingV3(sink) }
        advance()
        val compiledState = sink.counter
        assertNotNull(compiledState, "the compiled baseline seeded slot 0 with a MutableState")

        val stream = declaredConstOverCompiledSlot("after")
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
        assertNotNull(stream.reinitCheckedConsts, "the check WAS armed — without this the test is vacuous")
        Snapshot.withMutableSnapshot { interpreterGeneration.value++ }
        advance()

        assertTrue(
            rendered is MutableState<*>,
            "the slot still holds the COMPILED `MutableState`: a value without value equality can never " +
                "be compared against a literal, so the check must decline rather than guess. It read: " +
                "$rendered",
        )
        assertEquals(
            compiledState,
            rendered,
            "…and it is the SAME state object, so nothing the user had written into it was discarded",
        )
    }

    // ── the residual ────────────────────────────────────────────────────────────────────────────────

    /**
     * The boundary. A factory that computes rather than declares has no statically known product, so a
     * first install still cannot tell whether it moved, and still lands stale. Pinned here so the matrix's
     * `applied` cell can never be read as "iOS carries every `remember{}` edit on the first push".
     */
    @Test
    fun aFactoryThatIsNotASingleConstantIsStillStaleOnAFirstInstall() = runTreeComposition {
        var factoryRuns = 0
        HotSwanFunctionRegistry.register(COMPUTING_FN_ID) { args ->
            factoryRuns++
            args[0]
        }
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertEquals(BEFORE, treeDump())

        val stream = computingFactoryStream("after")
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, stream, valueParamCount = 0))
        assertNull(
            stream.reinitCheckedConsts,
            "a computing factory declares nothing, so nothing may be armed for it",
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(0, factoryRuns, "the occupied slot is re-entered, so the initialiser does not re-run")
        assertEquals(
            BEFORE,
            treeDump(),
            "THE KNOWN RESIDUAL: a first install whose `remember` factory COMPUTES its value still " +
                "lands stale. It corrects itself on the second push (ParityRememberReinitTest), and " +
                "closing it on the first needs per-site digests from the build plus a per-site wire " +
                "channel — see RememberFactoryReinit's KDoc",
        )
    }

    /**
     * `remember { mutableStateOf(<const>) }` (op 17) is excluded by construction: its seed is a bare const
     * in the pool, not a factory sub-stream, so [RememberFactoryReinit] can never mark it. Pinned as a unit
     * because the composition-level harm it prevents (re-seeding a state the user has been typing into) is
     * the worst thing this mechanism could do.
     */
    @Test
    fun theArmingNeverMarksAMutableStateOfSeed() {
        val stream = OpStream(intArrayOf(OP_REMEMBER_STATE_CONST, 0), arrayOf("after"))
        RememberFactoryReinit.armReinit(previous = null, next = stream)
        assertNull(
            stream.reinitCheckedConsts,
            "op-17's slot holds a MutableState the USER mutates, so `the slot disagrees with the seed` is " +
                "the normal state of a working screen — comparing them would discard live state",
        )
    }

    // ── what qualifies, exhaustively ────────────────────────────────────────────────────────────────

    /**
     * The admission rule as a table. Widening any row here widens what the runtime is willing to overwrite,
     * so each non-qualifying shape names the reason it stays out.
     */
    @Test
    fun onlyATwoOpConstantReturningFactoryQualifies() {
        val declared = RememberFactoryReinit.declaredConstOf(
            OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf("x")),
        )
        assertEquals("x", declared, "`remember { \"x\" }` — the shape the whole mechanism is for")
        assertEquals(
            7,
            RememberFactoryReinit.declaredConstOf(
                OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(7)),
            ),
            "an Int literal qualifies for the same reason a String does — value equality",
        )
        assertNull(
            RememberFactoryReinit.declaredConstOf(
                OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(null)),
            ),
            "`remember { null }` is a legal declared constant, which is why NOT_DECLARED is an identity " +
                "sentinel rather than null",
        )

        assertSame(
            RememberFactoryReinit.NOT_DECLARED,
            RememberFactoryReinit.declaredConstOf(
                OpStream(intArrayOf(OP_INVOKE_REGISTERED, COMPUTING_FN_ID, 0, OP_RETURN_VALUE), arrayOf("x")),
            ),
            "a factory that CALLS something may have side effects and may return a fresh object each run",
        )
        assertSame(
            RememberFactoryReinit.NOT_DECLARED,
            RememberFactoryReinit.declaredConstOf(
                OpStream(
                    intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_BUILD_LIST, 2, OP_RETURN_VALUE),
                    arrayOf("a", "b"),
                ),
            ),
            "a factory that BUILDS something returns a fresh instance whose `==` this rule cannot trust",
        )
        assertSame(
            RememberFactoryReinit.NOT_DECLARED,
            RememberFactoryReinit.declaredConstOf(
                OpStream(
                    intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE),
                    arrayOf(OpStream(intArrayOf(OP_RETURN_VALUE), arrayOf())),
                ),
            ),
            "a const that is itself a stream (a lambda) compares by identity — the same refusal the stream " +
                "diff makes for the same reason",
        )
        assertSame(
            RememberFactoryReinit.NOT_DECLARED,
            RememberFactoryReinit.declaredConstOf(
                OpStream(intArrayOf(OP_LOAD_CONST, 3, OP_RETURN_VALUE), arrayOf("x")),
            ),
            "an out-of-range const index is refused rather than trusted — the validator runs before this, " +
                "but this must not depend on it",
        )
    }

    // ── generality: the mechanism is not the corpus shape ───────────────────────────────────────────

    /**
     * The arm reaches a `remember` nested inside a content lambda, where most body edits land.
     *
     * A unit assertion rather than a composition: on this harness the compiled `ParityFrame { … }` content
     * group does not hand its slot to the interpreted content lambda, so the nested factory runs on the
     * first interpreted pass whatever the arm says, and a composition test there would pass with the whole
     * mechanism disabled. What the mechanism owes here is that `armChecked` descends, and that is asserted
     * where it is decidable.
     */
    @Test
    fun theArmDescendsIntoARememberNestedInsideAContentLambda() {
        val stream = nestedIntStream(2)
        RememberFactoryReinit.armReinit(previous = null, next = stream)
        assertNull(
            stream.reinitCheckedConsts,
            "the OUTER stream's only const is the content sub-stream, which is not a factory",
        )
        assertEquals(
            listOf(0),
            (stream.consts[0] as OpStream).reinitCheckedConsts?.toList(),
            "the content sub-stream's `remember { 2 }` factory must be marked — const indices are relative " +
                "to each stream's OWN pool, so the walk has to recurse rather than flatten",
        )
    }

    /**
     * Op 36, the keyed remember, whose keys did not move. The mechanism ORs into op 36's own key comparison
     * rather than replacing it, so a factory edit under a stable key is reachable, and it is reachable on a
     * first install for the same reason op 34's is.
     *
     * The predecessor is removed with the runtime's own `HotSwanBlocks.clear()`, whose KDoc states the
     * property this test needs: "a stream installed after this reset is a FIRST install and must diff
     * against nothing, exactly like a fresh launch". That is the only way to reach this branch from a
     * compiled baseline: compiled `remember(k) { … }` and op 36 disagree on slot shape (Compose stores the
     * key and the value in two slots, op 36 stores one `KeyedRememberHolder`), so a first install over a
     * compiled keyed remember takes op 36's `as? KeyedRememberHolder` null path and never reaches the
     * comparison.
     */
    @Test
    fun aKeyedRememberIsRepairedWhenTheRuntimeHasNoPredecessorForIt() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()

        // Seed the slot with an interpreted `KeyedRememberHolder`: the state a running session is in.
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, keyedStream("k", "X"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("Text(label=\"X\")", treeDump(), "the keyed site is seeded")

        // ...and now forget it, which is what a relaunch does to `installedStreams`.
        HotSwanBlocks.clear()
        registerExits()
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, keyedStream("k", "Y"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            "Text(label=\"Y\")",
            treeDump(),
            "the KEY did not move, so op-36's own comparison says `keep the slot`; the declared-constant " +
                "check is the second reason that ORs into the same branch, and it is the only one " +
                "available on a first install",
        )
    }

    /** The same keyed cycle with the check off: the discriminating control for the test above. */
    @Test
    fun aKeyedRememberWithTheCheckOffKeepsTheStaleValue() = runTreeComposition {
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            ParityRememberBodyBase()
        }
        advance()
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, keyedStream("k", "X"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        assertEquals("Text(label=\"X\")", treeDump())

        HotSwanBlocks.clear()
        registerExits()
        RememberFactoryReinit.slotCheckEnabled = false
        assertTrue(HotSwanBlocks.install(PARITY_REMEMBER_BODY_KEY, keyedStream("k", "Y"), valueParamCount = 0))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()

        assertEquals(
            "Text(label=\"X\")",
            treeDump(),
            "with the check off, a stable key is the only thing op-36 looks at — the stale value stands",
        )
    }

    // ── streams ─────────────────────────────────────────────────────────────────────────────────────

    /** `val label = remember { "…" }` where the factory calls a registered function: the residual shape. */
    private fun computingFactoryStream(value: String): OpStream = OpStream(
        intArrayOf(
            OP_PUSH_PLAIN_LAMBDA0, 0, 0,
            OP_REMEMBER_VALUE_SLOT, 0,
            OP_LOAD_CONST, 1,
            OP_LOAD_CONST, 2,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
        ),
        arrayOf(
            OpStream(
                intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_REGISTERED, COMPUTING_FN_ID, 1, OP_RETURN_VALUE),
                arrayOf(value),
            ),
            "Text",
            "label",
        ),
    )

    /** `val label = remember(key) { "…" }`: op-46 factory, op-36 slot, then `Text(label)`. */
    private fun keyedStream(key: String, value: String): OpStream = OpStream(
        intArrayOf(
            OP_PUSH_PLAIN_LAMBDA0, 0, 0,
            OP_LOAD_CONST, 1,
            OP_REMEMBER_KEYED_VALUE_SLOT, 1, 0,
            OP_LOAD_CONST, 2,
            OP_LOAD_CONST, 3,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, PARITY_TEXT_ID, 3,
        ),
        arrayOf(
            OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(value)),
            key,
            "Text",
            "label",
        ),
    )

    /** `ParityFrame { val n = remember { <v> }; ParityCount("Slot", "v", n) }`. */
    private fun nestedIntStream(value: Int): OpStream = OpStream(
        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, PARITY_FRAME_ID, 0),
        arrayOf(
            OpStream(
                intArrayOf(
                    OP_PUSH_PLAIN_LAMBDA0, 0, 0,
                    OP_REMEMBER_VALUE_SLOT, 0,
                    OP_LOAD_CONST, 1,
                    OP_LOAD_CONST, 2,
                    OP_LOAD_LOCAL, 0,
                    OP_INVOKE_COMPOSABLE_STACK, PARITY_COUNT_ID, 3,
                ),
                arrayOf(
                    OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(value)),
                    "Slot",
                    "v",
                ),
            ),
        ),
    )

    /**
     * A declared-constant `remember` landing on the compiled `GreetingV3` body's first slot, without an
     * enclosing replace group, so it meets the slot `baselineGreetingV3` already occupied.
     */
    private fun declaredConstOverCompiledSlot(value: String): OpStream = OpStream(
        intArrayOf(
            OP_PUSH_PLAIN_LAMBDA0, 0, 0,
            OP_REMEMBER_VALUE_SLOT, 0,
            OP_LOAD_LOCAL, 0,
            OP_INVOKE_COMPOSABLE_STACK, LABEL_EXIT_ID, 1,
        ),
        arrayOf(OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_RETURN_VALUE), arrayOf(value))),
    )

    // ── harness ─────────────────────────────────────────────────────────────────────────────────────

    private fun resetRuntime() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        HotSwanFunctionRegistry.clear()
        IosReloadRejectionRecorder.resetForTest()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    private fun registerExits() {
        for (id in listOf(PARITY_LEAF_ID, PARITY_TEXT_ID, PARITY_COUNT_ID)) {
            HotSwanExitRegistry.register(id) { args, c, changed ->
                HotSwanComposableThunks.invokeComposable(id, args, c, changed)
            }
        }
        for (id in listOf(PARITY_BOX_ID, PARITY_FRAME_ID)) {
            HotSwanExitRegistry.registerContent(id) { args, content, c, changed ->
                HotSwanComposableThunks.invokeComposableWithContent(id, args, content, c, changed)
            }
        }
    }

    private companion object {
        const val BEFORE = "Text(label=\"before\")"
        const val AFTER = "Text(label=\"after\")"
        val COMPUTING_FN_ID = hotswanFunKey("com.skydoves.compose.hotswan.reload.slotCheckComputingFactory")
        val LABEL_EXIT_ID = hotswanFunKey("com.skydoves.compose.hotswan.reload.slotCheckLabel")
    }
}
