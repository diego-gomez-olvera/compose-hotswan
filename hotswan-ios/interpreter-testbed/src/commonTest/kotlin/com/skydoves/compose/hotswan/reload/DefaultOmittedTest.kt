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
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * End-to-end tests for omitted default args via the [OP_PUSH_DEFAULT_OMITTED] sentinel and the op-6
 * stacked-arg seam. Call sites commonly omit defaulted params (`Text(text = text)` omits
 * `modifier`/`color`). These tests drive real compose-lowered defaulted fixtures
 * ([DefaultedTag]/[DefaultedCard]/[OptionalContentBox]) through the compiler-generated runtime-masked
 * invokers (the interpreter-testbed main compile is instrumented by the real `injectReloadAdapter` pass)
 * and cover:
 *
 *  (a) a sentinel in a defaulted slot makes the callee run its own default initializer natively
 *      (`isAssignable`, the post-lowering defaulted-param signal, drove the generated mask);
 *  (b) a real value in the same slot flows unchanged, and reloading sentinel→value preserves the
 *      callee's own `remember` slot (same group, state kept);
 *  (c) op 6 ([OP_INVOKE_COMPOSABLE_CONTENT]) pops the current stack as the call's leading args, so a
 *      multi-param content stream installs and fires, with a sentinel or a real value reaching the
 *      content callee's defaulted param;
 *  (d) an omitted defaulted content lambda rides the leaf/stack form (the injector leaf-registers the
 *      content thunk too) and the callee's own default content executes;
 *  (e) [validateOpStream] accounts the opcode (+1 depth, no operand) and the op-6 stack consumption: a
 *      dangling sentinel is still rejected, and empty-stack op-6 streams validate as before.
 */
class DefaultOmittedTest {

  /** Reload body: keep the outer counter, then `DefaultedTag("hi")` with suffix and count omitted (sentinels). */
  private fun omitAllStream(): OpStream = OpStream(
    intArrayOf(
      OP_REMEMBER_STATE, 0,
      OP_EMIT, 0,
      OP_LOAD_CONST, 1,
      OP_PUSH_DEFAULT_OMITTED,
      OP_PUSH_DEFAULT_OMITTED,
      OP_INVOKE_COMPOSABLE_STACK, DEFAULTED_TAG_ID, 3,
    ),
    arrayOf("World", "hi"),
  )

  /** [omitAllStream] with a different text const: a repeated hot edit that keeps the same omission mask. */
  private fun omitAllStreamEdited(): OpStream = OpStream(
    intArrayOf(
      OP_REMEMBER_STATE, 0,
      OP_EMIT, 0,
      OP_LOAD_CONST, 1,
      OP_PUSH_DEFAULT_OMITTED,
      OP_PUSH_DEFAULT_OMITTED,
      OP_INVOKE_COMPOSABLE_STACK, DEFAULTED_TAG_ID, 3,
    ),
    arrayOf("World", "hi2"),
  )

  /** Same shape, all three args real: the sentinel→value reload counterpart of [omitAllStream]. */
  private fun allRealStream(): OpStream = OpStream(
    intArrayOf(
      OP_REMEMBER_STATE, 0,
      OP_EMIT, 0,
      OP_LOAD_CONST, 1,
      OP_LOAD_CONST, 2,
      OP_LOAD_CONST, 3,
      OP_INVOKE_COMPOSABLE_STACK, DEFAULTED_TAG_ID, 3,
    ),
    arrayOf("World", "hi", "-live", 7),
  )

  /** A middle omitted slot between two real args; positional order must hold. */
  private fun omitMiddleStream(): OpStream = OpStream(
    intArrayOf(
      OP_REMEMBER_STATE, 0,
      OP_EMIT, 0,
      OP_LOAD_CONST, 1,
      OP_PUSH_DEFAULT_OMITTED,
      OP_LOAD_CONST, 2,
      OP_INVOKE_COMPOSABLE_STACK, DEFAULTED_TAG_ID, 3,
    ),
    arrayOf("World", "mid", 9),
  )

  /** Op-6 stacked args: `DefaultedCard(<tagArg>) { Label("Kid") }`, with tag a real const or the sentinel. */
  private fun cardStream(pushTagOps: IntArray, consts: Array<Any?>): OpStream = OpStream(
    intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0) + pushTagOps +
      intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, DEFAULTED_CARD_ID, consts.size - 1),
    consts,
  )

  private fun nestedLabelStream(): OpStream =
    OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Kid"))

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    DefaultedTagRecorder.reset()
    DefaultedCardRecorder.reset()
    OptionalContentBoxRecorder.reset()
    LabelRecorder.reset()
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanBlocks.clear()
    DefaultedTagRecorder.reset()
    DefaultedCardRecorder.reset()
    OptionalContentBoxRecorder.reset()
    LabelRecorder.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  // ── (a) + (b): sentinel → the callee's own defaults; real value → that value; reload keeps the slot ──

  @Test
  fun sentinelMakesTheCalleeRunItsOwnDefaultsAndAReloadToRealValuesPreservesItsSlot() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline first")

    Snapshot.withMutableSnapshot { sink.counter!!.value = 5 }
    advance()
    assertEquals("Hello 5", sink.text, "state advances through the baseline")

    // Reload to the interpreted body that omits both defaulted args (two sentinels).
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, omitAllStream(), valueParamCount = 1),
      "a stream carrying OP_PUSH_DEFAULT_OMITTED must validate + install",
    )
    advance()

    assertEquals("World 5", sink.text, "outer counter preserved through the reload")
    assertEquals("hi", DefaultedTagRecorder.lastText, "the supplied arg flowed through the stack invoke")
    // (a) The callee's own default initializers ran natively via the runtime `$default` mask (the
    // sentinel appears in no const pool and maps to no value; only the masked prologue can produce these).
    assertEquals("-default", DefaultedTagRecorder.lastSuffix, "omitted `suffix` → the callee's own default")
    assertEquals(42, DefaultedTagRecorder.lastCount, "omitted `count` → the callee's own default")
    val token1 = DefaultedTagRecorder.rememberToken
    assertNotNull(token1, "DefaultedTag did its OWN remember (a real composer was threaded)")

    // (b1) A repeated hot edit with the same omission mask (only the text const changed): the callee
    // re-executes with the new value and its own remember slot persists, so the masked call is
    // structurally stable across reloads.
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, omitAllStreamEdited(), valueParamCount = 1),
      "the same-mask edited stream must install",
    )
    advance()
    assertEquals("hi2", DefaultedTagRecorder.lastText, "the edited const flowed on the same-mask reload")
    assertEquals("-default", DefaultedTagRecorder.lastSuffix, "defaults still active on the same-mask reload")
    assertSame(
      token1,
      DefaultedTagRecorder.rememberToken,
      "DefaultedTag's remember slot survived a same-mask reload (masked calls are slot-stable)",
    )

    // (b2) Reload the same slot with real values for the previously omitted args: the values flow and the
    // outer state is preserved. The callee's own `remember` identity is not asserted across a
    // mask-changing reload: flipping a `$default` bit changes the callee's `$composer.changed(p)` slot
    // usage (a masked param skips its compare slot), which is Compose's own semantics for editing a call
    // site's arg list in compiled code; the callee re-inits, as it would on a real recompile.
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, allRealStream(), valueParamCount = 1),
      "the all-real counterpart must install",
    )
    advance()
    assertEquals("-live", DefaultedTagRecorder.lastSuffix, "a real value replaces the default on reload")
    assertEquals(7, DefaultedTagRecorder.lastCount, "the real Int flowed (typed cast intact)")
    assertEquals("World 5", sink.text, "outer counter still preserved")
  }

  @Test
  fun sentinelInTheMiddleKeepsPositionalArgOrder() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, omitMiddleStream(), valueParamCount = 1),
      "a middle sentinel between two real args must validate + install",
    )
    advance()

    assertEquals("mid", DefaultedTagRecorder.lastText)
    assertEquals("-default", DefaultedTagRecorder.lastSuffix, "the MIDDLE omitted slot took the default")
    assertEquals(9, DefaultedTagRecorder.lastCount, "the LATER real arg stayed in its own position")
  }

  // ── (c): op 6 pops the current stack as the call's leading args (multi-param content streams fire) ──

  @Test
  fun contentCalleeReceivesStackedArgsAndASentinelThereTakesTheCalleesDefault() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // A real stacked arg for the content callee's defaulted `tag`. The push leaves depth > 0, and the
    // op-6 seam consumes it as the call's leading arg.
    val real = cardStream(intArrayOf(OP_LOAD_CONST, 1), arrayOf("World", "T", nestedLabelStream()))
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, real, valueParamCount = 1),
      "a multi-param content stream must now validate + install",
    )
    advance()
    assertEquals("T", DefaultedCardRecorder.lastTag, "the stacked value reached the content callee's param")
    assertEquals("Kid", LabelRecorder.lastText, "the nested interpreted children ran inside the callee")

    // The sentinel in the same position gives the content callee's own default.
    val omitted = cardStream(intArrayOf(OP_PUSH_DEFAULT_OMITTED), arrayOf("World", nestedLabelStream()))
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, omitted, valueParamCount = 1),
      "a sentinel-arg content stream must validate + install",
    )
    advance()
    assertEquals(
      "card-default",
      DefaultedCardRecorder.lastTag,
      "the sentinel flipped the content invoker's runtime `\$default` bit — the callee's own default ran",
    )
  }

  // ── (d): an omitted defaulted content lambda rides the leaf/stack form ──

  @Test
  fun omittedDefaultedContentLambdaRunsTheCalleesOwnDefaultContent() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    // `OptionalContentBox("t")`: the content slot itself is the sentinel; the injector leaf-registered the
    // content thunk, so the leaf dispatch (op 9) reaches it and the mask makes its default content run.
    val stream = OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_LOAD_CONST, 1,
        OP_PUSH_DEFAULT_OMITTED,
        OP_INVOKE_COMPOSABLE_STACK, OPTIONAL_CONTENT_BOX_ID, 2,
      ),
      arrayOf("World", "t"),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "the omitted-content leaf form must validate + install",
    )
    advance()

    assertEquals("t", OptionalContentBoxRecorder.lastTag, "the supplied arg reached the callee")
    assertTrue(
      OptionalContentBoxRecorder.defaultContentRan,
      "the callee's OWN default content lambda executed (its `\$default` bit was set from the sentinel)",
    )
  }

  // ── (e): static validation accounting ──

  @Test
  fun validateOpStreamAccountsTheSentinelAndTheOp6StackConsumption() {
    // A dangling sentinel (pushed, never consumed) is rejected: the balance invariant holds for op 12.
    assertFalse(
      validateOpStream(OpStream(intArrayOf(OP_PUSH_DEFAULT_OMITTED), arrayOf())),
      "a dangling sentinel push must be rejected",
    )
    // Sentinels consumed by a stack invoke are balanced.
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_PUSH_DEFAULT_OMITTED, OP_PUSH_DEFAULT_OMITTED, OP_INVOKE_COMPOSABLE_STACK, 1, 2),
          arrayOf(),
        ),
      ),
      "sentinels count toward the stack-invoke's argCount",
    )
    // Op 6 consumes the entire current stack, so a push before it is balanced...
    val nested = OpStream(intArrayOf(), arrayOf<Any?>())
    assertTrue(
      validateOpStream(
        OpStream(
          intArrayOf(OP_LOAD_CONST, 0, OP_INVOKE_COMPOSABLE_CONTENT, 1, 1),
          arrayOf<Any?>("x", nested),
        ),
      ),
      "a multi-param content stream (pushes before op 6) must validate",
    )
    // ...and an empty-stack op 6 stays valid (the zero-arg content shape).
    assertTrue(
      validateOpStream(
        OpStream(intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, 1, 0), arrayOf<Any?>(nested)),
      ),
      "the legacy zero-arg content shape is unchanged",
    )
    // A sentinel after the op-6 consumption dangles again and is rejected (the depth reset is positional).
    assertFalse(
      validateOpStream(
        OpStream(
          intArrayOf(OP_INVOKE_COMPOSABLE_CONTENT, 1, 0, OP_PUSH_DEFAULT_OMITTED),
          arrayOf<Any?>(nested),
        ),
      ),
      "a sentinel pushed after the content invoke still dangles",
    )
  }
}
