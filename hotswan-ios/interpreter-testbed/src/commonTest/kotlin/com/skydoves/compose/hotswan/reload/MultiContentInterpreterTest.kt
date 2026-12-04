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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_INVOKE_COMPOSABLE_MULTI_CONTENT (op 37), the runtime half of a multi-content
 * exit (`Header(titleContent, searchContent)`, `BasicTooltipBox(tooltip, content)`). What these pin:
 *
 *  1. the n nested streams reach the registered [HotSwanExitMultiContentInvoker] in declared order
 *     (`contents[0]` is the first const), and each renders through its own nested `runOps` against the
 *     invoker-supplied composer (a swapped order would put the tooltip where the content belongs: a
 *     silently wrong render, worse than declining);
 *  2. the whole-stack convention holds: leading pushes become the invoker's `args`, and the stack is
 *     cleared (as for op 6);
 *  3. validation: `n < 2` rejects (the single-content form is op 6's canonical encoding, one encoding per
 *     shape), a truncated op rejects, a const index out of bounds rejects, and a non-nested const rejects,
 *     each at install (baseline kept), never at render.
 */
class MultiContentInterpreterTest {

  private val multiExitId = 0x371D
  private val labelExitId = 0x371E

  /** What the multi invoker observed: the args array + each content's render marker, in invoke order. */
  private var observedArgs: Array<Any?>? = null
  private val renderedMarkers = ArrayList<String>()

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    observedArgs = null
    renderedMarkers.clear()
    // The label exit the nested streams call; records which marker rendered.
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> renderedMarkers.add(args[0] as String) }
    // The multi-content exit: records args, then runs the contents in order (what a real
    // registrar-generated invoker does by threading contents[i] into the callee's i-th slot).
    HotSwanExitRegistry.registerMultiContent(multiExitId) { args, contents, composer, _ ->
      observedArgs = args
      // What a registrar-generated invoker does per slot: sentinel → the callee's own default (recorded
      // here as a marker), lambda → thread it.
      for (content in contents) {
        if (content === HotSwanDefaultOmitted) {
          renderedMarkers.add("<default>")
        } else {
          @Suppress("UNCHECKED_CAST")
          (content as (androidx.compose.runtime.Composer, Int) -> Unit)(composer, 0)
        }
      }
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun contentsRenderInDeclaredOrderWithLeadingArgs() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // consts: [0]="hdr" (leading arg), [1]=nested titleContent, [2]=nested searchContent.
    val title = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("TITLE"))
    val search = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("SEARCH"))
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0,
        OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 1, 0, 2,
      ),
      arrayOf("hdr", title, search),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()

    assertEquals(
      listOf("TITLE", "SEARCH"),
      renderedMarkers,
      "contents[i] must be the i-th nested const — a swapped order renders the tooltip where the content belongs",
    )
    assertEquals(1, observedArgs?.size, "the leading push must arrive as args (whole-stack exit)")
    assertEquals("hdr", observedArgs?.get(0))
  }

  /**
   * An op 37 that keys some slots gives every lambda it builds a key op, a bare marker for the rest. The
   * marked slot reaches the callee as the bare function, the keyed one as a `ComposableLambdaImpl`, in slot order.
   */
  @OptIn(androidx.compose.runtime.ComposeCompilerApi::class)
  @Test
  fun aBareMarkedSlotStaysTheBareFunctionAndAKeyedOneIsWrapped() = runComposition {
    val wrapped = ArrayList<Boolean>()
    HotSwanExitRegistry.registerMultiContent(multiExitId) { _, contents, composer, _ ->
      for (content in contents) {
        wrapped += content is androidx.compose.runtime.internal.ComposableLambda
        @Suppress("UNCHECKED_CAST")
        (content as (androidx.compose.runtime.Composer, Int) -> Any?)(composer, 0)
      }
    }
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val title = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("TITLE"))
    val search = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("SEARCH"))
    val stream = OpStream(
      intArrayOf(
        OP_CONTENT_LAMBDA_KEY, 0x3717, 1,
        OP_CONTENT_LAMBDA_KEY, 0, CONTENT_LAMBDA_BARE,
        OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 1, 0, 2,
      ),
      arrayOf(0, title, search),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(listOf("TITLE", "SEARCH"), renderedMarkers, "both slots rendered, in order")
    assertEquals(listOf(true, false), wrapped, "the keyed slot wrapped, the marked one bare")
  }

  @Test
  fun aScopedSlotBuildsTheOp18ShapeAndDeliversTheScope() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // The scoped slot's nested stream reads OP_LOAD_PARAM 0 = the live scope the callee passes.
    val scoped = OpStream(intArrayOf(OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf())
    val plain = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("PLAIN"))
    HotSwanExitRegistry.registerMultiContent(multiExitId) { _, contents, composer, _ ->
      @Suppress("UNCHECKED_CAST")
      ((contents[0]) as (androidx.compose.runtime.Composer, Int) -> Unit)(composer, 0)
      @Suppress("UNCHECKED_CAST")
      ((contents[1]) as (Any?, androidx.compose.runtime.Composer, Int) -> Unit)("SCOPE-INSTANCE", composer, 0)
    }
    val stream = OpStream(
      intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 0, 1, 1),
      arrayOf(plain, scoped),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("PLAIN", "SCOPE-INSTANCE"),
      renderedMarkers,
      "the shape-1 slot must build the op-18 lambda — params[0] IS the callee-delivered scope instance",
    )
  }

  @Test
  fun anOmittedDefaultedSlotArrivesAsTheSentinel() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // [37, id, 2, -1, c]: slot 0 omitted (defaulted at the call site), slot 1 supplied.
    val body = OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf("BODY"))
    val stream = OpStream(
      intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, -1, 0, 0),
      arrayOf(body),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("<default>", "BODY"),
      renderedMarkers,
      "the -1 operand must arrive as the sentinel IN ITS SLOT — the invoker masks it; the supplied slot renders",
    )
  }

  @Test
  fun validationRejectsSingleCountTruncationAndBadConsts() {
    val nested = OpStream(intArrayOf(), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 1, 0, 0), arrayOf(nested)),
        valueParamCount = 1,
      ),
      "n == 1 must reject — the single-content form is op-6's canonical encoding",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 0), arrayOf(nested, nested)),
        valueParamCount = 1,
      ),
      "a truncated op-37 (n=2 but one const slot) must reject",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 0, 0, 9), arrayOf(nested, nested)),
        valueParamCount = 1,
      ),
      "a const index out of bounds must reject",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_MULTI_CONTENT, multiExitId, 2, 0, 0, 0, 1), arrayOf(nested, "not-a-stream")),
        valueParamCount = 1,
      ),
      "a NON-nested const in a content slot must reject",
    )
  }
}
