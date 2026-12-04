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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The side channel for the fake "button" exit, a `@Composable`-with-an-`onClick` stand-in. Its invoker
 * receives `args[0]` as the reconstructed lambda, invokes it (so the lambda is live and callable), and
 * records the value the lambda produced. Same observation-channel shape as [LabelRecorder].
 */
private object ButtonRecorder {
  var lastLabel: String? = null
  var onClickResult: Any? = null
  var onClickInvocations: Int = 0

  fun reset() {
    lastLabel = null
    onClickResult = null
    onClickInvocations = 0
  }
}

/**
 * A plain sink the reconstructed captured lambda writes into, a stand-in for whatever the app's real
 * `onClick` closes over and mutates. Shows a capturing factory returns a lambda closed over the current
 * pushed capture value (not a stale one baked at registration).
 */
private object ClickSink {
  var written: Any? = null

  fun reset() {
    written = null
  }
}

/**
 * End-to-end tests for OP_MAKE_LAMBDA (op 19): an interpreted body reconstructs a non-composable lambda
 * literal from a registered baseline factory and feeds it as a real compiled `@Composable`'s functional
 * arg (`onClick`), driven through a live composition. Two shapes, both chains the producer emits:
 *
 *  - Zero capture: `[OP_MAKE_LAMBDA, factoryId, 0]` → `[OP_INVOKE_COMPOSABLE_STACK, id, 1]`, the
 *    empty/top-level-call `onClick = { … }`. The factory ignores its args and returns the lambda; the
 *    button exit invokes it; the lambda's effect is observed. The lambda reaches a leaf exit's onClick and
 *    is invocable, and it is in no const pool, so only op-19 dispatch can produce it.
 *  - One capture: `[OP_LOAD_PARAM 0]` → `[OP_MAKE_LAMBDA, factoryId, 1]` →
 *    `[OP_INVOKE_COMPOSABLE_STACK, id, 1]`, a captured `onClick = { sink.write(name) }`. The producer pushes
 *    the live capture (here `params[0]`) before the op; the factory closes the returned lambda over that
 *    current value. Checked by pushing a value, invoking the returned lambda, and observing the current
 *    capture rather than a value baked at registration.
 *
 * Also covers slot fidelity (the outer interpreter counter and the button's own remember survive the
 * reload; op 19 does not touch the composer) and the changed-lambda bail (an unregistered factory id gets
 * the whole stream rejected at validation, so the baseline is kept).
 */
class MakeLambdaInterpreterTest {

  private val zeroCaptureFactoryId = 0xC1A
  private val oneCaptureFactoryId = 0xC1B
  private val buttonId = 0xC1C

  @BeforeTest
  fun setUp() {
    HotSwanExitRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    ButtonRecorder.reset()
    ClickSink.reset()

    // The button exit: a `@Composable Button(onClick: () -> Unit, label: String)` stand-in. Its invoker
    // pulls the reconstructed lambda from args, invokes it (a live, callable closure), and records the
    // label and the lambda's result. This is the shape a compiler-generated exit invoker for a composable
    // with an `onClick` param carries.
    HotSwanExitRegistry.register(buttonId) { args, _, _ ->
      @Suppress("UNCHECKED_CAST")
      val onClick = args[0] as () -> Any?
      ButtonRecorder.lastLabel = args.getOrNull(1) as? String
      ButtonRecorder.onClickInvocations++
      ButtonRecorder.onClickResult = onClick()
    }

    // A zero-capture lambda factory: ignores its args and returns the lambda literal (the compiler
    // registers `{ _ -> { … } }` for an empty / top-level-call `onClick`). The returned `() -> String` is
    // the baseline lambda's own body.
    HotSwanLambdaRegistry.register(zeroCaptureFactoryId) { _ -> { "clicked-zero-capture" } }

    // A one-capture lambda factory: closes the returned lambda over caps[0] (the reload's current pushed
    // value). The compiler lambda-lifts `{ ClickSink.written = name }` to `{ caps -> { ClickSink
    // .written = caps[0] } }`, so the returned lambda writes whatever value was pushed for this reload.
    HotSwanLambdaRegistry.register(oneCaptureFactoryId) { caps -> { ClickSink.written = caps[0] } }
  }

  @AfterTest
  fun tearDown() {
    HotSwanExitRegistry.clear()
    HotSwanLambdaRegistry.clear()
    HotSwanBlocks.clear()
    LabelRecorder.reset()
    ButtonRecorder.reset()
    ClickSink.reset()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  /** Zero capture: a reconstructed lambda reaches the button exit's onClick and is invocable. */
  @Test
  fun zeroCaptureLambdaReachesExitOnClickAndIsInvocable() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline renders first")

    // Reload to a body that makes a zero-capture lambda and feeds it to the button exit as onClick, with a
    // literal label as the second arg: `Button(onClick = { … }, label = "Go")`.
    val stream = OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_MAKE_LAMBDA, zeroCaptureFactoryId, 0,
        OP_LOAD_CONST, 1,
        OP_INVOKE_COMPOSABLE_STACK, buttonId, 2,
      ),
      arrayOf("World", "Go"),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "the zero-capture OP_MAKE_LAMBDA stream must install (factory registered)",
    )
    advance()

    // Slot fidelity: the outer interpreter counter survived the reload (op 19 does not touch the composer).
    assertEquals("World 0", sink.text, "outer counter preserved through the make-lambda body")
    assertEquals("Go", ButtonRecorder.lastLabel, "the literal label arg reached the button EXIT")
    assertTrue(ButtonRecorder.onClickInvocations > 0, "the button EXIT invoked the reconstructed onClick")
    // The value flowed from the reconstructed lambda's own body, which is in no const pool.
    assertEquals(
      "clicked-zero-capture",
      ButtonRecorder.onClickResult,
      "op-19 reconstructed the baseline lambda and the EXIT invoked it live",
    )
  }

  /** One capture: a captured factory returns a lambda closed over the current pushed capture value. */
  @Test
  fun capturedLambdaClosesOverTheCurrentPushedCapture() = runComposition {
    // A single-value-param reloadable composable so OP_LOAD_PARAM 0 forwards a live incoming value as the
    // capture. GreetingV3 takes a Sink as params[0]; push it as the capture and check that the returned
    // lambda writes that live object (the current capture) when invoked.
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()

    val stream = OpStream(
      intArrayOf(
        OP_REMEMBER_STATE, 0,
        OP_EMIT, 0,
        OP_LOAD_PARAM, 0, // push the live capture (params[0] = the Sink)
        OP_MAKE_LAMBDA, oneCaptureFactoryId, 1, // factory closes the lambda over it
        OP_LOAD_CONST, 1,
        OP_INVOKE_COMPOSABLE_STACK, buttonId, 2,
      ),
      arrayOf("World", "Go"),
    )
    assertTrue(
      HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "the one-capture OP_MAKE_LAMBDA stream must install",
    )
    advance()

    // The button invoked the reconstructed onClick, which wrote its captured value into the sink. The
    // captured value is the live params[0] (the Sink instance), checked by identity, not a baked constant.
    assertTrue(ButtonRecorder.onClickInvocations > 0, "the button invoked the captured onClick")
    assertNotNull(ClickSink.written, "the captured lambda ran and wrote its capture")
    assertTrue(
      ClickSink.written === sink,
      "the reconstructed lambda closed over the CURRENT pushed capture (the live Sink), not a stale value",
    )
  }

  /** The changed-lambda bail: an unregistered factory id (a body edit gives a different fingerprint) is rejected. */
  @Test
  fun unregisteredFactoryIdIsRejectedKeepingTheBaseline() = runComposition {
    val sink = Sink()
    setContent { GreetingV3(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "compiled baseline renders first")

    // A different fingerprint (the edited-lambda case) resolves to no registered factory. install must
    // reject the stream (baseline kept) rather than NPE at render on `lookup(id)!!`.
    val changedFingerprint = 0xDEAD // no factory registered under this id
    val stream = OpStream(
      intArrayOf(
        OP_MAKE_LAMBDA, changedFingerprint, 0,
        OP_LOAD_CONST, 0,
        OP_INVOKE_COMPOSABLE_STACK, buttonId, 2,
      ),
      arrayOf("Go"),
    )
    assertTrue(
      !HotSwanBlocks.install(GREETINGV3_KEY, stream, valueParamCount = 1),
      "an unregistered lambda-factory id (a changed lambda) must be validate-rejected",
    )
    advance()

    // The baseline is intact: the button exit never ran, and the compiled Greeting still renders.
    assertNull(ButtonRecorder.lastLabel, "the rejected stream never reached the button EXIT")
    assertEquals("Hello 0", sink.text, "the compiled baseline is kept after the reject")
  }
}
