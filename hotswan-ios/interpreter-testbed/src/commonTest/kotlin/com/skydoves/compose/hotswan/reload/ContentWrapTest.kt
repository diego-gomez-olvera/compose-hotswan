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
@file:OptIn(InternalComposeApi::class, ComposeCompilerApi::class)

package com.skydoves.compose.hotswan.reload

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ComposeCompilerApi
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.internal.ComposableLambda
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** funKey for [AfterContentCaller]. */
val AFTER_CONTENT_CALLER_KEY: Int = hotswanFunKey(
    "com.skydoves.compose.hotswan.reload.AfterContentCaller",
    "com.skydoves.compose.hotswan.reload.Sink",
)

@Composable
fun AfterContentCaller(sink: Sink) {
    sink.text = "compiled"
    AfterContent { Label("from-compiled") }
}

/**
 * A content handed to a compiled callee must run in a group of its own, as the compiled caller's
 * does. [AfterContent] remembers `after` right after `content()`. The compiled caller's content is a
 * `ComposableLambdaImpl`, so its slots live in the lambda's restart group and `after` is [AfterContent]'s only own slot.
 * A bare interpreted content runs straight in [AfterContent]'s group, so its `remember` takes the slot `after` owns and
 * `after` is re-created behind it: the callee's own state is lost on the caller's switch, and with a different type
 * there a compiled revert would read the content's value as its own.
 */
class ContentWrapTest {

    @BeforeTest
    fun setUp() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        AfterContentRecorder.reset()
        LabelRecorder.reset()
        HotSwanExitRegistry.registerContent(AFTER_CONTENT_ID) { args, content, c, changed ->
            HotSwanComposableThunks.invokeComposableWithContent(AFTER_CONTENT_ID, args, content, c, changed)
        }
    }

    @AfterTest
    fun tearDown() {
        HotSwanBlocks.clear()
        HotSwanExitRegistry.clear()
        AfterContentRecorder.reset()
        LabelRecorder.reset()
    }

    private fun anyGroup(groups: Iterable<CompositionGroup>, key: Int): Boolean =
        groups.any { it.key == key || anyGroup(it.compositionGroups, key) }

    /** Switches the caller to an interpreted body handing [AfterContent] a content, built with [keyOps] before it. */
    private fun switchWith(keyOps: IntArray, verify: (before: Any?, after: Any?, data: CompositionData) -> Unit) = runComposition {
        val sink = Sink()
        val nudge = mutableStateOf(0)
        var data: CompositionData? = null
        setContent {
            data = currentComposer.compositionData
            nudge.value
            AfterContentCaller(sink)
        }
        advance()
        val before = assertNotNull(AfterContentRecorder.after, "the compiled callee remembered its own state")
        // The content remembers a value of its own, the way a `remember {}` in a content lambda does.
        val content = OpStream(intArrayOf(OP_REMEMBER_VALUE, 0), arrayOf("from-content"))
        val stream = OpStream(keyOps + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, AFTER_CONTENT_ID, 0), arrayOf(content))
        assertTrue(HotSwanBlocks.install(AFTER_CONTENT_CALLER_KEY, stream, valueParamCount = 1))
        Snapshot.withMutableSnapshot { nudge.value++ }
        advance()
        advance()
        verify(before, AfterContentRecorder.after, assertNotNull(data))
    }

    @Test
    fun aBareContentTakesTheCalleesOwnSlot() = switchWith(IntArray(0)) { before, after, _ ->
        // Without a group of its own the content's `remember` reads `after`'s slot, and `after` is re-created
        // behind it.
        assertTrue(after !== before, "the bare content displaced the callee's own state")
    }

    @Test
    fun aWrappedContentLeavesTheCalleesOwnSlotAlone() = switchWith(intArrayOf(OP_CONTENT_LAMBDA_KEY, 0x5151, 0)) { before, after, data ->
        assertTrue(anyGroup(data.compositionGroups, 0x5151), "the interpreted content ran, in its own group")
        assertTrue(after === before, "the callee's own state survived the caller's switch")
    }

    /**
     * Every content op builds a wrapped content as a `ComposableLambdaImpl` of the content's own arity, which the callee
     * invokes as it would a compiled one: op 18 and op 39 hand it a scope, op 40 a scope and an item, op 38 and op 39
     * captures past the params, op 37 one lambda per slot. Each shape runs through the wrapper here, not only an
     * arity-0 content.
     */
    @Test
    fun everyContentOpRunsItsWrappedContentInAGroupOfItsOwn() = runComposition {
        val label = 0x5A01
        val callee = 0x5A02
        val rendered = ArrayList<String>()
        val wrappers = ArrayList<Boolean>()
        HotSwanExitRegistry.register(label) { args, _, _ -> rendered += args[0].toString() }
        HotSwanExitRegistry.registerContent(callee) { _, content, c, _ ->
            wrappers += content is ComposableLambda
            content(c, 0)
        }
        HotSwanExitRegistry.registerScopedContent(callee) { _, content, c, _ ->
            wrappers += content is ComposableLambda
            content("SCOPE", c, 0)
        }
        HotSwanExitRegistry.registerScoped2Content(callee) { _, content, c, _ ->
            wrappers += content is ComposableLambda
            content("SC", "ITEM", c, 0)
        }
        HotSwanExitRegistry.registerMultiContent(callee) { _, contents, c, _ ->
            wrappers += contents.all { it is ComposableLambda }
            @Suppress("UNCHECKED_CAST")
            (contents[0] as (Composer, Int) -> Unit)(c, 0)
            @Suppress("UNCHECKED_CAST")
            (contents[1] as (Any?, Composer, Int) -> Unit)("SCOPE", c, 0)
        }
        fun labels(vararg loads: Int) = OpStream(
            loads.toList().flatMap { listOf(OP_LOAD_PARAM, it, OP_INVOKE_COMPOSABLE_STACK, label, 1) }.toIntArray(),
            arrayOf(),
        )
        val plain = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, label, 1), arrayOf("PLAIN"))
        fun key(k: Int) = intArrayOf(OP_CONTENT_LAMBDA_KEY, k, 1)
        // (key, stream, what the content renders) per op. GreetingV3 has one param, so a capture sits past it.
        val cases = listOf(
            Triple(0x5B06, OpStream(key(0x5B06) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, callee, 0), arrayOf(plain)), listOf("PLAIN")),
            Triple(
                0x5B18,
                OpStream(key(0x5B18) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED, callee, 0), arrayOf(labels(0))),
                listOf("SCOPE"),
            ),
            Triple(
                0x5B38,
                OpStream(
                    intArrayOf(OP_LOAD_CONST, 0) + key(0x5B38) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, callee, 1, 1),
                    arrayOf("CAP", labels(1)),
                ),
                listOf("CAP"),
            ),
            Triple(
                0x5B39,
                OpStream(
                    intArrayOf(OP_LOAD_CONST, 0) + key(0x5B39) +
                        intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, callee, 1, 1),
                    arrayOf("CAP", labels(0, 2)),
                ),
                listOf("SCOPE", "CAP"),
            ),
            Triple(
                0x5B40,
                OpStream(key(0x5B40) + intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2, callee, 0, 0), arrayOf(labels(0, 1))),
                listOf("SC", "ITEM"),
            ),
            Triple(
                0x5B37,
                OpStream(
                    key(0x5B37) + key(0x5C37) + intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, callee, 2, 0, 0, 1, 1),
                    arrayOf(plain, labels(0)),
                ),
                listOf("PLAIN", "SCOPE"),
            ),
        )
        var data: CompositionData? = null
        setContent {
            data = currentComposer.compositionData
            GreetingV3(Sink())
        }
        advance()
        for ((k, stream, expected) in cases) {
            rendered.clear()
            wrappers.clear()
            assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1), "installs: ${k.toString(16)}")
            advance()
            assertEquals(expected, rendered, "the wrapped content still reaches its scope, item and captures: ${k.toString(16)}")
            assertEquals(listOf(true), wrappers, "the callee was handed a ComposableLambdaImpl: ${k.toString(16)}")
            assertTrue(anyGroup(assertNotNull(data).compositionGroups, k), "the content ran in its own group: ${k.toString(16)}")
        }
        assertTrue(anyGroup(assertNotNull(data).compositionGroups, 0x5C37), "op-37's second slot has its own group too")
    }
}
