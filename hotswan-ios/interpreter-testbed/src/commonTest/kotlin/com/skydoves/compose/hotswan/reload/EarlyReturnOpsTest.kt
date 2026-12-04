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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [OP_RETURN] against the compiled `return` it stands in for. Each scenario walks one flip schedule twice, through a
 * compiled composable and through the interpreted stream installed over [GreetingV3], and the rows ([LoopRow]:
 * `"<text>:<the text its remember slot was born with>"`) must be identical at every step: which rows ran, and which
 * kept their slot across an exit. A row after an exit takes the step's own name, so a slot the exit should have
 * released and did not reads `s2:s0` where the compiled one reads `s2:s2`. Exits from inside a branch, a loop and a
 * `key` block cross groups the interpreter opened, so those scenarios also prove the groups close.
 */
class EarlyReturnOpsTest {

    private val showLocalId = 0x1101
    private val epochLocalId = 0x1102
    private val nameLocalId = 0x1103
    private val maybeLocalId = 0x1104
    private val itemsLocalId = 0x1105
    private val stopLocalId = 0x1106
    private val localShow = compositionLocalOf { false }
    private val localEpoch = compositionLocalOf { 0 }
    private val localName = compositionLocalOf { "" }
    private val localMaybe = compositionLocalOf<String?> { null }
    private val localItems = compositionLocalOf { emptyList<String>() }
    private val localStop = compositionLocalOf { "" }

    private val thenKey = 0x21001
    private val elseKey = 0x21002
    private val loopKey = 0x21003
    private val movableKey = 0x21004

    @BeforeTest
    fun setUp() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        HotSwanCompositionLocalRegistry.register(showLocalId, localShow)
        HotSwanCompositionLocalRegistry.register(epochLocalId, localEpoch)
        HotSwanCompositionLocalRegistry.register(nameLocalId, localName)
        HotSwanCompositionLocalRegistry.register(maybeLocalId, localMaybe)
        HotSwanCompositionLocalRegistry.register(itemsLocalId, localItems)
        HotSwanCompositionLocalRegistry.register(stopLocalId, localStop)
        HotSwanExitRegistry.register(LOOP_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LOOP_ROW_ID, args, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    // ── The streams: the producer's encoding of each compiled control at the bottom of the file ──────────────

    private val exit = OpStream(intArrayOf(OP_RETURN), emptyArray())
    private val owedNull = OpStream(intArrayOf(OP_PUSH_NULL), emptyArray())

    /** `LoopRow("a", epoch); if (!show) return; LoopRow(name, epoch)`: op-22 with an exit arm, then op-44. */
    private fun guardStream() = OpStream(
        intArrayOf(
            OP_LOAD_CONST, 0, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
            OP_CONSUME_COMPOSITION_LOCAL, showLocalId, OP_NOT, OP_IF_VALUE, 1, 2, OP_POP,
            OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf("a", exit, owedNull),
    )

    /** `LoopRow("a", epoch); val t = maybe ?: return; LoopRow(t, epoch)`: op-26 whose fallback exits. */
    private fun elvisStream() = OpStream(
        intArrayOf(
            OP_LOAD_CONST, 0, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
            OP_CONSUME_COMPOSITION_LOCAL, maybeLocalId, OP_ELVIS, 1, OP_STORE_LOCAL, 0,
            OP_LOAD_LOCAL, 0, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf("a", exit),
    )

    /** `if (show) { LoopRow(name, epoch); return }; LoopRow("out", epoch)`: the exit leaves op-29's group. */
    private fun branchStream() = OpStream(
        intArrayOf(
            OP_CONSUME_COMPOSITION_LOCAL, showLocalId, OP_IF, thenKey, 0, elseKey, 1,
            OP_LOAD_CONST, 2, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf(
            OpStream(
                intArrayOf(
                    OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                    OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2, OP_RETURN,
                ),
                emptyArray(),
            ),
            OpStream(IntArray(0), emptyArray()),
            "out",
        ),
    )

    /** `items.forEach { if (it == stop) return; LoopRow(it, epoch) }; LoopRow(name, epoch)`: the exit leaves op-30. */
    private fun loopStream() = OpStream(
        intArrayOf(
            OP_CONSUME_COMPOSITION_LOCAL, itemsLocalId, OP_FOREACH, loopKey, 0, 0, -1,
            OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf(
            OpStream(
                intArrayOf(
                    OP_LOAD_LOCAL, 0, OP_CONSUME_COMPOSITION_LOCAL, stopLocalId, OP_CMP_EQ, OP_IF_VALUE, 0, 1, OP_POP,
                    OP_LOAD_LOCAL, 0, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                ),
                arrayOf(exit, owedNull),
            ),
        ),
    )

    /** `key(name) { LoopRow(name, epoch); if (!show) return }; LoopRow("after", epoch)`: the exit leaves op-31's group. */
    private fun movableStream() = OpStream(
        intArrayOf(
            OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_START_MOVABLE_GROUP, movableKey,
            OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
            OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
            OP_CONSUME_COMPOSITION_LOCAL, showLocalId, OP_NOT, OP_IF_VALUE, 0, 1, OP_POP,
            OP_END_MOVABLE_GROUP,
            OP_LOAD_CONST, 2, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf(exit, owedNull, "after"),
    )

    /**
     * `Container { LoopRow("in", epoch); if (!show) return@Container; LoopRow(name, epoch) }; LoopRow("after", epoch)`:
     * the exit ends the content lambda's own frame, and the body goes on after `Container`.
     */
    private fun contentStream() = OpStream(
        intArrayOf(
            OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 0,
            OP_LOAD_CONST, 1, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
        ),
        arrayOf(
            OpStream(
                intArrayOf(
                    OP_LOAD_CONST, 0, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                    OP_CONSUME_COMPOSITION_LOCAL, showLocalId, OP_NOT, OP_IF_VALUE, 1, 2, OP_POP,
                    OP_CONSUME_COMPOSITION_LOCAL, nameLocalId, OP_CONSUME_COMPOSITION_LOCAL, epochLocalId,
                    OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                ),
                arrayOf("in", exit, owedNull),
            ),
            "after",
        ),
    )

    // ── Compiled against interpreted ────────────────────────────────────────────────────────────────────────

    @Test
    fun aTopLevelGuardMatchesTheCompiledReturn() =
        assertSameWalk(guardStream()) { s, epoch -> CompiledGuard(s.show, s.name, epoch) }

    @Test
    fun anElvisReturnMatchesTheCompiledReturn() =
        assertSameWalk(elvisStream()) { s, epoch -> CompiledElvis(s.maybe, epoch) }

    @Test
    fun anExitFromAConditionalBranchClosesItsGroup() =
        assertSameWalk(branchStream()) { s, epoch -> CompiledBranchExit(s.show, s.name, epoch) }

    @Test
    fun anExitFromALoopBodyClosesTheLoopGroup() =
        assertSameWalk(loopStream()) { s, epoch -> CompiledLoopExit(ITEMS, s.stop, s.name, epoch) }

    @Test
    fun anExitFromAContentLambdaEndsOnlyThatLambda() =
        assertSameWalk(contentStream()) { s, epoch -> CompiledContentExit(s.show, s.name, epoch) }

    @Test
    fun anExitFromAKeyBlockClosesTheMovableGroup() =
        assertSameWalk(movableStream()) { s, epoch -> CompiledKeyExit(s.show, s.name, epoch) }

    // ── A data lambda ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aDataLambdaStopsAtItsReturnAndReturnsNothing() = runComposition {
        val invoked = ArrayList<String>()
        var captured: Any? = null
        HotSwanExitRegistry.register(BUTTON_EXIT_ID) { args, _, _ -> captured = args[0] }
        setContent { GreetingV3(Sink()) }
        advance()
        val onA: () -> Unit = { invoked.add("A") }
        // `{ flag -> if (!flag) return@l; onA() }`: params' = [flag, onA].
        val body = OpStream(
            intArrayOf(OP_LOAD_PARAM, 0, OP_NOT, OP_IF_VALUE, 0, 1, OP_POP, OP_LOAD_PARAM, 1, OP_INVOKE_FUNCTION_VALUE, 0, OP_POP),
            arrayOf(exit, owedNull),
        )
        val stream = OpStream(
            intArrayOf(OP_LOAD_CONST, 0, OP_PUSH_PLAIN_LAMBDA_N, 1, 1, 1, OP_INVOKE_COMPOSABLE_STACK, BUTTON_EXIT_ID, 1),
            arrayOf(onA, body),
        )
        assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "a lambda with an early return installs")
        advance()
        @Suppress("UNCHECKED_CAST")
        val onClick = captured as (Boolean) -> Any?
        val results = listOf(onClick(false), onClick(true), onClick(false))
        assertEquals(listOf("A"), invoked, "the call after the return runs only when the guard lets it")
        assertEquals(listOf<Any?>(null, null, null), results, "an exited lambda returns nothing, never the exit marker")
    }

    // ── The validator ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theValidatorTakesAnExitOnlyAsTheLastOpOfAUnitFrame() {
        assertTrue(validateOpStream(exit, allowExit = true), "a Unit body may exit")
        assertFalse(validateOpStream(exit), "a frame that did not say it is a Unit body may not")
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_RETURN, OP_PUSH_NULL, OP_POP), emptyArray()), allowExit = true),
            "nothing may follow an exit",
        )
        assertTrue(
            validateOpStream(guardStream(), valueParamCount = 1, allowExit = true),
            "an exit arm owes no value: the frame ends there",
        )
        assertTrue(
            validateOpStream(
                OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_START_MOVABLE_GROUP, movableKey, OP_RETURN), arrayOf("k")),
                allowExit = true,
            ),
            "an exit may leave a group open: the runtime closes it",
        )
        val valueBody = OpStream(intArrayOf(OP_PUSH_NULL, OP_ELVIS, 0, OP_RETURN_VALUE), arrayOf(exit))
        val unitBody = OpStream(intArrayOf(OP_PUSH_NULL, OP_ELVIS, 0, OP_POP), arrayOf(exit))
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA0, 0, 0, OP_POP), arrayOf(valueBody)), allowExit = true),
            "a factory owes its value, so it may not exit",
        )
        assertFalse(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_POP), arrayOf(valueBody)), allowExit = true),
            "a data lambda that returns a value may not exit",
        )
        assertTrue(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_POP), arrayOf(unitBody)), allowExit = true),
            "a Unit data lambda may",
        )
        assertTrue(
            validateOpStream(OpStream(intArrayOf(OP_PUSH_PLAIN_LAMBDA_N, 0, 0, 0, OP_POP), arrayOf(unitBody))),
            "and it is a frame of its own, whatever the frame around it allows",
        )
    }

    @Test
    fun anExitedUnitBodyAnswersNullLikeAnyUnitBody() = runComposition {
        var result: Any? = "unset"
        val block = interpretBlock(exit)
        setContent { result = block(Sink(), currentComposer, 0) }
        advance()
        assertEquals(null, result, "a Unit body answers null, exited or not: the exit marker never leaves the frame")
    }

    @Test
    fun theInstallRefusesAnExitInABodyThatOwesAValue() = runComposition {
        setContent { GreetingV3(Sink()) }
        advance()
        assertFalse(
            HotSwanBlocks.install(
                GREETINGV3_KEY,
                OpStream(intArrayOf(OP_PUSH_NULL, OP_ELVIS, 0, OP_RETURN_VALUE), arrayOf(exit)),
                valueParamCount = 1,
            ),
            "a stream ending in op-45 owes its value, so an exit inside it is refused at install",
        )
        assertTrue(
            HotSwanBlocks.install(GREETINGV3_KEY, OpStream(intArrayOf(OP_RETURN), emptyArray()), valueParamCount = 1),
            "a Unit stream may exit",
        )
    }

    // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

    private fun drainRows(): List<String> =
        LoopRowRecorder.rows.map { it.substringBefore('#') }.also { LoopRowRecorder.reset() }

    private fun assertSameWalk(stream: OpStream, compiled: @Composable (Step, Int) -> Unit) {
        var expected: List<List<String>> = emptyList()
        runComposition { expected = walk(null, compiled) }
        LoopRowRecorder.reset()
        var actual: List<List<String>> = emptyList()
        runComposition {
            val sink = Sink()
            actual = walk(stream) { _, _ -> GreetingV3(sink) }
        }
        assertTrue(expected.flatten().isNotEmpty(), "the compiled control rendered nothing, so the walk proves nothing")
        assertEquals(expected, actual, "the interpreted exit must render and keep slots exactly as the compiled return")
    }

    /**
     * Drive [STEPS] through [content], each step's values also provided as live `CompositionLocal`s for a stream to
     * read. With [stream], the reloadable [GreetingV3] baseline composes first and the stream is installed over it
     * before the first recorded step, so every recorded step is the interpreter's.
     */
    private suspend fun CompositionScope.walk(stream: OpStream?, content: @Composable (Step, Int) -> Unit): List<List<String>> {
        val step = mutableStateOf(0)
        setContent {
            val s = STEPS[step.value]
            CompositionLocalProvider(
                localShow provides s.show,
                localEpoch provides step.value,
                localName provides s.name,
                localMaybe provides s.maybe,
                localItems provides ITEMS,
                localStop provides s.stop,
            ) { content(s, step.value) }
        }
        advance()
        if (stream != null) {
            drainRows()
            assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "the exit stream must install")
            advance()
        }
        val out = ArrayList<List<String>>()
        out += drainRows()
        for (next in 1 until STEPS.size) {
            Snapshot.withMutableSnapshot { step.value = next }
            advance()
            out += drainRows()
        }
        return out
    }
}

/** One step of the schedule: the guard, the nullable, the loop's stop item, and the step's own name. */
private class Step(val show: Boolean, val maybe: String?, val stop: String, val name: String)

private val STEPS = listOf(
    Step(true, "x0", "z", "s0"),
    Step(false, null, "b", "s1"),
    Step(true, "x2", "z", "s2"),
    Step(true, null, "a", "s3"),
    Step(false, "x4", "c", "s4"),
    Step(true, "x5", "z", "s5"),
)

private val ITEMS = listOf("a", "b", "c")

private const val BUTTON_EXIT_ID = 0x5C02

// ── Compiled controls: the exact source shapes the streams above stand in for ─────────────────────────────────

@Composable
private fun CompiledGuard(show: Boolean, name: String, epoch: Int) {
    LoopRow("a", epoch)
    if (!show) return
    LoopRow(name, epoch)
}

@Composable
private fun CompiledElvis(maybe: String?, epoch: Int) {
    LoopRow("a", epoch)
    val t = maybe ?: return
    LoopRow(t, epoch)
}

@Composable
private fun CompiledBranchExit(show: Boolean, name: String, epoch: Int) {
    if (show) {
        LoopRow(name, epoch)
        return
    }
    LoopRow("out", epoch)
}

@Composable
private fun CompiledLoopExit(items: List<String>, stop: String, name: String, epoch: Int) {
    items.forEach {
        if (it == stop) return
        LoopRow(it, epoch)
    }
    LoopRow(name, epoch)
}

@Composable
private fun CompiledContentExit(show: Boolean, name: String, epoch: Int) {
    Container {
        LoopRow("in", epoch)
        if (!show) return@Container
        LoopRow(name, epoch)
    }
    LoopRow("after", epoch)
}

@Composable
private fun CompiledKeyExit(show: Boolean, name: String, epoch: Int) {
    key(name) {
        LoopRow(name, epoch)
        if (!show) return
    }
    LoopRow("after", epoch)
}
