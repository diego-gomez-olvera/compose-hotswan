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
 * A consumed reload gate really means "the composable re-ran", checked against a real composition.
 *
 * `OpStreamRenderConfirmTest` (in `interpreter-runtime-native`) covers the ledger's arithmetic and the
 * wire, but that module has no Compose. These tests pin that the evidence the confirm reports is
 * produced by the composition itself, on the recomposition the install triggers, through the
 * compiler-injected `HotSwanBlocks.recordComposition` side effect, with no transport-side wiring and
 * no second round trip.
 *
 * The handler replies `Ok(installedCount)` before any verdict exists.
 * [theOkReplyIsWrittenBeforeAnythingHasReRun] asserts exactly that (`Ok(1)` with zero gates consumed),
 * and then the same ledger answering `1` once the composition has had its turn.
 */
class OpStreamRenderLedgerTest {

  @BeforeTest
  fun setUp() {
    HotSwanBlocks.clear()
    OpStreamRenderRecorder.resetForTest()
    IosReloadHealthRecorder.resetForTest()
  }

  @AfterTest
  fun tearDown() {
    HotSwanBlocks.clear()
    OpStreamRenderRecorder.resetForTest()
    IosReloadHealthRecorder.resetForTest()
    Snapshot.withMutableSnapshot { interpreterGeneration.value = 0 }
  }

  /**
   * The canonical silent corruption: two `remember`s where the compiled baseline has one. It renders, so
   * the wire says `Ok`, and its own-slot run diverges, so the post-settle gate takes it back.
   */
  private val misalignedExtraStateStream: OpStream =
    OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

  /** The other half of a two-key push: one `remember`, matching [IsoB]'s compiled own-slot run exactly. */
  private val alignedSiblingStream: OpStream =
    OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("Beta"))

  private fun requestFor(stream: OpStream): ByteArray = OpStreamTestEncoder.encodeRequest(
    OpStreamReloadRequest(
      buildId = "ledger-build",
      pluginVersion = "2.0.0",
      streams = mapOf(GREETINGV4_KEY to stream),
      valueParamCounts = mapOf(GREETINGV4_KEY to 1),
    ),
  )

  @Test
  fun theOkReplyIsWrittenBeforeAnythingHasReRun() = runComposition {
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "precondition: the compiled baseline renders")

    val response = OpStreamTestEncoder.decodeResponse(
      OpStreamReloadHandler.handleFrame(requestFor(worldViaThunkOpStream), HotSwanBlocks::install),
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "precondition: the wire says Ok, was $response")
    assertEquals(1, response.installedCount, "precondition: the device counted one install")

    // This is the instant the `Ok` frame goes out and the host prints "reloaded instantly
    // (1 update(s))". The body has not run yet (nothing has recomposed), so an installed count is all
    // the reply can mean.
    val atReplyTime = assertNotNull(OpStreamRenderRecorder.newest(), "the push must be bracketed")
    assertEquals(1, atReplyTime.installedKeys, "one stream was installed")
    assertEquals(1, atReplyTime.gateArmedKeys, "…and the composable is on screen, so it CAN be observed")
    assertEquals(0, atReplyTime.gateConsumedKeys, "…and at reply time the composition has not run it")
    assertFalse(atReplyTime.allGatesSettled, "so the confirm must still wait")

    // ...and the recomposition the install scheduled. The gate is self-driving: the compiler-injected
    // `recordComposition` posts `finishReloadGate` as a side effect of this very recomposition.
    advance()
    assertEquals("World#0", sink.text, "the installed body is what ran")
    val settled = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(1, settled.gateConsumedKeys, "the composable re-ran, and the ledger now says so")
    assertEquals(0, settled.gateRevertedKeys, "…and the reload survived")
    assertTrue(settled.allGatesSettled, "every gate this push armed has produced its verdict")
    assertEquals(
      settled.generation,
      OpStreamRenderConfirmHandler
        .awaitConfirm(OpStreamRenderConfirmHandler.NEWEST_GENERATION, waitMs = 0, sleepMs = {})!!
        .generation,
      "and the confirm answers from exactly this record",
    )
  }

  @Test
  fun anInstallOnAnOffScreenComposableArmsNoGateAndIsNotCountedAsRendered() = runComposition {
    // Nothing composes GreetingV4, so `HotSwanBlocks` never captured a compiled baseline for its key and
    // the install is ungated. This must never be folded into either half: it is not a success (nothing
    // re-ran) and not a failure (nothing went wrong).
    val response = OpStreamTestEncoder.decodeResponse(
      OpStreamReloadHandler.handleFrame(requestFor(worldViaThunkOpStream), HotSwanBlocks::install),
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "the device still accepts it, was $response")
    advance()

    val record = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(1, record.installedKeys, "the stream WAS installed")
    assertEquals(0, record.gateArmedKeys, "…with no baseline to gate it against, so nothing is observable")
    assertEquals(0, record.gateConsumedKeys)
    assertFalse(
      record.allGatesSettled,
      "a push that armed nothing is not 'settled' — there is no verdict, which is a different answer " +
        "from a verdict of yes",
    )
  }

  /**
   * The third gate state, produced the way a user produces it. Push once while the composable is off
   * screen (ungated: there is no handle, so no baseline), then bring it on screen, then push again.
   * `commitBlock` captures a baseline only while nothing is installed for the key, so the second push
   * finds a handle, finds a block already installed, and installs ungated again for the life of the
   * process. `finishReloadGate` then accepts that key on its `no-pending-mark` exit, having compared
   * nothing at all.
   *
   * The body is running (the screen shows it) and nothing verified it. Reporting that as a consumed
   * gate would be a false green; reporting it as "never on screen" would be false about the app. It is
   * counted as itself.
   */
  @Test
  fun aComposableWhoseFirstInstallLandedOffScreenIsReportedAsUngatedNotAsRendered() = runComposition {
    // Push 1: nothing is composed, so this install arms nothing and captures no baseline.
    OpStreamReloadHandler.handleFrame(requestFor(worldViaThunkOpStream), HotSwanBlocks::install)
    assertEquals(
      0,
      assertNotNull(OpStreamRenderRecorder.newest()).ungatedComposedKeys,
      "push 1 landed on a composable that has never composed — that is the OTHER unobservable state",
    )

    // ...now the user navigates to the screen. It composes, running the installed body, and records its
    // handle, but the baseline capture is closed for this key forever (a block is installed).
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    assertEquals("World#0", sink.text, "the installed body is what the screen is running")

    // Push 2: a handle now exists, so the composable is provably composed, and there is still no
    // baseline, so nothing gates it.
    OpStreamReloadHandler.handleFrame(requestFor(worldViaThunkOpStream), HotSwanBlocks::install)
    advance()
    val record = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(1, record.installedKeys)
    assertEquals(0, record.gateArmedKeys, "no baseline exists, so nothing can be gated")
    assertEquals(1, record.ungatedComposedKeys, "…but the composable IS composed — the dangerous state")
    assertEquals(0, record.gateConsumedKeys, "and an unchecked acceptance is not a consumed gate")
  }

  @Test
  fun aReloadTheGateTakesBackIsCountedAsRevertedNotAsRendered() = runComposition {
    val sink = Sink()
    setContent { GreetingV4(sink) }
    advance()
    assertEquals("Hello 0", sink.text, "precondition: the compiled baseline renders")

    val response = OpStreamTestEncoder.decodeResponse(
      OpStreamReloadHandler.handleFrame(requestFor(misalignedExtraStateStream), HotSwanBlocks::install),
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "precondition: the wire says Ok, was $response")

    // The self-driving gate runs inside this advance, sees the divergent own-slot run and reverts.
    advance()
    assertEquals("Hello 0", sink.text, "precondition: the compiled body is back on screen")

    val record = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(1, record.gateConsumedKeys, "the body DID re-run — that is how the gate saw it")
    assertEquals(1, record.gateRevertedKeys, "…and it was then thrown away, which is not 'rendered'")
    assertTrue(record.allGatesSettled)
  }

  /**
   * A socket push is one edit, and the gate judges it as one block.
   *
   * The socket leg's gates settle independently as each composable recomposes, so the push is judged
   * when the last of them settles. Two keys go out in one frame, one body diverges and is taken back,
   * and the other, which passed its own gate, comes back too: half of an edit on screen is the
   * artifact this rule prevents.
   *
   * The sibling keeps its state. Its gate showed the shapes aligned, so `revertToBaseline` is a
   * complete restoration.
   */
  @Test
  fun aSocketPushWhoseGateDroppedOneBodyTakesItsSiblingBackToo() = runComposition {
    val sinkA = Sink()
    val sinkB = Sink()
    setContent {
      IsoA(sinkA)
      IsoB(sinkB)
    }
    advance()
    Snapshot.withMutableSnapshot { sinkB.counter!!.value = 5 }
    advance()
    assertEquals("A 0", sinkA.text, "precondition: both compiled baselines render")
    assertEquals("B 5", sinkB.text, "…and the sibling holds state a user would notice losing")
    val stateBefore = sinkB.counter

    // One push, two keys: A's stream diverges on its own slots, B's is shape-aligned and renders.
    val response = OpStreamTestEncoder.decodeResponse(
      OpStreamReloadHandler.handleFrame(
        OpStreamTestEncoder.encodeRequest(
          OpStreamReloadRequest(
            buildId = "ledger-build-2",
            pluginVersion = "2.0.0",
            streams = mapOf(ISO_A_KEY to misalignedExtraStateStream, ISO_B_KEY to alignedSiblingStream),
            valueParamCounts = mapOf(ISO_A_KEY to 1, ISO_B_KEY to 1),
          ),
        ),
        HotSwanBlocks::install,
      ),
    )
    assertTrue(response is OpStreamReloadResponse.Ok, "precondition: the wire says Ok, was $response")
    assertEquals(2, response.installedCount, "precondition: both blocks of the edit are installed")

    advance() // both bodies run; both gates settle; the last to settle takes the whole push back
    advance() // ...and the recompose that revert schedules

    assertEquals("A 0", sinkA.text, "the diverging body was taken back by its own gate, as before")
    assertEquals(
      "B 5",
      sinkB.text,
      "and the sibling is on its COMPILED body too. Left installed, the screen would show " +
        "the new half of the edit drawn around the old half",
    )
    assertSame(
      stateBefore,
      sinkB.counter,
      "…in the very same MutableState: its gate proved the shapes aligned, so putting the compiled body " +
        "back is a complete restoration and the sweep costs the user nothing",
    )

    val record = assertNotNull(OpStreamRenderRecorder.newest())
    assertEquals(2, record.gateConsumedKeys, "both bodies ran — that is how both gates had a verdict")
    assertEquals(1, record.gateRevertedKeys, "the ledger still reports the ONE gate verdict that failed")
  }
}