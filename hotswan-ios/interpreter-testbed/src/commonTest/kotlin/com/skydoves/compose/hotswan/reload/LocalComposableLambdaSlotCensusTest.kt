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
import androidx.compose.runtime.remember
import androidx.compose.runtime.tooling.CompositionData
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun localLambdaKey(name: String): Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.$name",
    "com.skydoves.compose.hotswan.reload.Sink",
    "kotlin.String",
)

// ── The compiled subjects, and a signature-identical empty twin of each that an op-53 stream drives ─────────────

@Composable
fun LocalLambdaCapture(sink: Sink, label: String) {
    sink.text = "c"
    val content = @Composable { LoopRow(label, 0) }
    content()
}

@Composable
fun LocalLambdaCaptureReloaded(sink: Sink, label: String) {
}

@Composable
fun LocalLambdaFree(sink: Sink, label: String) {
    sink.text = "f"
    val content = @Composable { LoopRow("free", 0) }
    content()
}

@Composable
fun LocalLambdaFreeReloaded(sink: Sink, label: String) {
}

@Composable
fun LocalLambdaCaptureThenRemember(sink: Sink, label: String) {
    sink.text = "r"
    val content = @Composable { LoopRow(label, 0) }
    val tail = remember { "$label!" }
    LoopRow(tail, 0)
    content()
}

@Composable
fun LocalLambdaCaptureThenRememberReloaded(sink: Sink, label: String) {
}

@Composable
fun LocalLambdaCapturesLocal(sink: Sink, label: String) {
    sink.text = "l"
    val shown = "$label?"
    val content = @Composable { LoopRow(shown, 0) }
    content()
    content()
}

@Composable
fun LocalLambdaCapturesLocalReloaded(sink: Sink, label: String) {
}

/**
 * What a local `@Composable` lambda value costs, measured on the real lowering, and what [OP_MAKE_COMPOSABLE_LAMBDA]
 * reproduces of it. The declaration (`val c = @Composable { … }`) and its invocation (`c()`), capturing and
 * capture-free, in one live Kotlin/Native composition:
 *
 * | shape | the declaring group's own slots after the shell | each `c()` |
 * |---|---|---|
 * | captures a parameter or a local | one `ComposableLambdaImpl` (`rememberComposableLambda`) | a child restart group `[RecomposeScopeImpl, ComposableLambdaImpl]` |
 * | captures nothing | none (a `ComposableSingletons` static) | the same child restart group |
 *
 * A local capture adds no `Composer.changed` slot: a `@Composable` lambda's captures ride its `tracked` flag, unlike a
 * plain lambda's (`ComposeMemoizationSlotCensusTest`). The interpreted twin of each subject is held to the same own-slot
 * signature and the same restart group under it. Group keys are not compared: the interpreted lambda's key is the
 * producer's own (as the interpreted branch and loop keys are), so the state inside a lambda starts over once, on the
 * first reload from the compiled body.
 */
class LocalComposableLambdaSlotCensusTest {

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        LoopRowRecorder.reset()
        HotSwanExitRegistry.register(LOOP_ROW_ID) { args, c, changed ->
            HotSwanComposableThunks.invokeComposable(LOOP_ROW_ID, args, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        LoopRowRecorder.reset()
    }

    private val lambdaKey = 0x5A31

    /** `LoopRow(<param 1 | const>, 0)` as the lambda's body; nested params are the frame's `[sink, label]` + captures. */
    private fun rowBody(textLoad: IntArray, consts: Array<Any?>) = OpStream(
        textLoad + intArrayOf(OP_LOAD_CONST, consts.size, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2),
        arrayOf(*consts, 0),
    )

    private val captureStream = OpStream(
        intArrayOf(
            OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, lambdaKey, OP_STORE_LOCAL, 0,
            OP_LOAD_LOCAL, 0, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        arrayOf(rowBody(intArrayOf(OP_LOAD_PARAM, 1), emptyArray())),
    )

    private val freeStream = OpStream(
        intArrayOf(
            OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 0, lambdaKey, OP_STORE_LOCAL, 0,
            OP_LOAD_LOCAL, 0, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        arrayOf(rowBody(intArrayOf(OP_LOAD_CONST, 0), arrayOf("free"))),
    )

    private val captureThenRememberStream = OpStream(
        intArrayOf(
            OP_MAKE_COMPOSABLE_LAMBDA, 0, 0, 1, lambdaKey, OP_STORE_LOCAL, 0,
            OP_REMEMBER_VALUE, 1,
            OP_LOAD_CONST, 1, OP_LOAD_CONST, 2, OP_INVOKE_COMPOSABLE_STACK, LOOP_ROW_ID, 2,
            OP_LOAD_LOCAL, 0, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        arrayOf(rowBody(intArrayOf(OP_LOAD_PARAM, 1), emptyArray()), "A!", 0),
    )

    /** `shown` is a captured local: the frame's params `[sink, label]` then the capture, so it is param 2. */
    private val capturesLocalStream = OpStream(
        intArrayOf(
            OP_LOAD_CONST, 1, OP_STORE_LOCAL, 0,
            OP_LOAD_LOCAL, 0, OP_MAKE_COMPOSABLE_LAMBDA, 0, 1, 1, lambdaKey, OP_STORE_LOCAL, 1,
            OP_LOAD_LOCAL, 1, OP_INVOKE_CONTENT_VALUE, 0,
            OP_LOAD_LOCAL, 1, OP_INVOKE_CONTENT_VALUE, 0,
        ),
        arrayOf(rowBody(intArrayOf(OP_LOAD_PARAM, 2), emptyArray()), "A?"),
    )

    @Test
    fun theCompiledDeclarationAndInvocationCost() = runComposition {
        val data = composeAll()
        val shell = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")
        val lambdaGroup = listOf("RecomposeScopeImpl", "ComposableLambdaImpl")
        val capture = shapeOf(data, "LocalLambdaCapture")
        assertEquals(shell + "ComposableLambdaImpl", capture.ownSlotTypes, "a capturing declaration is one cached slot")
        assertEquals(listOf(lambdaGroup), capture.children.map { it.ownSlotTypes }, "c() is one restart group")
        val free = shapeOf(data, "LocalLambdaFree")
        assertEquals(shell, free.ownSlotTypes, "a capture-free declaration is a static and writes nothing")
        assertEquals(listOf(lambdaGroup), free.children.map { it.ownSlotTypes }, "c() is still one restart group")
        assertEquals(
            shell + listOf("ComposableLambdaImpl", "String"),
            shapeOf(data, "LocalLambdaCaptureThenRemember").ownSlotTypes,
            "the cached slot sits at the declaration, ahead of a later remember",
        )
        val twice = shapeOf(data, "LocalLambdaCapturesLocal")
        assertEquals(shell + "ComposableLambdaImpl", twice.ownSlotTypes, "a captured LOCAL adds no changed() slot")
        assertEquals(listOf(lambdaGroup, lambdaGroup), twice.children.map { it.ownSlotTypes }, "one group per call")
    }

    @Test
    fun theInterpretedDeclarationWritesWhatTheCompiledOneWrites() = runComposition {
        // Installed before the first composition, so each twin composes interpreted from the start and is measured
        // raw (no baseline to gate against), as `ComposeMemoizationSlotCensusTest` measures op-6.
        for ((name, stream) in listOf(
            "LocalLambdaCaptureReloaded" to captureStream,
            "LocalLambdaFreeReloaded" to freeStream,
            "LocalLambdaCaptureThenRememberReloaded" to captureThenRememberStream,
            "LocalLambdaCapturesLocalReloaded" to capturesLocalStream,
        )) {
            assertTrue(HotSwanBlocks.install(localLambdaKey(name), stream, valueParamCount = 2), "$name must install")
        }
        val data = composeAll()
        for (name in listOf("LocalLambdaCapture", "LocalLambdaFree", "LocalLambdaCaptureThenRemember", "LocalLambdaCapturesLocal")) {
            val compiled = shapeOf(data, name)
            val interpreted = shapeOf(data, name + "Reloaded")
            assertEquals(compiled.ownSlotTypes, interpreted.ownSlotTypes, "$name: the declaring group's own slots")
            assertEquals(
                compiled.children.map { it.ownSlotTypes },
                interpreted.children.map { it.ownSlotTypes },
                "$name: the groups under it, each invocation's restart group included",
            )
        }
    }

    private suspend fun CompositionScope.composeAll(): CompositionData {
        var handle: CompositionData? = null
        setContent {
            handle = currentComposer.compositionData
            LocalLambdaCapture(Sink(), "A")
            LocalLambdaFree(Sink(), "A")
            LocalLambdaCaptureThenRemember(Sink(), "A")
            LocalLambdaCapturesLocal(Sink(), "A")
            LocalLambdaCaptureReloaded(Sink(), "A")
            LocalLambdaFreeReloaded(Sink(), "A")
            LocalLambdaCaptureThenRememberReloaded(Sink(), "A")
            LocalLambdaCapturesLocalReloaded(Sink(), "A")
        }
        advance()
        return handle!!
    }

    private fun shapeOf(data: CompositionData, name: String): GroupShape {
        val shape = SlotKeyDiffer.captureForKey(data, localLambdaKey(name))
        assertEquals(1, shape.roots.size, "$name resolved to ${shape.roots.size} live groups")
        return shape.roots.single()
    }
}
