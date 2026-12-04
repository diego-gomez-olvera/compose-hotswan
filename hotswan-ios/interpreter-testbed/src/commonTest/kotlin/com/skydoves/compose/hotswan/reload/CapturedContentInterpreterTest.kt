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

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end tests for OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED (38) / _SCOPED_CAPTURED (39): nested
 * content reading the enclosing body's slots across the fresh-locals boundary (the `<get-textColor>`
 * family). What these pin:
 *
 *  1. the capture layout: captures are pushed after the args (`[…args, cap1..capN]`); the runtime pops
 *     the captures, the remaining stack is the args, and the nested stream addresses capture `k` at
 *     `OP_LOAD_PARAM (params.size + k)`; a misaligned base would read an arg as a capture;
 *  2. a captured delegate slot carries the live `MutableState`: the nested read hop
 *     `[LOAD_PARAM cap, INVOKE_GETTER State.value]` sees an external write on recomposition, exactly the
 *     compiled capture semantics (a `.value` snapshot would freeze it);
 *  3. op 39 prepends the callee-delivered scope: `params' = [scope] + params + caps`;
 *  4. validation: `capCount == 0` rejects (ops 6/18 are the canonical capture-free encodings), a capture
 *     underflow rejects, and a nested `OP_LOAD_PARAM` past `params.size + capCount` rejects, each at
 *     install, never at render.
 */
class CapturedContentInterpreterTest {

  private val contentExitId = 0x38C1
  private val labelExitId = 0x38C2

  private var observedArgs: Array<Any?>? = null
  private val renderedMarkers = ArrayList<String>()

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    observedArgs = null
    renderedMarkers.clear()
    HotSwanExitRegistry.register(labelExitId) { args, _, _ -> renderedMarkers.add(args[0].toString()) }
    // The content-taking exit stand-in (a `Container(content)` shape): records args, runs the content.
    HotSwanExitRegistry.registerContent(contentExitId) { args, content, composer, _ ->
      observedArgs = args
      content(composer, 0)
    }
    HotSwanExitRegistry.registerScopedContent(contentExitId) { args, content, composer, _ ->
      observedArgs = args
      content("SCOPE", composer, 0)
    }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  @Test
  fun capturesLandPastTheParamsAndStayOutOfTheExitArgs() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // GreetingV3 has 1 param, so the nested stream's capture 0 is param index 1.
    val nestedOps = intArrayOf(OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1)
    val nested = OpStream(nestedOps, arrayOf())
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, // the arg
        OP_LOAD_CONST, 1, // the capture (pushed after the args)
        OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 2, 1,
      ),
      arrayOf("hdr", 42, nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()

    assertEquals(listOf("42"), renderedMarkers, "capture 0 must land at param index params.size + 0")
    assertEquals(1, observedArgs?.size, "the capture must NOT leak into the exit's stack args")
    assertEquals("hdr", observedArgs?.get(0))
  }

  /** A delegate captures its live State, never a value snapshot. */
  @Test
  fun aCapturedStateStaysLiveAcrossRecomposition() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    val live = mutableStateOf(7)
    HotSwanGetterRegistry.register("androidx.compose.runtime.State.value".hashCode()) { r -> (r as State<*>).value }
    val nested = OpStream(
      intArrayOf(
        OP_LOAD_PARAM, 1,
        OP_INVOKE_GETTER, "androidx.compose.runtime.State.value".hashCode(),
        OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 1, 1),
      arrayOf(live, nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(listOf("7"), renderedMarkers)

    renderedMarkers.clear()
    Snapshot.withMutableSnapshot { live.value = 99 }
    advance()
    assertEquals(
      listOf("99"),
      renderedMarkers,
      "the captured MutableState must be read LIVE inside the nested content — a snapshot capture " +
        "would still render 7",
    )
    HotSwanGetterRegistry.clear()
  }

  @Test
  fun scopedCapturedPrependsTheScope() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    // params' = [scope] + params(1) + caps, so scope is at 0 and capture 0 at index 2.
    val nested = OpStream(
      intArrayOf(
        OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_SCOPED_CAPTURED, contentExitId, 1, 1),
      arrayOf("CAP", nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("SCOPE", "CAP"),
      renderedMarkers,
      "op-39 layout must be [scope] + params + caps — the pinned op-18 contract with captures appended",
    )
  }

  /** Op 40, the AnimatedContent shape: `params' = [scope, item] + params + caps`. */
  @Test
  fun scoped2DeliversScopeItemParamsAndCaps() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    HotSwanExitRegistry.registerScoped2Content(contentExitId) { args, content, composer, _ ->
      observedArgs = args
      content("SC", "ITEM", composer, 0)
    }
    // params' = [scope, item] + params(1) + caps(1): indices 0, 1, 2, 3.
    val nested = OpStream(
      intArrayOf(
        OP_LOAD_PARAM, 0, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
        OP_LOAD_PARAM, 3, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
      ),
      arrayOf(),
    )
    val stream = OpStream(
      intArrayOf(
        OP_LOAD_CONST, 0, // arg
        OP_LOAD_CONST, 1, // capture
        OP_INVOKE_COMPOSABLE_CONTENT_SCOPED2, contentExitId, 2, 1,
      ),
      arrayOf("hdr", "CAP", nested),
    )
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1))
    advance()
    assertEquals(
      listOf("SC", "ITEM", "CAP"),
      renderedMarkers,
      "op-40 layout must be [scope, item] + params + caps — the AnimatedContent contract",
    )
    assertEquals("hdr", observedArgs?.get(0), "captures must not leak into the exit's stack args")
  }

  /**
   * A captured content inside a captured content. The inner stream receives the outer content's whole params, its
   * captures included, so its own capture 0 sits past them: GreetingV3's 1 param, the outer capture, then the inner.
   * Index 1 is still in bounds and reads the outer capture, so a producer that numbers the inner capture from the
   * enclosing params alone installs and renders the wrong value.
   */
  @Test
  fun anInnerCaptureSitsPastTheOuterContentsCaptures() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    fun outerWithInnerReading(index: Int): OpStream {
      val inner = OpStream(intArrayOf(OP_LOAD_PARAM, index, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf())
      val outer = OpStream(
        intArrayOf(
          OP_LOAD_PARAM, 1, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1,
          OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 1, 1,
        ),
        arrayOf("inner", inner),
      )
      return OpStream(
        intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 1, 1),
        arrayOf("outer", outer),
      )
    }
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, outerWithInnerReading(2), valueParamCount = 1))
    advance()
    assertEquals(listOf("outer", "inner"), renderedMarkers, "the inner capture is at 1 + 1 + 0")

    renderedMarkers.clear()
    assertTrue(HotSwanBlocks.install(GREETINGV3_KEY, outerWithInnerReading(1), valueParamCount = 1))
    advance()
    assertEquals(listOf("outer", "outer"), renderedMarkers, "index 1 installs and reads the outer capture")
  }

  @Test
  fun validationRejectsZeroCapUnderflowAndOutOfBoundNestedParam() {
    val nested = OpStream(intArrayOf(), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 1, 0), arrayOf("x", nested)),
        valueParamCount = 1,
      ),
      "capCount == 0 must reject — op-6 is the canonical capture-free encoding",
    )
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 0, 1), arrayOf(nested)),
        valueParamCount = 1,
      ),
      "a capture UNDERFLOW (empty stack) must reject",
    )
    // The nested bound is params.size + capCount = 2, so LOAD_PARAM 2 is out of bounds.
    val outOfBound = OpStream(intArrayOf(OP_LOAD_PARAM, 2, OP_INVOKE_COMPOSABLE_STACK, labelExitId, 1), arrayOf())
    assertFalse(
      HotSwanBlocks.install(
        GREETINGV3_KEY,
        OpStream(intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT_CAPTURED, contentExitId, 1, 1), arrayOf("c", outOfBound)),
        valueParamCount = 1,
      ),
      "a nested LOAD_PARAM past params.size + capCount must reject at install",
    )
  }
}
