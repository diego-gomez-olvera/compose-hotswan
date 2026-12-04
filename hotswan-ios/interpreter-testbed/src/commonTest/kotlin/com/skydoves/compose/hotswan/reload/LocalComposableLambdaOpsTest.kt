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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Top level on purpose: a lambda that reads a member of the test class captures the instance, and the capture-free
// subject must capture nothing.
private val LambdaEpoch = compositionLocalOf { 0 }
private val LambdaName = compositionLocalOf { "" }
private const val EPOCH_LOCAL_ID = 0x1301
private const val NAME_LOCAL_ID = 0x1302
// The restart-group key is any Int, so it may equal an opcode. It is one here on purpose: the executor steps over an
// opcode it does not know, so a handler that stepped one short would land on a key like 0x5A32 and realign unseen.
private const val LAMBDA_KEY = OP_POP

/**
 * [OP_MAKE_COMPOSABLE_LAMBDA] against the local `@Composable` lambda it stands in for, declared and then invoked through
 * [OP_INVOKE_CONTENT_VALUE]: one that captures, one that captures nothing, one invoked twice, and one captured by a
 * scoped content lambda and invoked inside it (`Row { itemContent() }`). Each walks one schedule through the compiled
 * composable and through the interpreted stream installed over [GreetingV3]; the rows ([LoopRow]: the text and the
 * text its `remember` slot was born with) must match at every step, so the state inside the lambda has to survive each
 * recomposition as it does compiled. [LocalComposableLambdaSlotCensusTest] holds the slot shape.
 */
class LocalComposableLambdaOpsTest {

    @BeforeTest
    fun setUp() {
        HotSwanExitRegistry.clear()
        HotSwanCompositionLocalRegistry.clear()
        HotSwanBlocks.clear()
        LoopRowRecorder.reset()
        ScopedFrameRecorder.reset()
        HotSwanCompositionLocalRegistry.register(EPOCH_LOCAL_ID, LambdaEpoch)
        HotSwanCompositionLocalRegistry.register(NAME_LOCAL_ID, LambdaName)
        HotSwanExitRegistrar.registerAll() // the scoped-content invoker for ScopedFrame (op-39)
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
        ScopedFrameRecorder.reset()
        Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
    }

    /** The two inputs read into locals 0 and 1, as the compiled subjects receive them as parameters. */
    private val readInputs = intArrayOf(
        OP_CONSUME_COMPOSITION_LOCAL, NAME_LOCAL_ID, OP_STORE_LOCAL, 0,
        OP_CONSUME_COMPOSITION_LOCAL, EPOCH_LOCAL_ID, OP_STORE_LOCAL, 1,
    )

    /** `LoopRow(name, epoch)` over captures 0 and 1, which follow GreetingV3's one param (the sink). */
    private val capturedRow = OpStream(
        intArrayOf(OP_LOAD_PARAM, 1, OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2),
        emptyArray(),
    )

    /** `val row = @Composable { LoopRow(name, epoch) }` into local 2. */
    private val declareCapturing = intArrayOf(
        OP_LOAD_LOCAL, 0, OP_LOAD_LOCAL, 1, OP_MAKE_COMPOSABLE_LAMBDA, 0, 2, 1, LAMBDA_KEY, OP_STORE_LOCAL, 2,
    )

    private fun capturingStream() = OpStream(
        readInputs + declareCapturing + intArrayOf(OP_LOAD_LOCAL, 2, OP_INVOKE_CONTENT_VALUE, 0),
        arrayOf(capturedRow),
    )

    private fun twiceStream() = OpStream(
        readInputs + declareCapturing +
            intArrayOf(OP_LOAD_LOCAL, 2, OP_INVOKE_CONTENT_VALUE, 0, OP_LOAD_LOCAL, 2, OP_INVOKE_CONTENT_VALUE, 0),
        arrayOf(capturedRow),
    )

    /** The lambda reads the composition locals itself, so it captures nothing and is not cached. */
    private fun freeStream() = OpStream(
        intArrayOf(
            OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 0, LAMBDA_KEY, OP_STORE_LOCAL, 0,
            OP_LOAD_LOCAL, 0, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        arrayOf(
            OpStream(
                intArrayOf(
                    OP_CONSUME_COMPOSITION_LOCAL, NAME_LOCAL_ID, OP_CONSUME_COMPOSITION_LOCAL, EPOCH_LOCAL_ID,
                    OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
                ),
                emptyArray(),
            ),
        ),
    )

    /** `ScopedFrame { row() }`: the scoped content captures local 2; its params are `[scope, sink, row]`. */
    private fun capturedByContentStream() = OpStream(
        readInputs + declareCapturing +
            intArrayOf(OP_LOAD_LOCAL, 2, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, SCOPED_FRAME_ID, 1, 1),
        arrayOf(
            capturedRow,
            OpStream(intArrayOf(OP_LOAD_PARAM, 2, OP_INVOKE_CONTENT_VALUE, 0), emptyArray()),
        ),
    )

    @Test
    fun aCapturingLambdaRendersAndKeepsItsStateLikeTheCompiledOne() =
        assertSameWalk(capturingStream()) { name, epoch -> CompiledCapturingLambda(name, epoch) }

    @Test
    fun aCaptureFreeLambdaRendersLikeTheCompiledSingleton() =
        assertSameWalk(freeStream()) { _, _ -> CompiledFreeLambda() }

    @Test
    fun eachInvocationKeepsItsOwnState() =
        assertSameWalk(twiceStream()) { name, epoch -> CompiledLambdaTwice(name, epoch) }

    @Test
    fun aLambdaCapturedByContentIsInvokedInsideIt() =
        assertSameWalk(capturedByContentStream()) { name, epoch -> CompiledLambdaInContent(name, epoch) }

    @Test
    fun theValidatorHoldsTheCapturesTheCacheAndTheBody() {
        val body = OpStream(intArrayOf(), emptyArray())
        fun make(vararg ops: Int, nested: Any? = body, params: Int = Int.MAX_VALUE, plain: Boolean = false) =
            validateOpStream(OpStream(ops, arrayOf(nested)), valueParamCount = params, plainMode = plain)

        assertTrue(make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, LAMBDA_KEY, OP_POP), "a cached lambda, then its value dropped")
        assertTrue(make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 0, LAMBDA_KEY, OP_POP), "an uncached one")
        // Each refused stream balances otherwise, so only the rule under test can refuse it.
        assertFalse(make(OP_PUSH_NULL, OP_MAKE_COMPOSABLE_LAMBDA, 0, 2, 1, LAMBDA_KEY), "two captures, one pushed")
        assertFalse(make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 2, LAMBDA_KEY, OP_POP), "`cached` is 0 or 1")
        assertFalse(
            make(OP_PUSH_NULL, OP_MAKE_COMPOSABLE_LAMBDA, 0, 1, 0, LAMBDA_KEY, OP_POP),
            "a lambda with captures is never the uncached, capture-free one",
        )
        assertFalse(make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, LAMBDA_KEY, OP_POP, nested = "x"), "the body is a stream")
        assertFalse(
            make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, LAMBDA_KEY, OP_POP, nested = OpStream(intArrayOf(OP_POP), emptyArray())),
            "the body validates on its own",
        )
        // The body's params are the frame's and then the captures: one param and one capture reach index 1, not 2.
        val readsTwo = OpStream(intArrayOf(OP_LOAD_PARAM, 2, OP_POP), emptyArray())
        val readsOne = OpStream(intArrayOf(OP_LOAD_PARAM, 1, OP_POP), emptyArray())
        assertTrue(make(OP_PUSH_NULL, OP_MAKE_COMPOSABLE_LAMBDA, 0, 1, 1, LAMBDA_KEY, OP_POP, nested = readsOne, params = 1))
        assertFalse(
            make(OP_PUSH_NULL, OP_MAKE_COMPOSABLE_LAMBDA, 0, 1, 1, LAMBDA_KEY, OP_POP, nested = readsTwo, params = 1),
            "a load past `params + caps`",
        )
        assertTrue(
            make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, LAMBDA_KEY, OP_POP, nested = OpStream(intArrayOf(OP_RETURN), emptyArray())),
            "the body is a Unit frame, so it may end in an early return",
        )
        assertFalse(make(OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, LAMBDA_KEY, OP_POP, plain = true), "it needs a composer")
    }

    // ── Harness ─────────────────────────────────────────────────────────────────────────────────────────────

    private fun drainRows(): List<String> =
        LoopRowRecorder.rows.map { it.substringBefore('#') }.also { LoopRowRecorder.reset() }

    private fun assertSameWalk(stream: OpStream, compiled: @Composable (String, Int) -> Unit) {
        var expected: List<List<String>> = emptyList()
        runComposition { expected = walk(null) { compiled(LambdaName.current, LambdaEpoch.current) } }
        LoopRowRecorder.reset()
        var actual: List<List<String>> = emptyList()
        runComposition {
            val sink = Sink()
            actual = walk(stream) { GreetingV3(sink) }
        }
        assertTrue(expected.flatten().isNotEmpty(), "the compiled control rendered nothing, so the walk proves nothing")
        assertEquals(expected, actual, "the interpreted lambda must render and keep slots exactly as the compiled one")
    }

    private suspend fun CompositionScope.walk(stream: OpStream?, content: @Composable () -> Unit): List<List<String>> {
        val step = mutableStateOf(0)
        setContent {
            CompositionLocalProvider(LambdaEpoch provides step.value, LambdaName provides WALK_NAMES[step.value]) {
                content()
            }
        }
        advance()
        if (stream != null) {
            drainRows()
            assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "the stream must install")
            advance()
        }
        val out = ArrayList<List<String>>()
        out += drainRows()
        for (next in 1 until WALK_NAMES.size) {
            Snapshot.withMutableSnapshot { step.value = next }
            advance()
            out += drainRows()
        }
        return out
    }
}

private val WALK_NAMES = listOf("n0", "n1", "n1", "n3", "n4")

@Composable
private fun CompiledCapturingLambda(name: String, epoch: Int) {
    val row = @Composable { LoopRow(name, epoch) }
    row()
}

@Composable
private fun CompiledFreeLambda() {
    val row = @Composable { LoopRow(LambdaName.current, LambdaEpoch.current) }
    row()
}

@Composable
private fun CompiledLambdaTwice(name: String, epoch: Int) {
    val row = @Composable { LoopRow(name, epoch) }
    row()
    row()
}

@Composable
private fun CompiledLambdaInContent(name: String, epoch: Int) {
    val row = @Composable { LoopRow(name, epoch) }
    ScopedFrame { row() }
}
