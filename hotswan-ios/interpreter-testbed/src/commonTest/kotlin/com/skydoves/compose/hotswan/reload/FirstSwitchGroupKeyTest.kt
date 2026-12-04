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
@file:OptIn(InternalComposeApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** funKey for [FirstSwitchBranchSubject]. */
val FIRST_SWITCH_BRANCH_SUBJECT_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.FirstSwitchBranchSubject",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
    "kotlin.Boolean",
)

@Composable
fun FirstSwitchBranchSubject(sink: Sink, label: String, on: Boolean) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    if (on) { Label(label) } else { Badge(1, true) }
    sink.text = "Hello ${counter.value}"
}

/** funKey for [FirstSwitchContentSubject]. */
val FIRST_SWITCH_CONTENT_SUBJECT_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.FirstSwitchContentSubject",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

@Composable
fun FirstSwitchContentSubject(sink: Sink, label: String) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    Container { Label(label) }
    sink.text = "Hello ${counter.value}"
}

/** funKey for [FirstSwitchLocalLambdaSubject]. */
val FIRST_SWITCH_LOCAL_LAMBDA_SUBJECT_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.FirstSwitchLocalLambdaSubject",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

@Composable
fun FirstSwitchLocalLambdaSubject(sink: Sink, label: String) {
    val counter = remember { mutableStateOf(0) }
    sink.counter = counter
    // Captures `label`, so Compose caches it with `rememberComposableLambda` in this body's group.
    val row = @Composable {
        val shown = remember { mutableStateOf(label) }
        Label(shown.value)
    }
    row()
    sink.text = "Hello ${counter.value}"
}

/**
 * State under a group the interpreted body re-opens survives the first compiled-to-interpreted switch
 * exactly when the interpreted group carries the compiled group's key. [Label]'s remembered token is the witness:
 * the same instance after the switch means its group was re-entered, a new one means it was re-created.
 *
 * Each case is an A/B on one real composition: the compiled key is read off the live `CompositionData`, so the
 * kept arm uses exactly what the compiled body wrote and the reset arm differs from it in the key alone.
 *  - An `if` arm: the op-29 key is the only thing that differs.
 *  - A content handed to a non-inline callee: the compiled caller passes a `ComposableLambdaImpl` whose invoke opens
 *    a restart group keyed by the lambda; op-6's bare function opens none, so the callee re-creates the content.
 *    [OP_CONTENT_LAMBDA_KEY] builds the content as `composableLambdaInstance(key, …)` and re-enters that group.
 */
class FirstSwitchGroupKeyTest {

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        LabelRecorder.reset()
        BadgeRecorder.reset()
        ContainerRecorder.reset()
        HotSwanExitRegistry.register(LABEL_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LABEL_ID, args, c, changed)
        }
        HotSwanExitRegistry.register(BADGE_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(BADGE_ID, args, c, changed)
        }
        HotSwanExitRegistry.registerContent(CONTAINER_ID) { args, content, c, changed ->
            HotSwanComposableThunks.invokeComposableWithContent(CONTAINER_ID, args, content, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        LabelRecorder.reset()
        BadgeRecorder.reset()
        ContainerRecorder.reset()
    }

    private fun ordinalKey(ordinal: Int, thenArm: Boolean): Int =
        ("HotSwanIf|" + ordinal + if (thenArm) "|then" else "|else").hashCode()

    // `composableLambda(composer, key, …)` and the lambda's own invoke both open a group keyed [key]; the body's
    // groups hang under the one that has children.
    private fun findGroup(groups: Iterable<CompositionGroup>, key: Int): CompositionGroup? {
        for (g in groups) {
            if (g.key == key && g.compositionGroups.iterator().hasNext()) return g
            findGroup(g.compositionGroups, key)?.let { return it }
        }
        return null
    }

    private fun branchStream(thenKey: Int, elseKey: Int): OpStream = OpStream(
        intArrayOf(
            OP_REMEMBER_STATE, 0,
            OP_LOAD_PARAM, 2,
            OP_IF, thenKey, 1, elseKey, 2,
            OP_EMIT, 3,
        ),
        arrayOf(
            0,
            OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf()),
            OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_LOAD_CONST, 1, OP_INVOKE_COMPOSABLE_STACK, BADGE_ID, 2), arrayOf(1, true)),
            "World",
        ),
    )

    private fun contentStream(keyOps: IntArray): OpStream = OpStream(
        intArrayOf(OP_REMEMBER_STATE, 0, OP_MEMO_SLOTS, 1, -2) +
            keyOps +
            intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1, OP_EMIT, 2),
        arrayOf(
            0,
            OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1), arrayOf()),
            "World",
        ),
    )

    /**
     * Composes [subject] compiled, moves its root state to 4, reads the compiled key [compiledKeyOf] names under the
     * body's group, switches the body to the stream [streamFor] builds from that key, and answers whether [Label]'s
     * group was re-entered. Fails unless the interpreted body really ran over the compiled body's root state.
     */
    private fun firstSwitch(
        bodyKey: Int,
        valueParamCount: Int,
        subject: @Composable (Sink) -> Unit,
        compiledKeyOf: (CompositionGroup) -> Int,
        streamFor: (Int) -> OpStream,
    ): Boolean {
        var kept: Boolean? = null
        runComposition {
            val sink = Sink()
            val nudge = mutableStateOf(0)
            var data: CompositionData? = null
            setContent {
                data = currentComposer.compositionData
                nudge.value
                subject(sink)
            }
            advance()
            Snapshot.withMutableSnapshot { sink.counter!!.value = 4 }
            advance()
            assertEquals("Hello 4", sink.text)
            val before = assertNotNull(LabelRecorder.rememberToken)
            val compiledKey = compiledKeyOf(assertNotNull(findGroup(assertNotNull(data).compositionGroups, bodyKey)))

            assertTrue(HotSwanBlocks.install(bodyKey, streamFor(compiledKey), valueParamCount))
            Snapshot.withMutableSnapshot { nudge.value++ }
            advance()
            advance()
            assertEquals("World 4", sink.text, "the interpreted body ran over the compiled body's root state")
            kept = LabelRecorder.rememberToken === before
        }
        return assertNotNull(kept)
    }

    private fun branchSwitch(streamFor: (Int) -> OpStream): Boolean = firstSwitch(
        FIRST_SWITCH_BRANCH_SUBJECT_KEY,
        3,
        { FirstSwitchBranchSubject(it, "A", on = true) },
        { body -> body.compositionGroups.first().key as Int }, // the taken arm's replace group
        streamFor,
    )

    private fun contentSwitch(streamFor: (Int) -> OpStream): Boolean = firstSwitch(
        FIRST_SWITCH_CONTENT_SUBJECT_KEY,
        2,
        { FirstSwitchContentSubject(it, "A") },
        // Container's restart group, then the content lambda's own under it.
        { body -> body.compositionGroups.first().compositionGroups.first().key as Int },
        streamFor,
    )

    @Test
    fun anArmKeyedLikeTheCompiledOneKeepsItsState() {
        assertTrue(branchSwitch { compiled -> branchStream(compiled, ordinalKey(0, false)) })
    }

    @Test
    fun anArmKeyedOtherwiseIsReCreated() {
        assertFalse(branchSwitch { branchStream(ordinalKey(0, true), ordinalKey(0, false)) })
    }

    @Test
    fun aContentKeyedLikeTheCompiledLambdaKeepsItsState() {
        assertTrue(contentSwitch { compiled -> contentStream(intArrayOf(OP_CONTENT_LAMBDA_KEY, compiled, 1)) })
    }

    @Test
    fun aContentKeyedOtherwiseIsReCreated() {
        assertFalse(contentSwitch { compiled -> contentStream(intArrayOf(OP_CONTENT_LAMBDA_KEY, compiled + 1, 1)) })
    }

    @Test
    fun aBareContentIsReCreated() {
        assertFalse(contentSwitch { contentStream(IntArray(0)) })
    }

    private fun valid(ops: IntArray, consts: Array<Any?> = arrayOf(OpStream(IntArray(0), arrayOf()))): Boolean =
        validateOpStream(OpStream(ops, consts), valueParamCount = 2)

    @Test
    fun theValidatorHoldsTheKeysToTheOpRightAfterThem() {
        assertTrue(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 1, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)))
        assertTrue(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 0, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, CONTAINER_ID, 0)))
        assertTrue(
            valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 0, CONTENT_LAMBDA_BARE, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)),
            "a bare marker",
        )
        assertFalse(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 2, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)), "tracked is -1, 0 or 1")
        assertFalse(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, -2, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)), "tracked is -1, 0 or 1")
        assertFalse(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7)), "a truncated key")
        assertFalse(valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 1)), "a key no op consumes")
        assertFalse(
            valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 1, OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)),
            "a key separated from its op",
        )
        assertFalse(
            valid(intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 1, OP_CONTENT_LAMBDA_KEY, 8, 1, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0)),
            "two keys for one lambda",
        )
    }

    /**
     * The revert keeps a content's state when the keys agree: the interpreted body leaves the compiled
     * `ComposableLambdaImpl` in its memo slot, so the compiled caller reuses it, under its own key, and re-enters the
     * content group the interpreted body kept. A placeholder written over it would take the revert through key 0.
     */
    @Test
    fun aRevertKeepsTheContentStateWhenTheKeysAgree() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        var data: CompositionData? = null
        setContent {
            data = currentComposer.compositionData
            nudge.value
            FirstSwitchContentSubject(sink, "A")
        }
        advance()
        val token = assertNotNull(LabelRecorder.rememberToken)
        val body = assertNotNull(findGroup(assertNotNull(data).compositionGroups, FIRST_SWITCH_CONTENT_SUBJECT_KEY))
        val compiledKey = body.compositionGroups.first().compositionGroups.first().key as Int
        assertTrue(
            HotSwanBlocks.install(FIRST_SWITCH_CONTENT_SUBJECT_KEY, contentStream(intArrayOf(OP_CONTENT_LAMBDA_KEY, compiledKey, 1)), 2),
        )
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        advance()
        assertEquals("World 0", sink.text, "the interpreted body ran")
        assertTrue(LabelRecorder.rememberToken === token, "kept across the switch")

        assertEquals(false, HotSwanBlocks.uninstall(FIRST_SWITCH_CONTENT_SUBJECT_KEY), "restored without a bash")
        advance()
        advance()
        assertEquals("Hello 0", sink.text, "the compiled body is back")
        assertTrue(LabelRecorder.rememberToken === token, "and kept across the revert")
    }

    /**
     * The revert never hands the compiled body an interpreted lambda. A compiled `rememberComposableLambda` reuses
     * the instance its slot holds, key included, so an interpreted instance left there would make the compiled
     * lambda open the interpreted group and read what an edited body wrote in it: here an `Int` where the compiled
     * `remember` keeps a `MutableState`, a `ClassCastException` in compiled code. The interpreted lambda's key differs
     * from the compiled one, as it does after an edit to its body's own slots.
     */
    @Test
    fun aRevertNeverReEntersTheInterpretedLambdaGroupWithTheCompiledBody() = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        setContent {
            nudge.value
            FirstSwitchLocalLambdaSubject(sink, "A")
        }
        advance()
        assertEquals("Hello 0", sink.text)
        assertEquals("A", LabelRecorder.lastText)
        val body = OpStream(
            intArrayOf(OP_MEMO_SLOTS, 1, MEMO_SLOT_UNBOXED_INT, OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, LABEL_ID, 1),
            arrayOf(),
        )
        val stream = OpStream(
            intArrayOf(
                OP_REMEMBER_STATE, 0,
                OP_LOAD_PARAM, 1,
                OP_MAKE_COMPOSABLE_LAMBDA, 1, 1, 1, 0x5A5A5A5A,
                OP_INVOKE_CONTENT_VALUE, 0,
                OP_EMIT, 2,
            ),
            arrayOf(0, body, "World"),
        )
        assertTrue(HotSwanBlocks.install(FIRST_SWITCH_LOCAL_LAMBDA_SUBJECT_KEY, stream, valueParamCount = 2))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        advance()
        assertEquals("World 0", sink.text, "the interpreted body ran")
        LabelRecorder.reset()

        assertEquals(false, HotSwanBlocks.uninstall(FIRST_SWITCH_LOCAL_LAMBDA_SUBJECT_KEY), "restored without a bash")
        advance()
        advance()
        assertEquals("Hello 0", sink.text, "the compiled body is back")
        assertEquals("A", LabelRecorder.lastText, "and its lambda ran in a group of its own key")
    }

    @Test
    fun aMultiContentTakesOneKeyPerLambdaItBuilds() {
        // Two slots built, one omitted: exactly two keys.
        val multi = intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, CONTAINER_ID, 3, 0, 0, 1, 0, 0, -1)
        val key = intArrayOf(OP_CONTENT_LAMBDA_KEY, 7, 1)
        assertTrue(valid(key + key + multi))
        assertTrue(valid(key + intArrayOf(OP_CONTENT_LAMBDA_KEY, 0, CONTENT_LAMBDA_BARE) + multi), "one keyed, one bare")
        assertTrue(valid(multi), "no key at all is the bare build")
        assertFalse(valid(key + multi), "one key short")
        assertFalse(valid(key + key + key + multi), "one key over: the omitted slot builds nothing")
    }
}
